import os, re, shutil, subprocess, tempfile
from pathlib import Path
from typing import Optional
from fastapi import FastAPI, UploadFile, File, Form, HTTPException
from fastapi.responses import FileResponse, JSONResponse
from fastapi.middleware.cors import CORSMiddleware
from starlette.background import BackgroundTask
import yt_dlp
from faster_whisper import WhisperModel

ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "web"\nif not WEB.exists():\n    WEB = ROOT.parent / "web"
MAX_BYTES = int(os.getenv("MAX_UPLOAD_MB", "500")) * 1024 * 1024
MODEL_SIZE = os.getenv("WHISPER_MODEL", "base")
app = FastAPI(title="MDS Moment AI", version="0.1.0")
app.add_middleware(CORSMiddleware, allow_origins=os.getenv("CORS_ORIGINS", "*").split(","), allow_methods=["*"], allow_headers=["*"])
_model = None

def run(cmd):
    p = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if p.returncode:
        raise RuntimeError((p.stderr or "Command failed")[-1800:])
    return p.stdout

def get_model():
    global _model
    if _model is None:
        _model = WhisperModel(MODEL_SIZE, device="cpu", compute_type="int8")
    return _model

def download_url(url, folder):
    if not re.match(r"^https?://", url, re.I):
        raise ValueError("URL http/https hona chahiye.")
    opts = {"format":"best[height<=1080]/best", "outtmpl":str(folder / "source.%(ext)s"), "noplaylist":True, "quiet":True, "no_warnings":True, "socket_timeout":25, "retries":2, "max_filesize":MAX_BYTES}
    with yt_dlp.YoutubeDL(opts) as ydl:
        ydl.download([url])
    files = [p for p in folder.glob("source.*") if p.is_file() and p.stat().st_size > 0]
    if not files:
        raise RuntimeError("Video download nahi hua. Is URL ko support/access nahi mil raha; file upload try karein.")
    return files[0]

def duration_of(path):
    out = run(["ffprobe","-v","error","-show_entries","format=duration","-of","default=noprint_wrappers=1:nokey=1",str(path)])
    return float(out.strip())

def srt_time(sec):
    ms = max(0, int(sec*1000)); h, ms = divmod(ms,3600000); m, ms = divmod(ms,60000); s, ms = divmod(ms,1000)
    return f"{h:02}:{m:02}:{s:02},{ms:03}"

