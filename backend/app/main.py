import os
import re
import shutil
import subprocess
import tempfile
from pathlib import Path
from typing import Optional

from fastapi import FastAPI, UploadFile, File, Form, HTTPException
from fastapi.responses import FileResponse, JSONResponse
from fastapi.middleware.cors import CORSMiddleware
from starlette.background import BackgroundTask
import yt_dlp
from faster_whisper import WhisperModel

ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "web"
if not WEB.exists():
    WEB = ROOT.parent / "web"

MAX_BYTES = int(os.getenv("MAX_UPLOAD_MB", "500")) * 1024 * 1024
MODEL_SIZE = os.getenv("WHISPER_MODEL", "base")
MODEL_CACHE = os.getenv("WHISPER_CACHE", "/models")
ALLOWED_LANGUAGES = {"hi", "en", "hinglish"}
ALLOWED_ASPECTS = {"9:16", "1:1", "16:9"}
ALLOWED_STYLES = {"bold", "clean", "minimal"}

app = FastAPI(title="MDS Moment AI", version="0.2.0")
app.add_middleware(
    CORSMiddleware,
    allow_origins=os.getenv("CORS_ORIGINS", "*").split(","),
    allow_methods=["GET", "POST"],
    allow_headers=["*"],
)
_model = None


def run(cmd):
    result = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if result.returncode:
        raise RuntimeError((result.stderr or "Command failed")[-1800:])
    return result.stdout


def get_model():
    global _model
    if _model is None:
        _model = WhisperModel(MODEL_SIZE, device="cpu", compute_type="int8", download_root=MODEL_CACHE)
    return _model


def download_url(url, folder):
    if not re.match(r"^https?://", url or "", re.I):
        raise ValueError("Sirf public http/https video URL supported hai.")
    opts = {
        "format": "best[height<=1080]/best",
        "outtmpl": str(folder / "source.%(ext)s"),
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "socket_timeout": 25,
        "retries": 2,
        "max_filesize": MAX_BYTES,
        "restrictfilenames": True,
    }
    with yt_dlp.YoutubeDL(opts) as ydl:
        ydl.download([url])
    files = [p for p in folder.glob("source.*") if p.is_file() and 0 < p.stat().st_size <= MAX_BYTES]
    if not files:
        raise RuntimeError("Video download nahi hua. URL public/accessible hona chahiye; warna file upload karein.")
    return max(files, key=lambda p: p.stat().st_size)


def duration_of(path):
    value = run([
        "ffprobe", "-v", "error", "-show_entries", "format=duration",
        "-of", "default=noprint_wrappers=1:nokey=1", str(path)
    ])
    try:
        duration = float(value.strip())
    except (TypeError, ValueError):
        raise ValueError("Uploaded/downloaded file valid video nahi lagti.")
    if duration <= 0:
        raise ValueError("Video duration read nahi ho paayi.")
    return duration


def srt_time(sec):
    ms = max(0, int(sec * 1000))
    h, ms = divmod(ms, 3600000)
    m, ms = divmod(ms, 60000)
    s, ms = divmod(ms, 1000)
    return f"{h:02}:{m:02}:{s:02},{ms:03}"


HOOK_WORDS = {
    "hi": ("लेकिन", "क्योंकि", "अचानक", "सबसे", "पहली", "आखिर", "सच", "गलती", "खतरा", "जिंदगी", "चौंक", "राज"),
    "en": ("but", "because", "suddenly", "secret", "truth", "mistake", "danger", "never", "finally", "shocking", "why", "how"),
}
EMOTION_WORDS = {
    "hi": ("प्यार", "डर", "खुशी", "दर्द", "गुस्सा", "हैरान", "कमाल", "जबरदस्त", "मुश्किल", "मौत", "जीत", "हार"),
    "en": ("love", "fear", "happy", "pain", "angry", "shocked", "amazing", "crazy", "difficult", "win", "fail", "death"),
}


