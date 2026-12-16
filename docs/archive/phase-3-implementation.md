# Phase 3 Implementation: Remote capture + session gallery (local)

Step-by-step instructions for Phase 3 of [PLAN.md](../../PLAN.md). Read [CLAUDE.md](../../CLAUDE.md) and [PHOTOBOOTH.md](../../PHOTOBOOTH.md) first. Phases 1 and 2 are done: see [archive/phase-1-implementation.md](phase-1-implementation.md) and [archive/phase-2-implementation.md](phase-2-implementation.md) for what already exists (`photobooth/` package, NanoHTTPD server in a foreground service, MJPEG `/stream`, `PhotoboothPreview`).

**Goal:** the tablet takes photos (now, or after a 2/3/5 s countdown with beeps). Each photo is saved by the app's normal save path (MediaStore) and appears in a thumbnail strip on the tablet. Guests can open a photo, delete it, and end the session.

**Out of scope for Phase 3:** Google Drive, upload queue, HTTPS, auth, share QR. Don't add them yet. "End session" only starts a new, empty session.

## Decisions already made (don't revisit)
- **Capture goes through the existing path:** `ImageCapturer.takePicture()` → `ImageSaver`. Don't write a second capture or save path. The phone shows its usual shutter sound, preview snap and thumbnail.
- **AF trigger before each remote capture:** a centre `startFocusAndMetering` (AF + AE). Wait until it reports a result **or 1 s**, whichever comes first, then capture. The action auto-cancels after 3 s, so continuous AF resumes. This does override a focus point the operator tapped on the phone. That's accepted.
- **Only tablet captures join the session.** Photos taken with the phone's own shutter button, volume keys or self-timer are operator test shots: they're saved as usual but **never** added to the session.
- **Where capture works:** the same rule as the stream. It works only in the plain `MainActivity` (not its subclasses), in `CameraMode.CAMERA`, while the activity is resumed. Otherwise the API returns an error with a readable reason. Never try to capture in the background.
- **One capture at a time.** A request that arrives while one is in flight, while the phone's self-timer is running, or while a picture is being taken returns **409**. Requests are not queued.
- **The capture request is synchronous.** `POST /api/capture` blocks its NanoHTTPD thread until the photo is saved (or fails), at most 15 s, then returns the photo JSON. NanoHTTPD uses one thread per request, so this is fine.
- **The session is persisted** in `filesDir/photobooth/session.json` (written with `android.util.AtomicFile`). It survives app restarts. It ends only when "End session" is pressed. Phase 6 builds its upload queue on this.
- **Session id** = local start time `yyyy-MM-dd_HH-mm-ss` (it becomes the Drive folder name in Phase 6). **Photo id** = `CapturedItem.dateString` (`yyyyMMdd_HHmmss_SSS`, already unique and URL-safe).
- **Clients never send URIs.** Every image endpoint looks the photo up by id in the current session. Ids are validated with a regex before lookup.
- **Delete** removes the file (MediaStore or SAF) and the session entry. Photos from ended sessions stay on the phone.
- **Thumbnails:** generated on demand, JPEG, longest side 400 px, kept in an in-memory `LruCache` (no disk cache).
- **Countdown and beeps run on the tablet** (WebAudio). The phone only gets the final capture request.
- **The strip refreshes when the session changes:** `/api/status` gets a `session` block with a `revision` counter. The page already polls status every 2 s and reloads the session list only when `revision` changes.
- **Mutating actions use POST/DELETE, never GET.** There's no auth until Phase 4.