def choose_window(segments, total, target):
    if total < target:
        raise ValueError(f"Video {total:.0f} sec ka hai; {target} sec Short ke liye lambi video chahiye.")
    step = max(1, target // 5)
    candidates = []
    for start in range(0, max(1, int(total-target)+1), step):
        end = start + target
        chosen = [s for s in segments if s["end"] > start and s["start"] < end and s["text"].strip()]
        words = sum(len(s["text"].split()) for s in chosen)
        # Favor speech-rich moments, but do not bias toward only the beginning.
        coverage = sum(max(0, min(end,s["end"])-max(start,s["start"])) for s in chosen)
        score = words + coverage * 0.15
        candidates.append((score,start))
    if not candidates:
        return 0.0
    return float(max(candidates)[1])

def make_srt(segments, start, target, out, language):
    rows=[]; idx=1
    for seg in segments:
        a=max(0.0, seg["start"]-start); b=min(float(target), seg["end"]-start)
        text=re.sub(r"\s+"," ",seg["text"]).strip()
        if b <= a or not text: continue
        # Split long lines for mobile readability.
        words=text.split()
        chunks=[" ".join(words[i:i+7]) for i in range(0,len(words),7)] or [text]
        span=(b-a)/len(chunks)
        for j,chunk in enumerate(chunks):
            rows.append(f"{idx}\n{srt_time(a+j*span)} --> {srt_time(min(b,a+(j+1)*span))}\n{chunk}\n")
            idx+=1
    out.write_text("\n".join(rows), encoding="utf-8")

def build_short(source, folder, target, aspect, caption_style, language):
    total=duration_of(source)
    if total > 4*60*60: raise ValueError("Maximum supported video length 4 hours hai.")
    model=get_model()
    segments_iter, info=model.transcribe(str(source), beam_size=1, vad_filter=True, word_timestamps=False, language=None if language == "hinglish" else language)
    segments=[]
    for s in segments_iter:
        segments.append({"start":float(s.start),"end":float(s.end),"text":s.text})
    if not segments:
        raise ValueError("Speech detect nahi hui. Is version ko banane ke liye speech wali video chahiye.")
    start=choose_window(segments,total,target)
    srt=folder/"captions.srt"; make_srt(segments,start,target,srt,language)
    if aspect=="9:16": vf="scale=1080:1920:force_original_aspect_ratio=increase,crop=1080:1920"
    elif aspect=="1:1": vf="scale=1080:1080:force_original_aspect_ratio=increase,crop=1080:1080"
    else: vf="scale=1920:1080:force_original_aspect_ratio=decrease,pad=1920:1080:(ow-iw)/2:(oh-ih)/2"
    style={"bold":"FontName=Noto Sans Devanagari,FontSize=17,PrimaryColour=&H00FFFFFF,OutlineColour=&H00101010,BorderStyle=1,Outline=3,Shadow=1,Bold=1,Alignment=2,MarginV=100","clean":"FontName=Noto Sans Devanagari,FontSize=15,PrimaryColour=&H00FFFFFF,OutlineColour=&H00101010,BorderStyle=1,Outline=2,Alignment=2,MarginV=80","minimal":"FontName=Noto Sans Devanagari,FontSize=14,PrimaryColour=&H00FFFFFF,OutlineColour=&H00101010,BorderStyle=1,Outline=1,Alignment=2,MarginV=70"}[caption_style]
    out=folder/"mds-moment-short.mp4"
    # ffmpeg subtitle filter path escaping for Windows/Linux paths
    subpath=str(srt).replace("\\","/").replace(":","\\:")
    vf += f",subtitles='{subpath}':force_style='{style}'"
    run(["ffmpeg","-y","-ss",str(start),"-i",str(source),"-t",str(target),"-vf",vf,"-c:v","libx264","-preset","veryfast","-crf","23","-c:a","aac","-b:a","128k","-movflags","+faststart",str(out)])
    if not out.exists() or out.stat().st_size < 10000: raise RuntimeError("MP4 export fail hua.")
    return out

@app.get("/api/health")
def health():
    return {"ok":True,"service":"MDS Moment AI","model":MODEL_SIZE}

@app.post("/api/generate")
async def generate(url: Optional[str]=Form(None), video: Optional[UploadFile]=File(None), duration: int=Form(30), language: str=Form("hi"), aspect: str=Form("9:16"), caption_style: str=Form("bold")):
    if duration not in (15,30,45,60): raise HTTPException(400,"Duration 15, 30, 45 ya 60 sec honi chahiye.")
    if aspect not in ("9:16","1:1","16:9"): raise HTTPException(400,"Invalid video format.")
    if caption_style not in ("bold","clean","minimal"): raise HTTPException(400,"Invalid caption style.")
    if not video and not url: raise HTTPException(400,"Video URL ya upload file dein.")
    folder=Path(tempfile.mkdtemp(prefix="mds-moment-"))
    try:
        if video:
            suffix=Path(video.filename or "upload.mp4").suffix or ".mp4"
            source=folder/("upload"+suffix)
            size=0
            with source.open("wb") as f:
                while True:
                    chunk=await video.read(1024*1024)
                    if not chunk: break
                    size+=len(chunk)
                    if size>MAX_BYTES: raise HTTPException(413,f"File limit {MAX_BYTES//(1024*1024)} MB hai.")
                    f.write(chunk)
            if size==0: raise HTTPException(400,"Uploaded file khaali hai.")
        else:
            source=download_url(url,folder)
        output=build_short(source,folder,duration,aspect,caption_style,language)
        return FileResponse(output,media_type="video/mp4",filename="MDS-Moment-AI-Short.mp4",background=BackgroundTask(shutil.rmtree,folder,ignore_errors=True))
    except HTTPException:
        shutil.rmtree(folder,ignore_errors=True); raise
    except Exception as e:
        shutil.rmtree(folder,ignore_errors=True)
        raise HTTPException(422,str(e)[:1200])
    finally:
        if video: await video.close()

@app.get("/")
def home():
    index=WEB/"index.html"
    if index.exists(): return FileResponse(index)
    return JSONResponse({"service":"MDS Moment AI API","docs":"/docs"})
