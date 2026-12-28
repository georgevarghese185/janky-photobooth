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
- The welcome screen is the live picture, full screen like a mirror, with the headline and one button: "Start" opens the booth. The steps below it are only text. The photo frame isn't shown there, but the logo on it is, in the corner where the booth and the photos have it: the biggest piece if the frame has several, none if it is one big border. It returns for every new session.
- Live preview: MJPEG over HTTP(S), 1280x960 for 4:3 (1280x720 for 16:9), up to 15 fps. WebRTC may come later if the lag is bad.
- Capture button with timer options: 2s / 3s / 5s. The countdown and beep play on the tablet.
  - After the countdown, "Hold still…" shows until the phone reports the picture is taken (focusing can delay it). Only then the shutter beep, flash and shrink-to-stack animation, on the tablet and the viewfinder.
- After each shot the picture lies over the preview like a print for about 2 s, then moves into the photo stack. It starts as a still and becomes the real saved photo. The buttons work meanwhile and any tap puts it away.
- Screens change with a short movement (about 0.25 s) that never delays a tap.
- A photo stack (latest shot and count) opens a gallery of the current session; guests can delete photos or keep taking more. Swiping left/right changes photo; pinching zooms (up to 4x), and one finger then drags.
- On a wide landscape tablet the controls sit beside the preview, so it uses the full height. Otherwise they sit below it.
- The gallery's "Download all photos" button ends the session and leads to the QR code. It needs at least one photo.
- Only photos taken from the tablet belong to the session. Shots taken with the phone's own shutter (operator test shots) are saved as usual but never shown in the strip or uploaded.

## Viewfinder screen (optional)
- A second device that opens `/view` becomes a full-screen viewfinder: live preview, countdown, flash. Same password as the controller.
- Nothing to configure: while it's connected, the controller hides its own preview; when it closes or drops off Wi-Fi (about 5 s), the preview comes back.
- The controller is just touch controls: start, timer, capture, end session, "Start new session", and the gallery's thumbnails, next/previous and delete. Beeps play there too.
- The viewfinder shows what the controller is doing: the photo open in the gallery (full screen), the upload progress, and the QR code (big, with the "photograph it" tip). The controller's QR screen just says the code is on the big screen.
- The controller repeats its open photo every poll; the viewfinder drops it after ~6 s without one, so a closed tab doesn't leave a photo up.
- The live preview (tablet and second screen) is mirrored by default, since it faces the guests. Admin can turn it off. The photo frame isn't mirrored along with it, so a logo reads correctly; turning off "Keep the logo readable" flips the frame too. Saved photos are never flipped.
- One viewfinder at a time (newest wins).

## Status page (`/status.html`)
- The host and status pages share their own calm look (`host.css`: colours, type, spacing) and one health indicator (`dial.js`), used at two sizes.
- A circle, green or red, with a tick or the number of things to fix, and around it a ring with one piece per part. Below it, what's broken comes first, each with a "Fix this" button: Google's sign-in from start to finish, connecting the tablet, retrying uploads (also those given up on), or short steps. It notices by itself when it's fixed. Then what works, and a list of what happened. While it's open it makes a sound and buzzes when something breaks or recovers; the host can turn that off.
- Google Drive counts as working only if Google has just said so: the phone makes a real request every 30 s. It turns red at once if Google refuses or the account is full, and after 75 s without an answer.
- `boothParts()` in `health.js` decides what counts as a problem, for this page, the host page and the dot on the tablet's lock.

## Keeping it running unattended
- "Lock the tablet to the booth" on the host page pins the tablet app (Android asks once, on the tablet) and turns the screen back on if someone presses the power button. Sharing from the gallery lifts it until the app is back in front.
- Booth mode on the camera phone: dark, dim, ignores touches; the camera goes on. From Booth setup once all is ready, or the host page. Hold to wake.
- If the phone doesn't answer, the tablet shows a calm "We'll be right back" and recovers by itself. It never covers a QR code or an open photo.

## Slideshow
- After 20 s untouched on the welcome screen, photos of finished groups play as prints landing on a pile, next to the headline. The play button beside the lock, or in All photos, starts it at once. A tap brings the welcome screen back. The camera stream stops meanwhile, so the phone cools down.
- In All photos the host plays every photo except the ones taken out, or only the ones put in, or turns it off.
- A QR screen left alone for 2 minutes starts the next session by itself.