## Files at a glance
| File | Change |
|---|---|
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothSession.kt` | new: session model + persistence |
| `app/src/main/java/app/grapheneos/camera/photobooth/SessionPhotos.kt` | new: thumbnail, full image, delete (ContentResolver work) |
| `app/src/main/java/app/grapheneos/camera/photobooth/RemoteCapture.kt` | new: eligibility, AF trigger, capture, result hand-off |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothServer.kt` | method routing, new routes, status block |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothService.kt` | init the session store in `onCreate` |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothPreview.kt` | `isBusy` also checks `RemoteCapture.inFlight` |
| `app/src/main/java/app/grapheneos/camera/capturer/ImageSaver.kt` | a per-capture result callback (a few lines) |
| `app/src/main/java/app/grapheneos/camera/capturer/ImageCapturer.kt` | `takePicture()` accepts that callback and returns whether it started |
| `app/src/main/java/app/grapheneos/camera/ui/activities/MainActivity.kt` | attach/detach `RemoteCapture` next to `PhotoboothPreview` |
| `app/src/main/assets/web/index.html` | controller UI: capture button, timer, countdown, strip, viewer, end session |

Keep edits to upstream files (`ImageSaver.kt`, `ImageCapturer.kt`, `MainActivity.kt`) to the lines shown here, each marked with a `// Janky Photobooth` comment. Everything else goes in the `photobooth` package. No new dependencies.

## How the pieces fit
```
tablet: tap → countdown (tablet only) → POST /api/capture
server thread: RemoteCapture.capture()  ── blocks on a CompletableFuture (15 s max)
main thread:   check eligible + not busy → startFocusAndMetering (≤1 s)
               → re-check → imageCapturer.takePicture(callback)
ImageSaver:    saved → main thread → callback(item, null)
RemoteCapture: PhotoboothSession.add(item) → complete future
server thread: 200 {photo}
tablet:        sees status.session.revision change → GET /api/session → redraw strip
```

## Step 1: `PhotoboothSession.kt`

An `object` that holds the current session. Every public method is `@Synchronized` (server threads and the main thread both call it).

### 1a. Model
```kotlin
data class SessionPhoto(val id: String, val uri: Uri, val takenAt: Long)
```
State:
- `private var appContext: Context? = null`
- `private var id: String` (session id)
- `private var startedAt: Long`
- `private val photos = mutableListOf<SessionPhoto>()` (oldest first)
- `@Volatile var revision = 0L; private set`. It's in memory only and bumped on every change. It starts at `System.currentTimeMillis()` so a reloaded page never mistakes a restarted app's revision for the old one.

### 1b. API
- `fun init(context: Context)`: idempotent (return if already initialized). Store `context.applicationContext` and call `load()`. If there's no file or it can't be parsed, start a new session (`newSession()`), log a warning and save.
- `fun add(item: CapturedItem): SessionPhoto`: append `SessionPhoto(item.dateString, item.uri, System.currentTimeMillis())`, bump `revision`, `save()`, return it.
- `fun find(photoId: String): SessionPhoto?`
- `fun remove(photoId: String): Boolean`: remove the entry only. File deletion is done by `SessionPhotos`. Bump `revision` and `save()` if something was removed.
- `fun end(): JSONObject`: `newSession()`, bump `revision`, `save()`, return `toJson()`.
- `fun toJson(): JSONObject` → `{ "id": ..., "startedAt": ..., "revision": ..., "photos": [ { "id": ..., "takenAt": ... } ] }`. **Don't** put URIs in it: it goes to the tablet.
- `fun summaryJson(): JSONObject` → `{ "id", "revision", "photoCount" }` for `/api/status`.

`newSession()`: `startedAt = System.currentTimeMillis()`, `id = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(startedAt))`, `photos.clear()`. If two sessions end in the same second, append `-2`, `-3` and so on, so ids never repeat. Ending an empty session twice quickly is the only way to hit that.

### 1c. Persistence
- File: `File(appContext.filesDir, "photobooth/session.json")`. `mkdirs()` its parent first.
- Write with `AtomicFile`: `startWrite()` → write the UTF-8 bytes → `finishWrite()`. On an exception, `failWrite()` and log the error. Don't crash the app over persistence.
- The on-disk JSON is like `toJson()` but **with** `"uri": uri.toString()` per photo and without `revision`. Use a separate private `toDiskJson()`.
- `load()` uses `AtomicFile.readFully()`, then parses with `org.json`, and `Uri.parse` for each uri.

