# MDS Moment AI Web
This branch contains a browser-first web studio and a FastAPI processing service.

## Local run (Python 3.11 recommended)
1. Install FFmpeg.
2. `python -m venv .venv && source .venv/bin/activate`
3. `pip install -r backend/requirements.txt`
4. `uvicorn backend.app.main:app --host 0.0.0.0 --port 8000`
5. Open http://localhost:8000

The first generation downloads the Whisper model automatically. CPU processing can be slow; start with short videos. Set `WHISPER_MODEL=tiny` for faster, less accurate transcription or `base` (default).

## Deploy
Deploy this repository branch as a Docker web service (Render or another Docker host). The container serves both the website and /api endpoints from one origin. Set a persistent disk only if you later add job history; current jobs are temporary.

## Current processing
- URL ingestion via yt-dlp (public/accessible videos only; platform restrictions, sign-in, DRM, and copyright permissions still apply).
- Local speech transcription via faster-whisper.
- Speech-density highlight window selection.
- FFmpeg vertical/square/landscape crop, Hindi subtitle burn-in, MP4 output.

This is an MVP, not a guarantee of virality. No external paid API key is required. Long videos and low-resource hosting may hit CPU, memory, or request time limits. For a production service, add background jobs, authentication, quotas, and storage.
