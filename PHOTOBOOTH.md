# Photobooth Mode — Requirements

Fork of the GrapheneOS Camera app (runs on any Android phone) turned into a LAN-controlled photobooth.

## Setup
- Phone: app open, plugged in, back camera facing the backdrop.
- Tablet: same Wi-Fi, opens the controller web app in a browser.
- One Google account, configured once via the admin page.
- Internet at the venue is reliable.

## Phone app
- Keep the normal camera UI, so focus, brightness, zoom and other settings stay adjustable on the phone.
- Add a control that shows the LAN URL (`https://<ip>:<port>`) as a QR code for the tablet to scan.
- An embedded HTTPS server serves the static web app and the API.
- Reliability: the server runs in a foreground service, the screen stays on, and the app holds a Wi-Fi lock. Watch for heat during long runs.
- Autofocus: continuous AF, plus an AF trigger just before each capture, so groups standing close to the camera stay sharp.
- Photos are saved where the app saves them today (MediaStore). With a photo frame, see below.

## Security
- HTTPS with a self-signed certificate generated on first run.
  - The tablet accepts the browser warning once. No user-CA install.
- IP is whatever the router assigns; the port is any free one. The QR code is how the tablet finds the phone.
- The first password is set on the phone, never over the network. It can be reset there too, which signs everyone out.
- The admin sets a password on first setup. It's used to:
  - log in to the admin page;
  - authorize the controller on first load. The server then issues a long-lived token.
- Two roles: the guest token can't reach admin pages or APIs.
- Recommend screen pinning or a kiosk browser on the tablet.

## Controller web app (tablet)
- Look: [docs/design/](docs/design/) (mockups and design system). Fonts are served by the phone.
- A welcome screen explains the steps; "Start session" opens the booth. It returns for every new session.
- Live preview: MJPEG over HTTP(S). WebRTC may come later if the lag is bad.
- Capture button with timer options: 2s / 3s / 5s. The countdown and beep play on the tablet.
  - After the countdown, "Hold still…" shows until the phone reports the picture is taken (focusing can delay it). Only then the shutter beep, flash and shrink-to-stack animation, on the tablet and the viewfinder.
- A photo stack (latest shot and count) opens a gallery of the current session; guests can delete photos or keep taking more. Swiping left/right changes photo; pinching zooms (up to 4x), and one finger then drags.
- An "End session" button, shown only once the session has at least one photo.
- Only photos taken from the tablet belong to the session. Shots taken with the phone's own shutter (operator test shots) are saved as usual but never shown in the strip or uploaded.

## Viewfinder screen (optional)
- A second device that opens `/view` becomes a full-screen viewfinder: live preview, countdown, flash. Same password as the controller.
- Nothing to configure: while it's connected, the controller hides its own preview; when it closes or drops off Wi-Fi (about 5 s), the preview comes back.
- The controller is just touch controls: start, timer, capture, end session, "Start new session", and the gallery's thumbnails, next/previous and delete. Beeps play there too.
- The viewfinder shows what the controller is doing: the photo open in the gallery (full screen), the upload progress, and the QR code (big, with the "photograph it" tip). The controller's QR screen just says the code is on the big screen.
- The controller repeats its open photo every poll; the viewfinder drops it after ~6 s without one, so a closed tab doesn't leave a photo up.
- The live preview (tablet and second screen) is mirrored by default, since it faces the guests. Admin can turn it off. Saved photos are never flipped.
- One viewfinder at a time (newest wins).

## Sessions & upload
- Each session gets a Drive folder: `<root>/<session timestamp>`.
- Each photo uploads as soon as it's taken.
- Uploads and deletes share one ordered queue: deleting a photo mid-session queues a Drive delete between the uploads.
- On "End session":
  1. Wait until the upload queue for that session is empty (show progress).
  2. Make the folder "anyone with the link can view".
  3. Show the QR code of the Drive folder link.