### 1d. Constants
`val PHOTO_ID_REGEX = Regex("[0-9_]{1,40}")`. The server validates every `{id}` with it before calling `find`.

## Step 2: `SessionPhotos.kt`

An `object` that does the ContentResolver work for session photos. Every function takes a `Context` and runs on the calling (server) thread.

### 2a. Thumbnails
```kotlin
private val thumbCache = object : LruCache<String, ByteArray>(4 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ByteArray) = value.size
}
```
`fun thumbnail(context: Context, photo: SessionPhoto): ByteArray`:
1. Return `thumbCache[photo.id]` if present.
2. `val bmp = try { context.contentResolver.loadThumbnail(photo.uri, Size(400, 400), null) } catch (e: IOException) { decodeScaled(context, photo.uri, 400) }`. `loadThumbnail` works for MediaStore; some SAF providers don't support it, so fall back.
3. `decodeScaled` uses `ImageDecoder.createSource(context.contentResolver, uri)` plus `decodeBitmap(source) { decoder, info, _ -> setTargetSize(...) }`, scaling the longest side to 400 and keeping the aspect ratio. ImageDecoder applies EXIF orientation.
4. `ByteArrayOutputStream`, `bmp.compress(JPEG, 80, out)`, `bmp.recycle()`, then cache and return the bytes.

Let a `FileNotFoundException` propagate (step 5 turns it into a 404).

### 2b. Full image
`fun open(context: Context, photo: SessionPhoto): Pair<InputStream, Long>`:
- `val afd = context.contentResolver.openAssetFileDescriptor(photo.uri, "r")!!`
- Return `afd.createInputStream()` and `afd.length`. The length can be `AssetFileDescriptor.UNKNOWN_LENGTH`; the server then uses a chunked response. NanoHTTPD closes the stream when the response is sent, and closing the `AutoCloseInputStream` closes the descriptor.

### 2c. Delete
`fun delete(context: Context, photo: SessionPhoto)`:
- If `photo.uri.authority == MediaStore.AUTHORITY`: `val n = contentResolver.delete(photo.uri, null, null)`. `n == 0` means the file is already gone, which counts as success.
- Else (SAF): `DocumentsContract.deleteDocument(contentResolver, photo.uri)`. `FileNotFoundException` counts as success.
- Then `thumbCache.remove(photo.id)` and `PhotoboothSession.remove(photo.id)`.
- A `SecurityException` (e.g. after a reinstall the app no longer owns the MediaStore row) **propagates**. The server turns it into 409 `"Can't delete this photo from here. Delete it in the phone's gallery."` and the session entry stays.

## Step 3: Callback in `ImageSaver` and `ImageCapturer` (upstream files, keep it tiny)

Problem: `takePicture()` returns `Unit`, and `onImageSaverSuccess` doesn't say which capture it was for. `isTakingPicture` goes false at `onCaptureSuccess` (the frame is in, saving still runs), so a phone shutter press can start a second capture while the remote one is still saving. That's why the callback lives on the **`ImageSaver` instance**, not on `ImageCapturer`.

### 3a. `ImageSaver.kt`
Add a property after `mainThreadExecutor`:
```kotlin
    // Janky Photobooth: result of this one capture, on the main thread. Set only for remote captures.
    var photoboothCallback: ((CapturedItem?, Exception?) -> Unit)? = null
```
Call it in three places, always on the main thread:
1. Success, in `saveImageInner()`:
   ```kotlin
   mainThreadExecutor.execute {
       imageCapturer.onImageSaverSuccess(capturedItem)
       photoboothCallback?.invoke(capturedItem, null) // Janky Photobooth
   }
   ```
2. `onError` (CameraX capture failure): call it **before** the `isCancelled` check, so a cancelled capture still reports:
   ```kotlin
   mainThreadExecutor.execute {
       photoboothCallback?.invoke(null, exception) // Janky Photobooth
       if (isCancelled) return@execute
       imageCapturer.onCaptureError(exception)
   }
   ```
