# MDS Moment AI — free-first backend

## Architecture
- GitHub Pages remains the static web app.
- This Cloudflare Worker is a small Gemini API-key proxy. The Gemini key is stored as a Worker secret, not in browser JavaScript.
- FFmpeg.wasm remains in the browser and performs cutting, joining, 9:16 rendering, captions, and MP4 export on the user's device. No paid video-render API is used.
- A Worker is deliberately **not** used to encode video: Cloudflare Workers Free has only 10 ms CPU per request and a 100 MB request-body limit on Free zones. That is unsuitable for FFmpeg video encoding.

## Deploy (one-time account action)
1. Create a free Cloudflare account and install Wrangler on a computer, or use Cloudflare Dashboard > Workers & Pages > Create Worker.
2. Deploy the contents of this folder as a Worker named `mds-moment-ai-api`.
3. Add a Worker secret named `GEMINI_API_KEY` containing your Gemini API key. Never commit this key to GitHub or paste it into chat.
4. Test `https://YOUR-WORKER.YOUR-SUBDOMAIN.workers.dev/health`; it should return JSON with `ok: true`.
5. Set the website's API endpoint to `https://YOUR-WORKER.YOUR-SUBDOMAIN.workers.dev/gemini`.

## Important limits
- The Worker currently proxies Gemini text/video-analysis requests only; it does not download YouTube videos or bypass YouTube access controls.
- The source video still needs to be a local file or a direct, authorized video URL that the browser can access.
- Free-tier quotas and Google Gemini rate limits still apply.
- R2 storage is intentionally not wired yet: the current app downloads the finished MP4 directly to the phone. R2 would need a bucket and credentials in the user's Cloudflare account.