- If the uploads make no progress for 60 s (or Drive isn't connected), the tablet shows a short message (photos are safe and will upload later; ask the host for the link) and starts a new session. The old session keeps uploading in the background and its folder is still shared once Drive recovers.
- Once a session is ended there's no going back to it: more photos means a new session.
- While uploads finish, "Back to booth" (after a confirm) starts a new session without showing the QR code. The old one keeps uploading and is shared, as above.
- The QR screen tells guests to:
  - photo the QR code so they keep the link;
  - download their pictures soon, because they'll be deleted eventually (the admin deletes them manually).
- A "Start over" button on the camera screen returns to the welcome screen. If there are photos, it asks first, then deletes them.
- A "Start new session" button on the QR screen starts a new session. Anyone can press it, as soon as the QR code shows.
- Uploads retry automatically on failure, in strict order: one failing upload holds up the ones behind it until it succeeds (or fails permanently and is skipped).
- Photos upload at full resolution, unchanged unless a photo frame is set.
- Deleting a photo deletes its Drive file permanently (not to the trash).
- No email collection.

## Photo frame (optional)
- The admin uploads one PNG or WebP with transparency on the admin page (15 MB and 24 MP at most), or removes it.
- The whole frame always shows. The photo is center-cropped to the frame's shape and the frame is scaled to that crop, so a framed photo has the frame's aspect ratio and the camera's resolution.
- The tablet preview and the viewfinder screen show the same crop with the frame on top. The phone's own screen doesn't.
- The phone keeps the unframed photo where it saves photos, and saves a framed copy in `Pictures/Photobooth`. The session gallery and Drive get the framed copy. Deleting a photo in the gallery deletes both.
- The phone's own shots are never framed.
- A session keeps the frame its first photo was taken with; a change applies from the next session.
- If framing fails, the unframed photo is used.

## Filters

- Built-in looks (Original, B&W, Sepia, Warm, Cool, Vivid, Fade, Soft, Film, Cinema, Dreamy, Comic), picked on the tablet over the preview. One choice for the whole booth; the phone is the source of truth and every tablet shows it.
- Each look is defined once (colour matrix, brightness curve, tint by brightness, glow, outlines, vignette, grain) in `PhotoFilters.kt`. The tablet stream applies it to each frame (`LiveFilter`, in YUV); saved photos get it at full resolution (`FilterRender`). The phone's own screen doesn't show it.
- The filter in effect when the photo is saved is used. Like a frame, it makes an edited copy: the phone keeps the original, and the session gallery and Drive get the copy. The frame goes on top of the filter.
- Admin page: "Allow filters" switch (on by default). Off hides the picker and makes every preview frame and photo Original.
- The picker is disabled during a countdown or capture. If filtering fails, the unfiltered photo is used.
- Grain differs frame to frame and is sized relative to the image, so the photo's grain won't match the preview pixel for pixel.

## Google Drive auth (admin page)
- OAuth **device code flow**: the admin page shows a code, which the admin enters at google.com/device. No Play Services needed.
- Scope: `drive.file`, so the app creates and owns the root `Photobooth` folder itself.
- The OAuth client ID and secret ("TVs and Limited Input devices" client) are entered once on the admin page and stored on the phone. They are never committed to the repo.
- The refresh token is stored in plain SharedPreferences (already excluded from backups). No extra encryption and no automatic expiry: "Disconnect" on the admin page revokes it, or revoke it from the Google account.
- The OAuth app in Google Cloud must be published to "Production" (tokens in "Testing" mode expire after 7 days).
- One-time Google Cloud setup: create a project, enable the **Google Drive API**, configure the OAuth consent screen and publish it, then create the client.
- Sign-in finishes on the phone even if the admin page is closed. A restart of the app before approval means starting again.
- A `Photobooth` folder the app made earlier is reused; a missing or trashed one is recreated ("Check folder").

## Build
- Change `applicationId` to `com.georgevm.janky_photobooth` (Android IDs can't contain hyphens).
- "Janky Photobooth" is only the launcher app name and the package name. Everything shown inside the app (web pages, messages, photo album, certificate) says "Photobooth".