3. `handleError` (extraction or save failure):
   ```kotlin
   mainThreadExecutor.execute {
       photoboothCallback?.invoke(null, e) // Janky Photobooth
       imageCapturer.onImageSaverError(e, skipErrorDialog)
   }
   ```
`RemoteCapture` makes sure the callback runs its logic only once. Calling it twice is harmless.

### 3b. `ImageCapturer.kt`
Change the signature and make every early return say whether a capture started:
```kotlin
    // Janky Photobooth: callback for remote captures; returns whether a capture was started
    fun takePicture(photoboothCallback: ((CapturedItem?, Exception?) -> Unit)? = null): Boolean {
```
- `if (camConfig.camera == null) return false`
- `if (!camConfig.canTakePicture) { showMessage(...); return false }`
- `if (isTakingPicture) return false`
- After constructing `imageSaver`: `imageSaver.photoboothCallback = photoboothCallback`
- At the end: `return true`

Existing callers ignore the result. Check they still compile: the capture button listener, `CountDownTimerUI`, volume keys, and any other `takePicture()` call (`grep -rn "takePicture()"`). A `Boolean` as the last expression in a `View.OnClickListener` lambda is fine. Any `when` branch or expression-bodied function that now returns `Boolean` where `Unit` was expected needs a statement form.

`@SuppressLint("RestrictedApi")` stays on the function.

## Step 4: `RemoteCapture.kt`

An `object`, built like `PhotoboothPreview`: a weak activity ref and main-thread state.

### 4a. Result type
```kotlin
class CaptureFailure(val httpStatus: Int, message: String) : Exception(message)
```
`capture()` returns a `SessionPhoto` or throws `CaptureFailure`.

### 4b. State
- `private val main = Handler(Looper.getMainLooper())`
- `private var activity: WeakReference<MainActivity>? = null`
- `@Volatile var inFlight = false; private set`. It's set on the main thread, read by the server and `PhotoboothPreview`.
- `private var pending: CompletableFuture<SessionPhoto>? = null` (main thread only).

Constants: `AF_TIMEOUT_MS = 1000L`, `AF_AUTO_CANCEL_S = 3L`, `REQUEST_TIMEOUT_MS = 15_000L`.

### 4c. Attach / detach (from `MainActivity`, next to `PhotoboothPreview`)
- `fun attach(a: MainActivity) { activity = WeakReference(a) }`
- `fun detach(a: MainActivity)`: if it's the same activity, clear the ref. Then fail any pending capture: `pending?.let { finish(it, null, CaptureFailure(503, "Camera app left the foreground")) }`.

### 4d. `fun capture(): SessionPhoto` (server thread)
```kotlin
val future = CompletableFuture<SessionPhoto>()
main.post { start(future) }
try {
    return future.get(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
} catch (e: TimeoutException) {
    main.post { finish(future, null, CaptureFailure(504, "Capture timed out")) }
    throw CaptureFailure(504, "Capture timed out")
} catch (e: ExecutionException) {
    throw e.cause as? CaptureFailure ?: CaptureFailure(500, "Capture failed")
}
```

### 4e. `start(future)` (main thread)
1. `if (inFlight) { future.completeExceptionally(CaptureFailure(409, "Already taking a photo")); return }`
2. `val a = try { checkReady() } catch (e: CaptureFailure) { future.completeExceptionally(e); return }` (see 4g).
3. `inFlight = true; pending = future`
4. Build the AF action with a point that doesn't depend on any view:
   ```kotlin
   val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
   val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
       .setAutoCancelDuration(AF_AUTO_CANCEL_S, TimeUnit.SECONDS)
       .build()
   ```
