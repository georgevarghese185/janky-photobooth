# Implementation Plan

Phased build of [PHOTOBOOTH.md](PHOTOBOOTH.md). Every phase ends with something you can install and try.

## Tech choices
- **Server:** NanoHTTPD (one small jar, supports SSL). Runs in a foreground service.
- **Web app:** plain HTML/JS/CSS in `app/src/main/assets/web/`. No build step.
- **Camera hooks:** an `ImageAnalysis` use case in `CamConfig` for MJPEG, and a remote-capture entry point that reuses `ImageCapturer`. Photo mode only.
- **Drive/OAuth:** `HttpURLConnection` + `org.json`. No new deps.
- **Storage:** SharedPrefs for config and tokens; a JSON file for the persisted upload queue.
- **Crypto:** PBKDF2 for the admin password (built in). Self-signed cert generated in Android Keystore (no deps); the browser warning is accepted once.
- **Network:** whatever IP the router assigns. Port: a free one picked on first run and reused afterwards (a new one only if it's busy), so the tablet keeps its token and cert exception. The QR code always shows the current URL.

## Phases

### 1. Rename + LAN server + QR
Detailed steps: [docs/archive/phase-1-implementation.md](docs/archive/phase-1-implementation.md).
- `applicationId` → `com.georgevm.janky_photobooth`, app name "Janky Photobooth", add `INTERNET` and `ACCESS_LOCAL_NETWORK` (Android 17+) permissions.
- Foreground service with plain HTTP server; wake lock, Wi-Fi lock, screen on.
- New button in the camera UI that shows the URL as a QR code (zxing is already a dep).
- `/` serves a placeholder page; `/api/status` returns JSON.
- **Verify:** scan the QR with the tablet; the page loads and shows the phone's status.

### 2. Live preview (MJPEG)
Detailed steps: [docs/archive/phase-2-implementation.md](docs/archive/phase-2-implementation.md).
- `ImageAnalysis` → JPEG (1280x960 at 4:3, ~15 fps) → `/stream` as `multipart/x-mixed-replace`. One viewer at a time (newest wins), bound only while it watches (10 s grace after it leaves).
- Controller page shows the stream full-screen.
- **Verify:** wave at the phone; check lag and phone temperature.

### 3. Remote capture + session gallery (local)
Detailed steps: [docs/archive/phase-3-implementation.md](docs/archive/phase-3-implementation.md).
- `POST /api/capture`: AF trigger, then capture through the existing save path (MediaStore).
- Local session model on the phone: id, photo list. APIs to list, get thumbnail/full image, delete, end session.
- Controller: capture button, 2s/3s/5s timer with countdown and beep, thumbnail strip, delete, "End session" (clears the strip for now).
- **Verify:** take photos from the tablet; they show in the strip and in the phone's gallery; delete removes them.

### 4. HTTPS + auth
Detailed steps: [docs/archive/phase-4-implementation.md](docs/archive/phase-4-implementation.md).
- Self-signed cert on first run; switch server to HTTPS; QR shows `https://`.
- First-run admin password setup; admin login page.
- Controller asks for the password once, then stores a long-lived guest token.
- Role checks: guest token gets 403 on `/admin` and admin APIs.
- Admin page: revoke guest tokens.
- **Verify:** accept the browser warning; log in; check guest can't open admin.

### 5. Google Drive connect
Implementation notes: [docs/archive/phase-5-implementation.md](docs/archive/phase-5-implementation.md).
- Admin page: OAuth device code flow (show code + google.com/device link), store refresh token, show the connected account.
- Create the `Photobooth` root folder (`drive.file` scope).
- **Verify:** connect from the admin page; the folder appears in your Drive.

### 6. Upload queue
Detailed steps: [docs/archive/phase-6-implementation.md](docs/archive/phase-6-implementation.md).
- New session → Drive folder `<root>/<session timestamp>` (created lazily).
- Persisted ordered queue of upload and delete ops; one worker; retry with backoff; survives app restart.
- Controller shows a per-photo upload status icon.
- **Verify:** photos show up in Drive live; delete removes them; airplane mode mid-session, then reconnect, and everything catches up.

### 7. End session + share QR
Detailed steps: [docs/archive/phase-7-implementation.md](docs/archive/phase-7-implementation.md).
- "End session" (hidden while the strip is empty): progress view until the session's queue drains → set "anyone with the link can view" → full-screen QR of the folder link with the guest instructions.
- No progress for 60 s, or Drive not connected: short guest message, then a fresh session; the old one keeps uploading and is shared later.
- "Let's go again" button (enabled after 10 s) returns to a fresh session.
- **Verify:** full guest flow; scan the QR with another phone and open the photos.

### Redesign of the guest web app
Implementation notes: [docs/archive/redesign-implementation.md](docs/archive/redesign-implementation.md). Designs: [docs/design/](docs/design/).
- Welcome screen, framed preview with a dock, gallery, restyled upload and QR screens, themed dialogs.
- **Verify:** full guest flow on the real tablet and phone.

### Viewfinder screen
- `/view` page. It polls `GET /api/view` every 300 ms: that is both its heartbeat (gone after 5 s, or at once on page close) and how it gets the countdown.
- The controller still runs the countdown and triggers the capture; it only tells the phone (`/api/countdown`) so the viewfinder can show it.
- **Verify:** open and close `/view` mid-session; the controller's preview switches each way.

### 8. Hardening
- Thermal status in `/api/status` and on the admin page (`PowerManager` thermal API); warning in the controller.
- Controller auto-reconnects the stream and API after Wi-Fi blips or server restart.
- Admin page: queue status, retry failed items, phone IP/battery.
- Kiosk/screen-pinning instructions on the admin page.
- **Verify:** 2-hour soak test with periodic captures; kill/restart the app mid-session.