def score_window(segments, start, target, language="hi"):
    end = start + target
    selected = [s for s in segments if s["end"] > start and s["start"] < end and s["text"].strip()]
    if not selected:
        return 0.0
    text = " ".join(s["text"].strip() for s in selected)
    words = re.findall(r"\w+", text.lower(), flags=re.UNICODE)
    if len(words) < 5:
        return 0.0
    coverage = sum(max(0.0, min(end, s["end"]) - max(start, s["start"])) for s in selected)
    rate = len(words) / max(target, 1)
    unique_ratio = len(set(words)) / max(len(words), 1)
    normalized = text.lower()
    lang = "en" if language == "en" else "hi"
    hooks = sum(1 for w in HOOK_WORDS[lang] if w in normalized)
    emotions = sum(1 for w in EMOTION_WORDS[lang] if w in normalized)
    questions = text.count("?") + text.count("？")
    exclamations = text.count("!") + text.count("！")
    # Speech density, vocabulary variety, hooks, emotional language and questions.
    # This is an explainable transcript heuristic, not a claim of human-level virality.
    return (
        min(rate, 4.0) * 12
        + min(coverage / max(target, 1), 1.0) * 18
        + unique_ratio * 12
        + min(hooks, 4) * 3.5
        + min(emotions, 4) * 2.5
        + min(questions, 3) * 2
        + min(exclamations, 3) * 1.5
    )


