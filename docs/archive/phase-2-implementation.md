# Phase 2 Implementation: Live preview (MJPEG)

Step-by-step instructions for Phase 2 of [PLAN.md](../../PLAN.md). Read [CLAUDE.md](../../CLAUDE.md) and [PHOTOBOOTH.md](../../PHOTOBOOTH.md) first. Phase 1 is done: see [phase-1-implementation.md](phase-1-implementation.md) for what already exists (`photobooth/` package, NanoHTTPD server, foreground service).

**Goal:** the tablet opens the phone's URL and sees a full-screen live preview of the camera (MJPEG, ~720p, ~15 fps). The phone only produces the stream while a tablet is watching, and only one tablet can watch at a time.

**Out of scope for Phase 2:** capture, gallery, HTTPS, auth, thermal throttling, robust reconnect logic. Don't add them yet.

## Decisions already made (don't revisit)
- **Transport:** MJPEG over plain HTTP: `GET /stream` returns `multipart/x-mixed-replace; boundary=frame`. The tablet shows it with a plain `<img>`.
- **Bind only while watching:** the `ImageAnalysis` use case is added to the camera session **only while a `/stream` viewer is connected**. The viewer connecting triggers a camera rebind that adds it. When the viewer leaves, wait a **10 s grace period** (so a page reload doesn't cause two rebinds), then rebind without it. Each rebind briefly freezes the phone's preview (~0.3 s). That's accepted.
- **Never rebind at a bad moment:** don't rebind while a photo is being taken, the self-timer is counting down, or a video is recording. Retry every 500 ms until it's safe.
- **Where the stream is available:** only in the plain `MainActivity` (not its subclasses) and only in `CameraMode.CAMERA` (the normal photo mode, no vendor extension). In every other mode, `/stream` stays connected but shows a placeholder frame, and `/api/status` explains why.
- **Check support before binding:** before adding the use case, ask CameraX whether the camera supports the combination (`CameraInfo.isSessionConfigSupported`). If it doesn't, don't add it and report the reason. Never risk breaking photo capture for the stream.
- **Encoding:** YUV_420_888 → NV21 → `android.graphics.YuvImage.compressToJpeg`, JPEG quality 70. No new dependencies.
- **Size:** target 960×720 for 4:3 or 1280×720 for 16:9, following the photo aspect ratio setting.
- **Frame rate:** at most 15 fps, enforced by skipping frames in the analyzer.
- **Rotation:** CameraX rotates the frames (`setOutputImageRotationEnabled(true)`). The use case is stored in `CamConfig.iAnalyzer`, which `MainActivity.onOrientationChange` already keeps rotated, so the stream follows the phone's physical orientation like saved photos do.
- **Mirroring:** frames are never mirrored on the phone. For the front camera, `/api/status` says `mirrored: true` and the web page flips the image with CSS.
- **One viewer at a time, newest wins:** only one `/stream` connection is served. A new connection **takes over**: the old one is ended immediately and stops counting as a viewer. Rejecting newcomers instead would be fragile: after a Wi-Fi blip the old connection can sit half-open for minutes (a blocked socket write only fails when TCP gives up), and it would lock the tablet out.
  - Each page load picks a random `viewer` id and sends it as `/stream?viewer=<id>`. `/api/status` reports the current viewer's id. A page that sees a different id was taken over: it shows a "Show it here" button and does **not** reconnect on its own, so two tablets never fight over the stream.
- **Frame hand-off:** one "latest frame" slot. A slow viewer skips frames; nothing queues up.

## Files at a glance
| File | Change |
|---|---|
| `app/src/main/java/app/grapheneos/camera/photobooth/FrameBus.kt` | new: latest-frame slot + the single viewer slot |
| `app/src/main/java/app/grapheneos/camera/photobooth/MjpegEncoder.kt` | new: YUV → JPEG |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothPreview.kt` | new: analyzer, bind decisions, rebind scheduling |
| `app/src/main/java/app/grapheneos/camera/photobooth/MjpegInputStream.kt` | new: the multipart stream for the viewer |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothServer.kt` | new routes, status fields |
| `app/src/main/java/app/grapheneos/camera/CamConfig.kt` | one small hook in `startCamera()` |
| `app/src/main/java/app/grapheneos/camera/ui/activities/MainActivity.kt` | attach/detach in `onResume`/`onPause` |
| `app/src/main/assets/web/index.html` | replaced: controller page with the live stream |
| `app/src/main/assets/web/status.html` | new: the old Phase 1 status page, moved |

Keep edits to existing upstream files (`CamConfig.kt`, `MainActivity.kt`) to the few lines shown here, each marked with a `// Janky Photobooth` comment. Everything else goes in the `photobooth` package.

## How the pieces fit

```
tablet ── GET /stream?viewer=<id> ──► PhotoboothServer ──► MjpegInputStream(token)
                                                   │ open:  token = FrameBus.connect(id)   ─┐  (ends any previous viewer)
                                                   │ read:  FrameBus.awaitNewer(..., token) │
                                                   │ close: FrameBus.disconnect(token)     ─┤
                                                                                            ▼
                                       PhotoboothPreview.onViewerChanged(hasViewer) → main thread
                                                   │ reconcile(): wanted != bound and safe?
                                                   ▼
                                     camConfig.startCamera(forced = true)
                                                   │ (inside startCamera, the hook calls)
                                                   ▼
                       PhotoboothPreview.streamUseCaseForBind(...) → ImageAnalysis or null
                                                   │ analyzer thread
                                                   ▼
                              MjpegEncoder → FrameBus.publish(jpeg)  → wakes the viewer's stream
```

Threads:
- **Main thread:** all `PhotoboothPreview` state changes and every `startCamera()` call. Post to it with a `Handler(Looper.getMainLooper())`.
- **Analyzer thread:** one single-thread executor owned by `PhotoboothPreview`. Only encodes and publishes.
- **NanoHTTPD threads:** one per HTTP connection. They block inside `MjpegInputStream.read()`.

---

## Step 1: `FrameBus.kt`

A thread-safe singleton: the latest JPEG, a sequence number, and the single viewer slot.

The viewer slot holds a **token** (a number that increases with every connection) and the viewer's id from the URL. Only the stream that holds the current token is served. When a new viewer connects, the token changes, and the old stream notices on its next read and ends.

```kotlin
package app.grapheneos.camera.photobooth

import android.os.SystemClock

/** Hands the newest preview JPEG from the analyzer thread to the HTTP stream threads. */
object FrameBus {
    class Frame(val seq: Long, val jpeg: ByteArray, val width: Int, val height: Int, val atMs: Long)

    private val lock = Object()
    private var latest: Frame? = null
    private var nextSeq = 1L

    // the single viewer slot; token 0 means "nobody"
    private var nextToken = 1L
    private var viewerToken = 0L
    private var viewerId: String? = null

    // fps measurement
    private var fpsWindowStart = SystemClock.elapsedRealtime()
    private var fpsWindowCount = 0
    @Volatile var measuredFps = 0.0
        private set

    val hasViewer: Boolean get() = synchronized(lock) { viewerToken != 0L }
    val currentViewerId: String? get() = synchronized(lock) { viewerId }
    val latestFrame: Frame? get() = synchronized(lock) { latest }

    fun isCurrent(token: Long): Boolean = synchronized(lock) { token == viewerToken }

    fun publish(jpeg: ByteArray, width: Int, height: Int) {
        synchronized(lock) {
            latest = Frame(nextSeq++, jpeg, width, height, SystemClock.elapsedRealtime())
            lock.notifyAll()
        }
        val now = SystemClock.elapsedRealtime()
        fpsWindowCount++
        if (now - fpsWindowStart >= 1000) {
            measuredFps = fpsWindowCount * 1000.0 / (now - fpsWindowStart)
            fpsWindowStart = now
            fpsWindowCount = 0
        }
    }

    /**
     * Blocks until a frame newer than [afterSeq] exists, [timeoutMs] passes, or [token] is no
     * longer the current viewer. Returns the newer frame, or null on timeout or takeover
     * (the caller checks [isCurrent] to tell them apart).
     */
    fun awaitNewer(afterSeq: Long, timeoutMs: Long, token: Long): Frame? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        synchronized(lock) {
            while (true) {
                if (token != viewerToken) return null
                val f = latest
                if (f != null && f.seq > afterSeq) return f
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) return null
                lock.wait(left)
            }
        }
    }

    /** Makes [id] the viewer, ending any previous one. Returns this connection's token. */
    fun connect(id: String): Long {
        val hadViewer: Boolean
        val token: Long
        synchronized(lock) {
            hadViewer = viewerToken != 0L
            token = nextToken++
            viewerToken = token
            viewerId = id
            lock.notifyAll() // wakes the old stream so it sees it was taken over
        }
        if (!hadViewer) PhotoboothPreview.onViewerChanged(true)
        return token
    }

    /** Called when a stream closes. Does nothing if that stream was already taken over. */
    fun disconnect(token: Long) {
        synchronized(lock) {
            if (token != viewerToken) return
            viewerToken = 0L
            viewerId = null
        }
        PhotoboothPreview.onViewerChanged(false)
    }

    /** Called when the stream use case is unbound, so stale frames aren't served as live. */
    fun clearLatest() {
        synchronized(lock) { latest = null }
        measuredFps = 0.0
    }
}
```

Notes:
- A takeover keeps the slot occupied, so it calls neither `onViewerChanged(true)` nor `onViewerChanged(false)` and causes no camera rebind.
- The old stream's thread may stay blocked in a socket write after a takeover (half-open connection). That's harmless: it's no longer counted, and the thread dies when TCP gives up.
- `measuredFps` is updated only from the analyzer thread, so the counters don't need the lock.
- When nothing publishes, `measuredFps` keeps its last value. `clearLatest()` resets it to 0 when the stream is unbound.

## Step 2: `MjpegEncoder.kt`

Converts one `ImageProxy` (YUV_420_888) to a JPEG. Handles row and pixel strides correctly, because on many devices the U/V planes are interleaved (pixelStride 2) and rows are padded.

```kotlin
package app.grapheneos.camera.photobooth

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

class MjpegEncoder(private val quality: Int = 70) {
    private var nv21 = ByteArray(0)
    private val out = ByteArrayOutputStream(256 * 1024)

    fun encode(image: ImageProxy): ByteArray {
        val w = image.width
        val h = image.height
        val needed = w * h * 3 / 2
        if (nv21.size != needed) nv21 = ByteArray(needed)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        // Y: copy row by row (rowStride may be > width)
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        var pos = 0
        for (row in 0 until h) {
            yBuf.position(row * yRowStride)
            yBuf.get(nv21, pos, w)
            pos += w
        }

        // VU interleaved (NV21 order is V then U)
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vPixStride = vPlane.pixelStride
        for (row in 0 until h / 2) {
            for (col in 0 until w / 2) {
                nv21[pos++] = vBuf.get(row * vRowStride + col * vPixStride)
                nv21[pos++] = uBuf.get(row * uRowStride + col * uPixStride)
            }
        }

        out.reset()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)
        return out.toByteArray()
    }
}
```

Notes:
- Use absolute `get(index)`. Don't use relative reads on the U/V buffers.
- `yBuf.get(nv21, pos, w)` uses the buffer's position, so set it each row as shown.
- `image.width` / `image.height` are already the rotated size because rotation output is enabled.

## Step 3: `PhotoboothPreview.kt`

This is the brain of the feature: it owns the analyzer and decides when the stream should be bound.

### 3a. State (all touched only on the main thread, except where marked `@Volatile`)

```kotlin
package app.grapheneos.camera.photobooth

object PhotoboothPreview {
    private const val TAG = "PhotoboothPreview"
    private const val GRACE_MS = 10_000L
    private const val RETRY_MS = 500L
    private const val MAX_FPS = 15

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val encoder = MjpegEncoder()

    private var activity: WeakReference<MainActivity>? = null

    /** True while a viewer is connected, or the grace period after it left hasn't run out. */
    private var wanted = false

    /** True if the last startCamera() bound the stream use case. Volatile: read by the server for status. */
    @Volatile var bound = false
        private set

    /** Why the stream isn't available right now, or null. Volatile: read by the server for status. */
    @Volatile var unavailableReason: String? = "No camera bound yet"
        private set

    /** Lens of the last bind. Volatile: read by the server for status. */
    @Volatile var frontCamera = false
        private set

    private var lastFrameNs = 0L
    private val minFrameIntervalNs = 1_000_000_000L / MAX_FPS

    private val dropWanted = Runnable { wanted = false; reconcile() }
    private val retryReconcile = Runnable { reconcile() }
    ...
}
```

### 3b. Activity attach/detach

```kotlin
/** MainActivity.onResume (plain MainActivity only). The resume rebinds the camera anyway, so no reconcile here. */
fun attach(a: MainActivity) { activity = WeakReference(a) }

/** MainActivity.onPause (plain MainActivity only). CameraX stops delivering frames now. */
fun detach(a: MainActivity) {
    if (activity?.get() === a) activity = null
    main.removeCallbacks(retryReconcile)
    bound = false
    unavailableReason = "Camera app is not in the foreground"
    FrameBus.clearLatest()
}
```

### 3c. Viewer changes (called from NanoHTTPD threads)

```kotlin
fun onViewerChanged(hasViewer: Boolean) {
    main.post {
        main.removeCallbacks(dropWanted)
        if (hasViewer) {
            wanted = true
            reconcile()
        } else {
            // keep it bound for a while so a page reload doesn't cause two rebinds
            main.postDelayed(dropWanted, GRACE_MS)
        }
    }
}
```

### 3d. `reconcile()`: rebind when needed and safe (main thread)

```kotlin
private fun reconcile() {
    main.removeCallbacks(retryReconcile)
    val a = activity?.get() ?: return            // next onResume rebinds and reads `wanted`
    if (a.isFinishing || a.isDestroyed) return
    if (!isEligible(a)) return                    // switching back to CAMERA mode rebinds anyway
    if (wanted == bound) return
    if (isBusy(a)) {
        main.postDelayed(retryReconcile, RETRY_MS)
        return
    }
    Log.i(TAG, "Rebinding camera, stream wanted=$wanted")
    a.camConfig.startCamera(forced = true)
}

private fun isEligible(a: MainActivity) =
    a.javaClass == MainActivity::class.java && a.camConfig.currentMode == CameraMode.CAMERA

private fun isBusy(a: MainActivity) =
    a.imageCapturer.isTakingPicture || a.cdTimer.isRunning || a.videoCapturer.isRecording
```

`imageCapturer`, `videoCapturer` and `cdTimer` are public `lateinit var`s in `MainActivity`. Wrap the body of `isBusy` in `try { … } catch (e: UninitializedPropertyAccessException) { true }`, which treats "not initialized" as busy.

### 3e. The bind hook (called by `CamConfig.startCamera()` on the main thread)

```kotlin
/**
 * Called once per startCamera(). Returns the use case to add, or null.
 * [targetRotation] is the rotation to start with.
 * [isSupported] asks CameraX whether the current use cases plus the candidate can be bound together.
 */
fun streamUseCaseForBind(
    a: MainActivity,
    mode: CameraMode,
    aspectRatio: Int,
    lensFacing: Int,
    targetRotation: Int,
    isSupported: (ImageAnalysis) -> Boolean,
): ImageAnalysis? {
    bound = false
    frontCamera = lensFacing == CameraSelector.LENS_FACING_FRONT
    FrameBus.clearLatest()

    if (a.javaClass != MainActivity::class.java) {
        unavailableReason = "Stream only works in the main camera screen"; return null
    }
    if (mode != CameraMode.CAMERA) {
        unavailableReason = "Stream only works in Camera mode (current: ${mode.name})"; return null
    }
    if (!wanted) {
        unavailableReason = null   // available, just nobody is watching
        return null
    }

    val size = if (aspectRatio == AspectRatio.RATIO_16_9) Size(1280, 720) else Size(960, 720)
    val useCase = ImageAnalysis.Builder()
        .setResolutionSelector(
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy(aspectRatio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
                .setResolutionStrategy(
                    ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                )
                .build()
        )
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        .setOutputImageRotationEnabled(true)
        .setTargetRotation(targetRotation)
        .build()

    if (!isSupported(useCase)) {
        unavailableReason = "This camera can't stream and take photos at the same time"
        Log.w(TAG, unavailableReason!!)
        return null
    }

    useCase.setAnalyzer(executor, ::analyze)
    bound = true
    unavailableReason = null
    return useCase
}
```

The probe costs ~100 ms per bind. That's fine because it only runs while someone is watching. Don't cache it.

### 3f. The analyzer (analyzer thread)

```kotlin
private fun analyze(image: ImageProxy) {
    try {
        if (!FrameBus.hasViewer) return             // inside the grace period: don't encode
        val now = image.imageInfo.timestamp
        if (now - lastFrameNs < minFrameIntervalNs) return
        lastFrameNs = now
        val jpeg = encoder.encode(image)
        FrameBus.publish(jpeg, image.width, image.height)
    } catch (e: Exception) {
        Log.e(TAG, "Frame encode failed", e)
    } finally {
        image.close()                               // always, or CameraX stops delivering frames
    }
}
```

`lastFrameNs` and `encoder` are only used on the analyzer thread.

### 3g. Imports you'll need
`android.os.Handler`, `android.os.Looper`, `android.util.Log`, `android.util.Size`, `androidx.camera.core.AspectRatio`, `androidx.camera.core.CameraSelector`, `androidx.camera.core.ImageAnalysis`, `androidx.camera.core.ImageProxy`, `androidx.camera.core.resolutionselector.AspectRatioStrategy`, `androidx.camera.core.resolutionselector.ResolutionSelector`, `androidx.camera.core.resolutionselector.ResolutionStrategy`, `app.grapheneos.camera.CameraMode`, `app.grapheneos.camera.ui.activities.MainActivity`, `java.lang.ref.WeakReference`, `java.util.concurrent.Executors`.

## Step 4: Hook into `CamConfig.startCamera()`

There's one insertion in `CamConfig.kt`. Find this block in `startCamera()` (around line 1904, right after the `if (isVideoMode && snapshotUseCase != null) { ... }` snapshot probe block):

```kotlin
        try {
            val sessionConfig = SessionConfig(
                useCases = useCasesList,
                preferredFeatureGroup = preferredFeatures
            )
```

Insert **immediately before** that `try {`:

```kotlin
        // Janky Photobooth: tablet live preview, bound only while a tablet is watching
        PhotoboothPreview.streamUseCaseForBind(
            mActivity, currentMode, aspectRatio, lensFacing,
            imageCapture?.targetRotation ?: rotation,
        ) { candidate ->
            try {
                cameraProvider?.getCameraInfo(cameraSelector)?.isSessionConfigSupported(
                    SessionConfig(useCases = useCasesList + candidate)
                ) == true
            } catch (e: IllegalArgumentException) {
                false
            }
        }?.let {
            useCasesList.add(it)
            iAnalyzer = it // MainActivity.onOrientationChange keeps iAnalyzer's rotation current
        }
```

And add the import `import app.grapheneos.camera.photobooth.PhotoboothPreview`.

Why here:
- `cameraSelector`, `useCasesList`, `imageCapture` and `rotation` are all final at this point.
- The hook is called on **every** bind, including binds in other modes. That's how `bound`/`unavailableReason` stay correct when the operator switches modes.
- In QR mode the hook returns null (mode isn't `CAMERA`), so the QR analyzer in `iAnalyzer` is untouched.
- Extension modes (Night, HDR, …) aren't `CAMERA`, so the extension bind path is untouched.
- The probe uses no feature group (`preferredFeatures` is only non-empty in video mode, which is excluded).

Do **not** change anything else in `startCamera()`.

## Step 5: Attach/detach in `MainActivity`

There are two existing Phase 1 blocks. Extend them; don't add new ones.

In `onResume()`, the existing block:
```kotlin
        if (javaClass == MainActivity::class.java) {
            PhotoboothService.cameraInForeground = true
            PhotoboothService.start(this)
        }
```
becomes:
```kotlin
        if (javaClass == MainActivity::class.java) {
            PhotoboothService.cameraInForeground = true
            PhotoboothService.start(this)
            PhotoboothPreview.attach(this)
        }
```
`attach` must run before `camConfig.initializeCamera(true)` further down in `onResume`, which it does.

In `onPause()`, the existing one-liner:
```kotlin
        if (javaClass == MainActivity::class.java) PhotoboothService.cameraInForeground = false // Janky Photobooth
```
becomes:
```kotlin
        if (javaClass == MainActivity::class.java) { // Janky Photobooth
            PhotoboothService.cameraInForeground = false
            PhotoboothPreview.detach(this)
        }
```

Add the import `import app.grapheneos.camera.photobooth.PhotoboothPreview`.

`PhotoboothPreview.isBusy()` reads `imageCapturer`, `videoCapturer` and `cdTimer`. They're public `lateinit var`s, so no visibility change is needed. They're always initialized by the time `onResume` runs, but keep the `UninitializedPropertyAccessException` guard from step 3d anyway.

## Step 6: `MjpegInputStream.kt`

One instance per `/stream` connection. NanoHTTPD reads from it in a loop and writes each chunk to the socket. When the client disconnects, NanoHTTPD's write fails and it calls `close()` on the response, which closes this stream.

Behavior:
- It's constructed with the `token` that `FrameBus.connect()` returned. `close()` calls `FrameBus.disconnect(token)` **exactly once** (guard with an `AtomicBoolean`).
- `read()` serves the bytes of the current "part". When a part is used up, it builds the next one:
  1. If `!FrameBus.isCurrent(token)` (taken over), return -1. This ends the HTTP response.
  2. `FrameBus.awaitNewer(lastSeq, 2000, token)`.
  3. If a newer frame arrived, use it.
  4. If it returned null and the stream was taken over meanwhile, return -1.
  5. Otherwise it timed out: resend the latest frame if there is one, or else send the **placeholder JPEG** (see below). Resending keeps the connection alive and lets a dead socket be detected.
- Part format (CRLF line endings):
  ```
  --frame\r\n
  Content-Type: image/jpeg\r\n
  Content-Length: <n>\r\n
  \r\n
  <jpeg bytes>\r\n
  ```
- After `close()`, `read()` returns -1.

```kotlin
package app.grapheneos.camera.photobooth

class MjpegInputStream(private val token: Long) : InputStream() {
    private val closed = AtomicBoolean(false)
    private var part = ByteArray(0)
    private var pos = 0
    private var lastSeq = 0L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed.get()) return -1
        if (pos >= part.size) {
            if (!nextPart()) return -1   // taken over by a newer viewer
        }
        val n = minOf(len, part.size - pos)
        System.arraycopy(part, pos, b, off, n)
        pos += n
        return n
    }

    /** Builds the next part. Returns false if this stream was taken over and must end. */
    private fun nextPart(): Boolean {
        if (closed.get() || !FrameBus.isCurrent(token)) return false
        val frame = FrameBus.awaitNewer(lastSeq, 2000, token)
        if (frame == null && !FrameBus.isCurrent(token)) return false
        val jpeg = when {
            frame != null -> { lastSeq = frame.seq; frame.jpeg }
            else -> FrameBus.latestFrame?.jpeg ?: Placeholder.jpeg(PhotoboothPreview.unavailableReason)
        }
        val header = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)
        part = ByteArray(header.size + jpeg.size + 2).also {
            System.arraycopy(header, 0, it, 0, header.size)
            System.arraycopy(jpeg, 0, it, header.size, jpeg.size)
            it[it.size - 2] = '\r'.code.toByte()
            it[it.size - 1] = '\n'.code.toByte()
        }
        pos = 0
        return true
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) FrameBus.disconnect(token)
    }
}
```

### Placeholder frame

Add a small `object Placeholder` (in the same file or its own `Placeholder.kt`). `jpeg(reason: String?)` returns a 960×720 dark grey JPEG with centered white text:
- `"Waiting for camera…"` if `reason` is null;
- the reason text otherwise.

Draw it with `Bitmap.createBitmap(960, 720, ARGB_8888)` + `Canvas` + `Paint` (text size ~40, anti-alias), then `bitmap.compress(JPEG, 80, out)`. Cache the last result by reason string so it isn't redrawn every 2 s.

## Step 7: Server routes and status (`PhotoboothServer.kt`)

### 7a. Routing
Extend the `when (session.uri)` in `serve()`:

```kotlin
"/", "/index.html" -> asset("web/index.html", MIME_HTML)
"/status.html" -> asset("web/status.html", MIME_HTML)
"/api/status" -> status()
"/stream" -> stream(session)
"/api/frame.jpg" -> singleFrame()
```

### 7b. `stream()`

```kotlin
private fun stream(session: IHTTPSession): Response {
    val id = session.parameters["viewer"]?.firstOrNull()
        ?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
        ?: "anonymous"
    val token = FrameBus.connect(id) // ends any previous viewer
    return try {
        newChunkedResponse(
            Response.Status.OK, "multipart/x-mixed-replace; boundary=frame", MjpegInputStream(token)
        ).apply {
            addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
            addHeader("Pragma", "no-cache")
            addHeader("Connection", "close")
        }
    } catch (e: Exception) {
        FrameBus.disconnect(token) // don't leave a phantom viewer bound
        throw e
    }
}
```

- The route becomes `"/stream" -> stream(session)`.
- `session.parameters` is NanoHTTPD 2.3.1's `Map<String, List<String>>` of query parameters.
- The id is validated because it's echoed back in `/api/status`.
- NanoHTTPD 2.3.1 only gzips `text/*` and JSON MIME types, so the multipart stream isn't gzipped. Don't call `setGzipEncoding(true)`.

### 7c. `singleFrame()`
Returns `FrameBus.latestFrame?.jpeg` as `image/jpeg` with `Cache-Control: no-store`, or 404 `"No frame"` when there is none. This is for debugging only. It isn't a viewer, so it never triggers a bind and never takes over the stream.

### 7d. Status additions
In `status()`, add:

```kotlin
put("stream", JSONObject().apply {
    put("viewer", FrameBus.currentViewerId ?: JSONObject.NULL)
    put("bound", PhotoboothPreview.bound)
    put("fps", Math.round(FrameBus.measuredFps * 10) / 10.0)
    put("width", FrameBus.latestFrame?.width ?: JSONObject.NULL)
    put("height", FrameBus.latestFrame?.height ?: JSONObject.NULL)
    put("mirrored", PhotoboothPreview.frontCamera)
    put("unavailableReason", PhotoboothPreview.unavailableReason ?: JSONObject.NULL)
})
put("batteryTempC", batteryTempC() ?: JSONObject.NULL)
```

with:

```kotlin
private fun batteryTempC(): Double? {
    val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
    val tenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
    return if (tenths == Int.MIN_VALUE) null else tenths / 10.0
}
```

`registerReceiver(null, …)` for a sticky broadcast registers nothing, so it's safe to call on every request.

## Step 8: Web pages

### 8a. Move the Phase 1 page
`git mv app/src/main/assets/web/index.html app/src/main/assets/web/status.html`. Change its `<h1>`/`<title>` to "Janky Photobooth: status". Add rows for `stream.viewer`, `stream.bound`, `stream.fps`, `stream.width×height`, `stream.unavailableReason` and `batteryTempC`.

### 8b. New `index.html` (controller)
Plain HTML/CSS/JS in one file, with no external resources (the tablet may have no internet).

Layout:
- Black full-viewport background. `<img id="live">` fills the viewport with `object-fit: contain` (`width: 100vw; height: 100vh`).
- A top-left overlay in small, semi-transparent text: `● LIVE 14.8 fps · 🔋 82% · 36.5 °C`.
- A top-right **Fullscreen** button that calls `document.documentElement.requestFullscreen()` and hides itself while in fullscreen.
- A centered red banner, hidden by default, for problems:
  - `/api/status` fetch fails → "Phone unreachable, retrying…"
  - `cameraInForeground` is false → "Open the Janky Photobooth app on the phone"
  - `stream.unavailableReason` is not null → show that text.
- A centered "taken over" panel, hidden by default: "Another screen is showing the preview" with a large **Show it here** button.
- A small link to `/status.html` in a corner.

Behavior:
- On load, create a viewer id: `const myId = Math.random().toString(36).slice(2, 12)`. Don't use `crypto.randomUUID()`: it's missing on plain-HTTP pages.
- `connect()` sets `takenOver = false`, hides the panel and sets `live.src = '/stream?viewer=' + myId + '&t=' + Date.now()`. Call it on load.
- `live.onerror` → if `takenOver` is false, hide the image, wait 2 s and call `connect()` again. That's enough reconnect logic for now (phase 8 hardens it).
- Poll `/api/status` every 2 s with `cache: 'no-store'`. Update the overlay and banner. Set `live.style.transform = s.stream.mirrored ? 'scaleX(-1)' : ''`.
- **Takeover detection:** keep a flag `seenSelf`. `connect()` resets it to false. Each poll sets it to true when `s.stream.viewer === myId`.

  The flag matters: right after a reload, the first poll can still show the *previous* page's id before this page's stream has connected. That must not count as a takeover.

  If `seenSelf` is true and the status poll shows `s.stream.viewer` is set and isn't `myId`, then:
  - set `takenOver = true`;
  - set `live.removeAttribute('src')` so the page stops loading the image;
  - show the "taken over" panel.
  
  **Show it here** calls `connect()`, which takes the stream back. Never reconnect on your own while `takenOver` is true. Otherwise two tablets would keep stealing the stream from each other.
- `stream.viewer` null with the page not taken over is normal for a moment after a reconnect. Don't treat it as a takeover.

## Step 9: Build and verify

1. From the repo root: `./gradlew assembleDebug`. No dependencies were added, so `verification-metadata.xml` doesn't change. Fix any warnings you introduced.
2. Install, open the app on the phone, and open the URL on the tablet (from the Phase 1 QR code).

Manual checks (report the results of each):

| # | Check | Expected |
|---|---|---|
| 1 | Phone open, no tablet connected | `/status.html` shows `bound: false`, `viewer: null`, no reason. Phone preview is unchanged. |
| 2 | Open `/` on the tablet | The phone preview freezes ~0.3 s once, then the tablet shows live video. `bound: true`, fps ≈ 13–15. |
| 3 | Wave at the phone | Lag is under ~0.5 s. Write down the measured value. |
| 4 | Rotate the phone to landscape | The tablet image turns upright, matching how photos would be saved. |
| 5 | Reload the tablet page | No second freeze on the phone (grace period). |
| 6 | Close the tablet tab, wait 15 s | One freeze on the phone, then `bound: false`. |
| 7 | While streaming, take a photo on the phone | The photo saves fine. Compare its resolution with a photo taken while nobody is watching. **Write down both.** |
| 8 | While streaming, start the self-timer on the phone, then reload the tablet within the grace period, then close it | No rebind happens during the countdown. The rebind happens after the countdown ends. |
| 9 | While streaming, switch to Video, Night or QR mode | The tablet shows the placeholder with the reason. Switching back to Camera resumes the stream. |
| 10 | Switch to the front camera | The tablet image is mirrored (selfie view). |
| 11 | Open `/` in a second tab or on a second device | The second one takes over with no phone rebind. Within ~2 s the first shows "Another screen is showing the preview" and stays put (no fighting). **Show it here** on the first takes it back. |
| 12 | Close the viewer tab while the other one shows "taken over" | After 10 s, one phone rebind (`bound: false`). The taken-over page doesn't reconnect on its own. |
| 13 | Press home on the phone | The tablet shows "Open the Janky Photobooth app…". Reopen the app → the stream resumes on its own. |
| 14 | Stream for 15 min | Write down `batteryTempC` at the start and end. |

If check 7 shows a lower photo resolution while streaming, **don't try to work around it**. Write it down; it's a known trade-off of binding a third stream.

## Done when
- Every check above passes or has a written result.
- `git diff` on `CamConfig.kt` and `MainActivity.kt` shows only the lines from steps 4 and 5.
- [PLAN.md](../../PLAN.md) phase 2 has a "Detailed steps" link to this file.

## Results (2026-12-16, Android emulator, not yet a real phone or tablet)

| # | Result |
|---|---|
| 1 | Pass. |
| 2 | Pass: ~15 fps. Frames were 480×640, not 960×720 (check on a real phone). The freeze wasn't judged by eye. |
| 3 | **Not tested** (needs real hardware). |
| 4 | Partial: the frame switches to 640×480 on rotation. The emulator can't show that it's upright. |
| 5–6 | Pass. |
| 7 | Pass: 1280×960 both while streaming and with nobody watching. |
| 8 | Pass: the rebind waited for the 10 s countdown to finish. |
| 9–12 | Pass. |
| 13 | Pass after a fix: frames still arrive briefly after `onPause` (step 3b assumes they don't). |
| 14 | **Not tested** (emulator battery temperature is fake). |