## Host page (`/admin`)
- One page for the host, made for a phone screen: how the booth is doing, All photos, the welcome message, switches for the slideshow, filters and mirroring, and setup (Drive, guest links, frame, devices, password).
- "Camera look" there sets the camera's brightness and white balance (automatic, five steps from cool to warm, or automatic but held as it is now), with a live picture while a tablet is watching (`CameraLook.kt`). The camera applies them, so the preview and the photos match. They're kept, and set again whenever the camera starts. The "Adjust" button on the phone's camera screen opens the same settings over the picture.
- On the camera phone: the Host button on the camera screen, or "Open host controls" in Booth setup. It opens over the camera, which keeps working, and needs no password there.
- On the tablet: lock, then Settings. On any other phone on the Wi-Fi: "Use another phone" on the page shows a QR code and sends the link. The link holds no password.
- In the tablet app it locks like All photos does. On the host's own phone it stays signed in for 12 hours.
- The tablet reloads its page by itself after the phone's app was updated.

## All photos (host only)
- `/photos`, admin login: every group since this was added, newest first, with its time, photos and guest QR code. For when a guest's QR code didn't work out. Opens from the small lock on the tablet's welcome screen or from the admin page.
- Tap a photo to open it, then swipe through all of them, pinch to zoom, share it, or switch it in or out of the slideshow. Hold a photo, or tap Select, to pick several.
- Share: Android's share menu in the tablet app, downloads in a browser.
- On the tablet it locks again when it's closed or left alone for 3 minutes.
- In the tablet app the booth password is needed once per 12 hours; in between, the tablet's fingerprint or screen lock opens it.
- It only keeps references (`SessionHistory.kt`). Photos deleted by guests, or from the phone, don't show.
- The lock gets a dot when something needs the host: Drive not connected, upload trouble, low battery, hot phone. The gallery says what.

## Tablet app (Booth Controller)
- A small separate app (`controller/`) that finds the booth on the Wi-Fi and shows the phone's web app full screen, with the screen kept on. The web app stays the single source of the design. A browser and the QR code still work as the backup.
- First time: it shows the start of the booth's certificate fingerprint, and the operator checks it against the phone. After that it only accepts that certificate, at whatever address the booth has, and keeps the login when the address changes.
- If the phone's app is reinstalled, its certificate is new, so the tablet asks to pair again.
- If the Wi-Fi hides devices from each other's searches, the address can be typed in.