5. Proceed exactly once, on whichever comes first:
   ```kotlin
   var proceeded = false
   val proceed = Runnable {
       if (proceeded) return@Runnable
       proceeded = true
       main.removeCallbacks(timeoutRunnable)
       shoot(future)
   }
   ```
   - `main.postDelayed(proceed /* as timeoutRunnable */, AF_TIMEOUT_MS)`
   - `val f = a.camConfig.camera!!.cameraControl.startFocusAndMetering(action)`, then `f.addListener(proceed, ContextCompat.getMainExecutor(a))`.
   - Wrap `startFocusAndMetering` in try/catch. On an exception, log it and just `proceed.run()`: a failed AF must never block the capture.
   - A failed or cancelled AF future is fine too. We only use it as a "done" signal, so don't call `get()` on it.

   Hold the timeout `Runnable` in a local `val` so you can remove it. `proceed` itself is also a valid key for `removeCallbacks`, so posting `proceed` and removing it works too.

### 4f. `shoot(future)` (main thread)
1. `if (pending !== future) return`. It was already failed (detach or timeout).
2. Re-check, since the phone may have changed mode during AF: `val a = try { checkReady() } catch (e: CaptureFailure) { finish(future, null, e); return }`.
3. Call:
   ```kotlin
   val started = a.imageCapturer.takePicture { item, error -> finish(future, item, error) }
   if (!started) finish(future, null, CaptureFailure(409, "Phone is busy, try again"))
   ```
   `finish` ignores any call for a future that's no longer `pending`, so late or duplicate callbacks are harmless.

### 4g. `checkReady(): MainActivity` (main thread)
Returns the activity, or throws a `CaptureFailure` when:
| Condition | Status | Message |
|---|---|---|
| `activity?.get()` is null, finishing or destroyed, or `!PhotoboothService.cameraInForeground` | 503 | `Open the Janky Photobooth app on the phone` |
| `a.javaClass != MainActivity::class.java` | 409 | `Capture only works in the main camera screen` |
| `a.camConfig.currentMode != CameraMode.CAMERA` | 409 | `Switch the phone to Camera mode` |
| `a.camConfig.camera == null` or `a.camConfig.imageCapture == null` | 503 | `Camera is starting, try again` |
| `a.cdTimer.isRunning` | 409 | `The phone's self-timer is running` |
| `a.imageCapturer.isTakingPicture` | 409 | `Phone is busy, try again` |
| `a.videoCapturer.isRecording` | 409 | `Phone is recording a video` |

Wrap these in `try { … } catch (e: UninitializedPropertyAccessException)` and map that to 503 `Camera is starting, try again`, the same way `PhotoboothPreview.isBusy` does. `checkReady` never looks at `inFlight`: step 4e checks that first.

### 4h. `finish(future, item, error)` (main thread)
```kotlin
if (pending !== future) return
pending = null
inFlight = false
if (item != null) {
    try { future.complete(PhotoboothSession.add(item)) }
    catch (e: Exception) { future.completeExceptionally(CaptureFailure(500, "Saved, but couldn't add it to the session")) }
} else {
    future.completeExceptionally(error as? CaptureFailure ?: CaptureFailure(500, "Capture failed: ${error?.message}"))
}
```
`PhotoboothSession.add` writes a small file on the main thread. That's acceptable, since it's a few KB and only once per photo. `detach` calls `finish(it, null, CaptureFailure(503, ...))` when `pending != null`.

Only `RemoteCapture` ever calls `PhotoboothSession.add`. That's what keeps the phone's own shots out of the session.

### 4i. Imports you'll need
`android.os.Handler`, `android.os.Looper`, `android.util.Log`, `androidx.camera.core.FocusMeteringAction`, `androidx.camera.core.SurfaceOrientedMeteringPointFactory`, `androidx.core.content.ContextCompat`, `app.grapheneos.camera.CameraMode`, `app.grapheneos.camera.CapturedItem`, `app.grapheneos.camera.ui.activities.MainActivity`, `java.lang.ref.WeakReference`, `java.util.concurrent.CompletableFuture`, `ExecutionException`, `TimeUnit`, `TimeoutException`.