def choose_window(segments, total, target, language="hi"):
    if total < target:
        raise ValueError(f"Video {total:.0f} sec ka hai; {target} sec Short ke liye lambi video chahiye.")
    step = max(2, min(5, target // 6))
    candidates = [(score_window(segments, float(start), target, language), float(start))
                  for start in range(0, max(1, int(total - target) + 1), step)]
    candidates.sort(key=lambda item: (item[0], -item[1]), reverse=True)
    if not candidates or candidates[0][0] <= 0:
        return 0.0
    return candidates[0][1]


def make_srt(segments, start, target, out):
    rows = []
    idx = 1
    for seg in segments:
        a = max(0.0, seg["start"] - start)
        b = min(float(target), seg["end"] - start)
        text = re.sub(r"\s+", " ", seg["text"]).strip()
        if b <= a or not text:
            continue
        words = text.split()
        chunks = [" ".join(words[i:i + 7]) for i in range(0, len(words), 7)] or [text]
        span = (b - a) / len(chunks)
        for j, chunk in enumerate(chunks):
            rows.append(f"{idx}\n{srt_time(a + j * span)} --> {srt_time(min(b, a + (j + 1) * span))}\n{chunk}\n")
            idx += 1
    out.write_text("\n".join(rows), encoding="utf-8")


def build_short(source, folder, target, aspect, caption_style, language):
    total = duration_of(source)
    if total > 4 * 60 * 60:
        raise ValueError("Maximum supported video length 4 hours hai.")
    model = get_model()
    whisper_language = None if language == "hinglish" else language
    segments_iter, _info = model.transcribe(
        str(source), beam_size=1, vad_filter=True, word_timestamps=False, language=whisper_language
    )
    segments = [{"start": float(s.start), "end": float(s.end), "text": s.text} for s in segments_iter]
    if not segments:
        raise ValueError("Speech detect nahi hui. Speech wali video try karein.")
    scoring_language = "en" if language == "en" else "hi"
    start = choose_window(segments, total, target, scoring_language)
    srt = folder / "captions.srt"
    make_srt(segments, start, target, srt)
    if aspect == "9:16":
        vf = "scale=1080:1920:force_original_aspect_ratio=increase,crop=1080:1920"
    elif aspect == "1:1":
        vf = "scale=1080:1080:force_original_aspect_ratio=increase,crop=1080:1080"
    else:
        vf = "scale=1920:1080:force_original_aspect_ratio=decrease,pad=1920:1080:(ow-iw)/2:(oh-ih)/2"
    style = {
        "bold": "FontName=Noto Sans Devanagari,FontSize=17,PrimaryColour=&H00FFFFFF,OutlineColour=&H00101010,BorderStyle=1,Outline=3,Shadow=1,Bold=1,Alignment=2,MarginV=100",
        "clean": "FontName=Noto Sans Devanagari,FontSize=15,PrimaryColour=&H00FFFFFF,OutlineColour=&H00101010,BorderStyle=1,Outline=2,Alignment=2,MarginV=80",
        "minimal": "FontName=Noto Sans Devanagari,FontSize=14,PrimaryColour=&H00FFFFFF,OutlineColour=&H00101010,BorderStyle=1,Outline=1,Alignment=2,MarginV=70",
    }[caption_style]
    out = folder / "mds-moment-short.mp4"
    subpath = str(srt).replace("\\", "/").replace(":", "\\:")
    vf += f",subtitles='{subpath}':force_style='{style}'"
    run([
        "ffmpeg", "-y", "-ss", str(start), "-i", str(source), "-t", str(target),
        "-vf", vf, "-c:v", "libx264", "-preset", "veryfast", "-crf", "23",
        "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart", str(out)
    ])
    if not out.exists() or out.stat().st_size < 10000:
        raise RuntimeError("MP4 export fail hua.")
    return out


@app.get("/api/health")
def health():
    return {"ok": True, "service": "MDS Moment AI", "model": MODEL_SIZE, "model_loaded": _model is not None}


@app.post("/api/generate")
async def generate(
    url: Optional[str] = Form(None),
    video: Optional[UploadFile] = File(None),
    duration: int = Form(30),
    language: str = Form("hi"),
    aspect: str = Form("9:16"),
    caption_style: str = Form("bold"),
):
    if duration not in (15, 30, 45, 60):
        raise HTTPException(400, "Duration 15, 30, 45 ya 60 sec honi chahiye.")
    if aspect not in ALLOWED_ASPECTS:
        raise HTTPException(400, "Invalid video format.")
    if language not in ALLOWED_LANGUAGES:
        raise HTTPException(400, "Language hi, en ya hinglish honi chahiye.")
    if caption_style not in ALLOWED_STYLES:
        raise HTTPException(400, "Invalid caption style.")
    if not video and not url:
        raise HTTPException(400, "Video URL ya upload file dein.")
    folder = Path(tempfile.mkdtemp(prefix="mds-moment-"))
    try:
        if video:
            suffix = Path(video.filename or "upload.mp4").suffix.lower() or ".mp4"
            if suffix not in {".mp4", ".mov", ".m4v", ".webm", ".mkv", ".avi"}:
                raise HTTPException(415, "MP4, MOV, M4V, WebM, MKV ya AVI file upload karein.")
            source = folder / ("upload" + suffix)
            size = 0
            with source.open("wb") as target_file:
                while True:
                    chunk = await video.read(1024 * 1024)
                    if not chunk:
                        break
                    size += len(chunk)
                    if size > MAX_BYTES:
                        raise HTTPException(413, f"File limit {MAX_BYTES // (1024 * 1024)} MB hai.")
                    target_file.write(chunk)
            if size == 0:
                raise HTTPException(400, "Uploaded file khaali hai.")
            duration_of(source)  # Reject non-video/corrupt uploads before transcription.
        else:
            source = download_url(url, folder)
            duration_of(source)
        output = build_short(source, folder, duration, aspect, caption_style, language)
        return FileResponse(
            output, media_type="video/mp4", filename="MDS-Moment-AI-Short.mp4",
            background=BackgroundTask(shutil.rmtree, folder, ignore_errors=True)
        )
    except HTTPException:
        shutil.rmtree(folder, ignore_errors=True)
        raise
    except Exception as exc:
        shutil.rmtree(folder, ignore_errors=True)
        raise HTTPException(422, str(exc)[:1200])
    finally:
        if video:
            await video.close()


@app.get("/")
def home():
    index = WEB / "index.html"
    if index.exists():
        return FileResponse(index)
    return JSONResponse({"service": "MDS Moment AI API", "docs": "/docs"})