## Sessions & upload
- Each session gets a Drive folder: `<root>/<session timestamp>`.
- Each photo uploads as soon as it's taken.
- Uploads and deletes share one ordered queue: deleting a photo mid-session queues a Drive delete between the uploads.
- End session freezes the ordered selection and delivery mode. Show upload progress, then the QR.
  - **Drive folder** is the default. The app enables anyone-with-link viewing for the session folder.
  - **Guest page** is opt-in: a static page that reads the photos straight from Drive with an API key ([setup](guest/README.md#static-page-no-server)). GitHub Actions deploys it to Firebase Hosting, on the host's own domain. The phone uploads a list of the kept, successfully uploaded JPEGs, and shares the list and those photos by link, not the folder. The page hides expired sets, but the files stay link-shared in Drive. Debug builds also accept a page served over HTTP from the local network. On that page, an open photo fills the screen: swipe for the next one, pinch or double-tap to zoom, Close at the top right.
- If the queue stalls for 60 seconds, Drive is disconnected, or guests choose Back to booth, start a new session and keep pending work in the queue. The admin can retrieve completed private links under Guest downloads.
- The screen reports a partial set if uploads failed. An empty private set never gets a QR. Ask the host for missing pictures.
- A new session leaves previous links working until their expiry. Link expiry leaves the host's originals in Drive.
- A "Start over" button on the camera screen asks first if there are photos, then deletes them, resets the filter and timer, clears what the page stored and reloads it. The login and admin settings stay. Fullscreen comes back on the next "Start session" tap.
- A "Start new session" button on the QR screen starts a new session. Anyone can press it, as soon as the QR code shows.
- Uploads retry automatically on failure, in strict order: one failing upload holds up the ones behind it until it succeeds (or fails permanently and is skipped).
- Photos upload at full resolution, unchanged unless a photo frame is set.
- Deleting a photo deletes its Drive file permanently (not to the trash).
- No email collection.
- No AirDrop: it didn't work from the tablet (tested December 2026), and Google's Quick Share SDK isn't out yet.

## Photo frame (optional)
- The admin uploads one PNG or WebP with transparency on the admin page (15 MB and 24 MP at most), or removes it.
- The whole frame always shows. The photo is center-cropped to the frame's shape and the frame is scaled to that crop, so a framed photo has the frame's aspect ratio and the camera's resolution.
- The tablet preview and the viewfinder screen show the same crop with the frame on top. The phone's own screen doesn't.
- The phone keeps the unframed photo where it saves photos, and saves a framed copy in `Pictures/Photobooth`. The session gallery and Drive get the framed copy. Deleting a photo in the gallery deletes both.
- The phone's own shots are never framed.
- A session keeps the frame its first photo was taken with; a change applies from the next session.
- If framing fails, the unframed photo is used.

## Filters
- The picker has three sections: **Pretty** (Flower crown, Ring bling, Veil, Tiara, Butterflies, Hearts, Heart glasses), **Lighting** (Dreamy, Golden hour, Candlelight, Rosy, Party lights, Bright, Film, Glam B&W) and **Funny** (Party hat, Disguise, Big mouth, Bug eyes).
- The pretty and funny ones follow every face in the preview and are applied to the saved photo (`FaceProps.kt`, `FaceGeometry.kt`). Idea for later: face swap.
- The preview never waits for faces. They're searched for on the side (`LiveProps`), and `FaceTracker` says where each should be by now, going by how it moved. A filter appears when its face is found. Known faces are followed first; other parts of the picture are searched in turn, for people who join.
- Faces are found on the phone with MediaPipe's Face Landmarker (no Play Services). Pictures never leave the phone for this, and MediaPipe's usage statistics are switched off in the manifest. If face tracking fails, the plain preview and photo are used.
- The model, `app/src/main/assets/face_landmarker.task`, comes from Google's Face Landmarker page.

- Picked on the tablet over the preview. One choice for the whole booth; the phone is the source of truth and every tablet shows it.
- Each look is defined once (colour matrix, brightness curve, soft focus, tint by brightness, glow, coloured lights, vignette, grain) in `PhotoFilters.kt`. The tablet stream applies it to each frame (`LiveFilter`, in YUV); saved photos get it at full resolution (`FilterRender`). The phone's own screen doesn't show it.
- The filter in effect when the photo is saved is used. Like a frame, it makes an edited copy: the phone keeps the original, and the session gallery and Drive get the copy. The frame goes on top of the filter.
- To be quick, a filter is put on the photo by all of the phone's cores, faces are first looked for where the preview had them, and the preview rests meanwhile. The booth test build isn't debuggable, because Android runs those much slower. The phone's log (`PhotoFrame`) says how long each step took.
- Admin page: "Allow filters" switch (on by default). Off hides the picker and makes every preview frame and photo Original.
- On a wide tablet, six of them are on the camera screen itself under "Try a filter". A second tap takes it off, and so does "Remove filter", which takes the heading's place while a filter is on.
- The picker shows what each filter does on a drawn guest (`assets/web/filters/`). The pretty ones also brighten the photo slightly. Each new session starts with Original.
- The picker is disabled during a countdown or capture. If filtering fails, the unfiltered photo is used.
- Grain differs frame to frame and is sized relative to the image, so the photo's grain won't match the preview pixel for pixel.

## Booth setup (on the phone)
- A checklist: Wi-Fi, Google Drive (checked with Google, not just "signed in once") and tablet. Opens from the camera settings, and by itself at app start in builds made for a booth.
- Google Drive is one tap plus Google's code. `-PpickupTest -PdriveClient=<path>` builds Google's client file into that APK. The file stays outside the repo and the APK stays private.
- The tablet's welcome screen warns if Drive isn't connected.
- The phone announces itself on the Wi-Fi as `_photobooth._tcp` with its certificate fingerprint, for the tablet app. The QR code stays as the backup.

## Google Drive auth (admin page)
- OAuth **device code flow**: the admin page shows a code, which the admin enters at google.com/device. No Play Services needed.
- Scope: `drive.file`, so the app creates and owns the root `Photobooth` folder itself.
- The OAuth client ID and secret ("TVs and Limited Input devices" client) are entered once on the admin page and stored on the phone. They are never committed to the repo.
- The phone stores the refresh token in private SharedPreferences excluded from backups. **Disconnect** only forgets this phone's sign-in. It doesn't revoke it, because Google then signs out every phone with the same account and client. To end all access, remove it in the Google account.
- For a rehearsal, enable the **Google Drive API**, configure the OAuth consent screen, leave the app in **Testing**, add the operator as a test user and create the device client. Only the operator signs in.
- Google [expires Drive authorizations after seven days in Testing](https://support.google.com/cloud/answer/15549945?hl=en). Reconnect before an event and check a fresh upload. Guest links expire independently of the operator's sign-in.
- Sign-in finishes on the phone even if the admin page is closed. A restart of the app before approval means starting again.
- A `Photobooth` folder the app made earlier is reused; a missing or trashed one is recreated ("Check folder").

## Build
- Change `applicationId` to `com.georgevm.janky_photobooth` (Android IDs can't contain hyphens).
- "Janky Photobooth" is only the launcher app name and the package name. Everything shown inside the app (web pages, messages, photo album, certificate) says "Photobooth".
- For an isolated test install with a preset guest server, see [the pickup rehearsal](guest/README.md#camera-rehearsal).