## Step 5: Wire into existing photobooth code

### 5a. `MainActivity.kt` (upstream file)
In the existing Janky Photobooth blocks in `onResume` and `onPause`, add one line each next to `PhotoboothPreview`:
```kotlin
            PhotoboothPreview.attach(this)
            RemoteCapture.attach(this)
```
```kotlin
            PhotoboothPreview.detach(this)
            RemoteCapture.detach(this)
```
Plus the import `app.grapheneos.camera.photobooth.RemoteCapture`.

### 5b. `PhotoboothPreview.isBusy`
Add `RemoteCapture.inFlight ||` to the condition, so a viewer connecting during the AF wait doesn't rebind the camera under the capture.

### 5c. `PhotoboothService.onCreate`
Call `PhotoboothSession.init(applicationContext)` before the server starts. If the service has no `onCreate` override, add one that calls `super.onCreate()` first. The service always runs while `MainActivity` is resumed, so the store is ready before any capture.

## Step 6: Server routes (`PhotoboothServer.kt`)

### 6a. Routing
Replace the GET-only guard with routing on method + path. Keep the existing GET routes unchanged.
```kotlin
private val photoPath = Regex("^/api/photos/([^/]+)(/thumb)?$")

override fun serve(session: IHTTPSession): Response = try {
    val uri = session.uri
    val m = session.method
    val photoMatch = photoPath.matchEntire(uri)
    when {
        m == Method.GET && (uri == "/" || uri == "/index.html") -> asset("web/index.html", MIME_HTML)
        // … the other existing GET routes …
        m == Method.POST && uri == "/api/capture" -> capture()
        m == Method.GET && uri == "/api/session" -> json(PhotoboothSession.toJson())
        m == Method.POST && uri == "/api/session/end" -> json(PhotoboothSession.end())
        photoMatch != null -> photo(m, photoMatch.groupValues[1], photoMatch.groupValues[2].isNotEmpty())
        else -> notFoundOrMethod(uri)
    }
} catch (e: Exception) { /* existing 500 handling */ }
```
- `notFoundOrMethod`: return 405 if the path exists under another method, else 404. A simple version is fine: 405 for any known path, 404 otherwise.
- Add helpers `json(obj: JSONObject, status = OK)` (adds `Cache-Control: no-store`) and `error(status: Response.IStatus, message: String)` → `{"error": message}`. NanoHTTPD's `Response.Status` has no 504; add a small `IStatus` implementation for it or use `Response.Status.lookup(504)` if your NanoHTTPD version has it. If neither works, use 503.
- POST requests here have no body. Still read any body (`session.parseBody(HashMap())` inside a try) so keep-alive doesn't break if a client sends one.

### 6b. `capture()`
```kotlin
private fun capture(): Response = try {
    val p = RemoteCapture.capture()
    json(JSONObject().put("photo", JSONObject().put("id", p.id).put("takenAt", p.takenAt)))
} catch (e: CaptureFailure) {
    error(statusFor(e.httpStatus), e.message ?: "Capture failed")
}
```

### 6c. `photo(method, id, thumb)`
1. If `!PhotoboothSession.PHOTO_ID_REGEX.matches(id)`, return 404.
2. `val p = PhotoboothSession.find(id) ?: return 404`.
3. **GET thumb:** `SessionPhotos.thumbnail(context, p)` → `image/jpeg`, `Cache-Control: private, max-age=86400` (an id never changes content).
4. **GET full:** `SessionPhotos.open(context, p)` → `newFixedLengthResponse(OK, "image/jpeg", stream, length)` if `length >= 0`, else `newChunkedResponse`. Same cache header.
5. **DELETE** (not thumb): `SessionPhotos.delete(context, p)` → 204 (empty body). A `SecurityException` → 409 with the message from step 2c.
6. Anything else → 405.
7. A `FileNotFoundException` from 3 or 4 means it was deleted outside the app. Call `PhotoboothSession.remove(id)` and return 404, so the strip drops it on the next refresh.

