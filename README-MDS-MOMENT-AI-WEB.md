# MDS Moment AI Web

A mobile-friendly browser prototype that uploads a selected video to the Google Gemini Files API and asks Gemini 2.5 Flash to identify up to three highlight moments.

## Current scope
- Gemini video understanding and timestamp suggestions
- Up to 3 non-overlapping highlight suggestions
- Preview video and tap a result to seek to its start
- Uses the visitor's own Gemini API key; key is kept in sessionStorage for the current browser tab session
- No paid fallback: quota/rate-limit errors are shown to the user

## Important limitations
- This is a personal prototype, not a secure multi-user service. The API key is sent from the browser to Google and is visible to the browser environment. Do not use a key with billing enabled or share a key on a public/shared device.
- Google Gemini Free Tier limits and model availability vary by account, region, and time. The app does not guarantee a fixed number of requests.
- The current milestone finds timestamps and previews them. It does not yet render/export separate MP4 clips.
- Uploaded source videos are sent to Google's Gemini Files API and are subject to Google's file handling and retention policies. Delete uploaded files from Google AI Studio if needed.
- GitHub Pages deployment requires Pages to be enabled with GitHub Actions as the source.

## Run locally
Open `web/index.html` in a modern browser served over localhost/HTTPS. Browser API requests require network access to Google Gemini.
