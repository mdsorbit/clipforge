# MDS Moment AI Web

Browser-first website and FastAPI video-processing backend.

## Run locally
1. Install Python 3.11 and FFmpeg.
2. `python -m venv .venv && source .venv/bin/activate`
3. `pip install -r backend/requirements.txt`
4. `uvicorn backend.app.main:app --host 0.0.0.0 --port 8000`
5. Open http://localhost:8000

## Docker deployment
Build and run:
```bash
docker build -t mds-moment-ai .
docker run --rm -p 8000:8000 mds-moment-ai
```
The image pre-downloads the Whisper `base` model into `/models`, avoiding a model download on the first user request. This makes the image larger and increases build time. For a smaller image, remove the model-prefetch RUN instruction and allow first-use download instead.

Deploy this Docker image to a Docker-capable host. Set its HTTP port to 8000. GitHub Pages cannot run the Python/FFmpeg backend. No hosting provider has been connected or deployed by this repository change.

## Processing behavior
- URL ingestion uses yt-dlp and only works for public, supported, accessible URLs. Private, DRM-protected, sign-in-only or unsupported sources may fail; upload a permitted local video instead.
- Uploaded video is size-limited (default 500 MB) and checked with ffprobe before transcription.
- faster-whisper transcribes speech locally.
- Highlight selection combines speech density, transcript vocabulary variety, hook terms, emotional terms and questions/exclamations. This is a heuristic ranking, not Gemini or a guarantee of virality.
- FFmpeg exports the selected clip with Hindi/Hinglish/English captions in 9:16, 1:1 or 16:9.

## Tests
`python -m compileall -q backend && pytest -q`
GitHub Actions runs syntax checks, unit tests and a Docker image build on pushes and pull requests to `moment-ai-web`.

## Limits
This MVP handles one request synchronously. Large videos need CPU/RAM and can exceed free-host request timeouts. Production use should add a job queue, authentication, quotas, monitoring and storage. Respect source-site terms and copyright permissions.