### 6d. Status block
In `status()`, add:
```kotlin
put("session", PhotoboothSession.summaryJson())
put("capturing", RemoteCapture.inFlight)
```

## Step 7: Controller page (`assets/web/index.html`)

Keep everything that's there (stream, viewer id, take-over handling, status poll, fullscreen, status link) and add the controls below. Plain JS, no libraries. If the file passes about 300 lines, move the script to `web/app.js` and the styles to `web/app.css`, and add both routes to the server (`text/javascript`, `text/css`).

### 7a. Layout
- **Bottom bar**, fixed and full width, about 140 px tall, semi-transparent black:
  - **Left:** timer picker, a segmented control `Off | 2s | 3s | 5s`. Remember the choice in `localStorage` (`pb.timer`) and default to 3s.
  - **Centre:** a big round **capture button** (about 110 px, white ring), raised so it overlaps the top edge of the bar.
  - **Right:** an **End session** button.
  - **Above the bar:** the thumbnail strip, a horizontal scroll row (`overflow-x: auto`), newest on the right, auto-scrolled to the end when a photo is added. Each thumb is an `<img loading="lazy" src="/api/photos/{id}/thumb">`, about 96 px tall.
- **Countdown overlay:** a centred huge number (about 40vh font), white with a shadow, `pointer-events: none`.
- **Flash:** a full-screen white div that fades from opacity 0.9 to 0 over 300 ms at the shot.
- **"Hold still…" chip:** shown while the capture request is pending.
- **Viewer modal:** a full-screen dark backdrop with `<img src="/api/photos/{id}">` (`object-fit: contain`) and buttons **Delete** and **Close**. Tapping the backdrop also closes it.
- **Toast:** bottom-centre above the strip, auto-hides after 4 s, for errors.
- Move the existing `#statusLink` and the `#banner` position so the bottom bar doesn't cover them.

### 7b. Beeps (WebAudio)
```js
let audio;
function beep(freq, ms) {
  audio = audio || new (window.AudioContext || window.webkitAudioContext)();
  if (audio.state === 'suspended') audio.resume();
  const o = audio.createOscillator(), g = audio.createGain();
  o.frequency.value = freq; o.connect(g); g.connect(audio.destination);
  g.gain.setValueAtTime(0.4, audio.currentTime);
  g.gain.exponentialRampToValueAtTime(0.001, audio.currentTime + ms / 1000);
  o.start(); o.stop(audio.currentTime + ms / 1000);
}
```
Browsers only allow audio after a user gesture. The first call happens inside the capture-button tap, so it's allowed.

### 7c. Capture flow
State: `let phase = 'idle'` (`'idle' | 'countdown' | 'capturing'`) and `let countdownTimer`.
- **Capture tap:**
  - `idle` → start. If the timer is Off, shoot right away. Otherwise show `N`, `beep(880, 120)`, then every 1 s decrement, show and beep. At 0 hide the number and shoot.
  - `countdown` → cancel: clear the timer, hide the number, back to `idle`.
  - `capturing` → ignore.
- **shoot():** `phase = 'capturing'`, `beep(1320, 300)`, run the flash, show "Hold still…", disable the capture button. Then `fetch('/api/capture', {method: 'POST'})`:
  - `ok` → `refreshSession()`.
  - Not ok → `toast((await r.json()).error || 'Capture failed')`. If the body isn't JSON, use the status text.
  - Network error → `toast('Phone unreachable')`.
  - Finally → hide the chip, re-enable the button, `phase = 'idle'`.
- While a countdown or capture is running, disable the timer picker and End session.

### 7d. Session strip
- `let shownRevision = null`.
- In the existing `poll()`, after parsing status: `if (s.session && s.session.revision !== shownRevision) refreshSession()`.
- **refreshSession():** `GET /api/session` → set `shownRevision = data.revision` → redraw the strip from `data.photos`:
  - Reuse existing `<img>` elements by `data-id`, so thumbs don't reload and flicker.
  - Remove the ones that are gone.
  - Append new ones and scroll to the end if any were added.
- Run `refreshSession()` once on page load.
- Tapping a thumb opens the viewer with that id.

### 7e. Delete
Viewer **Delete** → `confirm('Delete this photo?')` → `fetch('/api/photos/' + id, {method: 'DELETE'})`:
- `204` → close the viewer, `refreshSession()`.
- Error → toast the error message.

### 7f. End session
**End session** → `confirm('End this session? The strip will be cleared.')` → `POST /api/session/end` → `refreshSession()`. (Phase 7 replaces this with the upload-progress and share-QR screen.)

### 7g. Small things
- If the stream is taken over by another tablet (the existing `takenOver` state), capture and the strip still work. Don't disable them.
- If `s.cameraInForeground` is false or `s.stream.unavailableReason` mentions the mode, capture will fail with a clear error anyway. No need to pre-disable the button, but it's fine to grey it out while `!s.cameraInForeground`.
- `s.capturing` is true while the phone is capturing. You may use it to show the "Hold still…" chip on a second tablet too. It's optional.

## Step 8: Build and verify
1. `./gradlew assembleDebug` (no dependency changes, so no verification-metadata update). Fix every compile error from the `takePicture()` signature change.
2. Install, open the app, scan the QR with the tablet (or open the URL in a desktop browser).
3. **Instant capture:** timer Off → tap. The phone plays its shutter, the tablet strip shows the photo within about 2 s, and it's in the phone's gallery.
4. **Timer:** 3s → you hear 3 beeps plus a higher shot beep, the photo appears, and the AF visibly re-focuses on the phone just before the shot.
5. **Phone shots stay out:** press the phone's shutter. The photo is in the gallery but **not** in the strip.
6. **Busy / wrong mode:** start the phone's self-timer, then capture from the tablet → toast "The phone's self-timer is running". Switch the phone to Video → toast "Switch the phone to Camera mode". Background the app → "Open the Janky Photobooth app on the phone".
7. **Double tap:** two quick captures from two browser tabs → one succeeds, the other gets 409.
8. **Viewer + delete:** open a thumb, delete. It disappears from the strip and from the phone's gallery.
9. **Restart:** force-stop the app mid-session and reopen it. The strip comes back with the same photos (same session id in `/api/session`).
10. **End session:** the strip clears and `/api/session` shows a new id. The old photos are still in the gallery.
11. **Stream + capture together:** capture while the live preview is showing. The stream may freeze for a moment but must resume, and the photo is saved.
12. **Bad input:** `GET /api/photos/../../etc/thumb` and `/api/photos/abc` return 404. `GET /api/capture` returns 405.
13. `./gradlew build` passes (CI runs it, including lint).

## Done when
- Every verify step above passes on a real phone (and the emulator if that's all you have, noting which).
- PLAN.md phase 3 links this doc. When the phase is merged, move this doc to `docs/archive/` like phases 1 and 2, and add a short "Results" section at the end.

## Results (2026-12-16, Android emulator; no real phone or tablet run recorded)
Numbers are the Step 8 checks. The controller page ran in a desktop browser.

| # | Result |
|---|---|
| 1, 13 | Pass: `./gradlew build`, lint included. |
| 2–3 | Pass: about 1.3 s for an instant capture. |
| 4 | Partial: countdown and cancel work. Beeps and the AF re-focus weren't checked. |
| 5 | Pass (volume key shutter). |
| 6–10 | Pass. The double request was sent with two concurrent `curl` calls. |
| 11 | Partial: the stream was still live after a capture. The freeze wasn't judged by eye. |
| 12 | Pass. |

- The page's script and styles moved to `web/app.js` and `web/app.css` (allowed by step 7).
- Known limit: if the app leaves the foreground while a photo is saving, it can reach the gallery but not the session.
