package app.grapheneos.camera.photobooth

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import app.grapheneos.camera.CameraMode
import app.grapheneos.camera.ui.activities.MainActivity
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/**
 * Tablet live preview: owns the analyzer and decides when its use case is bound.
 * State is only touched on the main thread, except where noted.
 */
object PhotoboothPreview {
    private const val TAG = "PhotoboothPreview"
    private const val GRACE_MS = 10_000L
    private const val RETRY_MS = 500L
    private const val MAX_FPS = 15

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    // only used on the analyzer thread
    private val encoder = MjpegEncoder()
    private val props = LiveProps()
    private var propsBroken = false
    private var lastFrameNs = 0L
    private val minFrameIntervalNs = 1_000_000_000L / MAX_FPS

    private var activity: WeakReference<MainActivity>? = null

    /** True while a viewer is connected, or the grace period after it left hasn't run out. */
    private var wanted = false

    /** True if the last startCamera() bound the stream use case. Read by the server for status. */
    @Volatile
    var bound = false
        private set

    /** Why the stream isn't available right now, or null. Read by the server for status. */
    @Volatile
    var unavailableReason: String? = "No camera bound yet"
        private set

    /** Lens of the last bind. Read by the server for status. */
    @Volatile
    var frontCamera = false
        private set

    private val dropWanted = Runnable {
        wanted = false
        reconcile()
    }
    private val retryReconcile = Runnable { reconcile() }

    /** MainActivity.onResume. The resume rebinds the camera anyway, so no reconcile here. */
    fun attach(a: MainActivity) {
        activity = WeakReference(a)
    }

    /** MainActivity.onPause. Frames can keep arriving until the camera stops, so drop them. */
    fun detach(a: MainActivity) {
        if (activity?.get() === a) activity = null
        main.removeCallbacks(retryReconcile)
        bound = false
        unavailableReason = "Camera app is not in the foreground"
        // on the analyzer thread, so a frame that is being encoded right now is cleared too
        executor.execute { FrameBus.clearLatest() }
    }

    /** Called from the server's threads when the viewer slot fills or empties. */
    fun onViewerChanged() {
        main.post {
            main.removeCallbacks(dropWanted)
            // read the slot here: a close and a new connection can post out of order
            if (FrameBus.hasViewer) {
                wanted = true
                reconcile()
            } else {
                // keep it bound for a while so a page reload doesn't cause two rebinds
                main.postDelayed(dropWanted, GRACE_MS)
            }
        }
    }

    /** Rebinds the camera if the stream should be added or removed and it's safe to do so. */
    private fun reconcile() {
        main.removeCallbacks(retryReconcile)
        val a = activity?.get() ?: return // next onResume rebinds and reads `wanted`
        if (a.isFinishing || a.isDestroyed) return
        if (!isEligible(a)) return // switching back to CAMERA mode rebinds anyway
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

    private fun isBusy(a: MainActivity) = try {
        RemoteCapture.inFlight ||
            a.imageCapturer.isTakingPicture || a.cdTimer.isRunning || a.videoCapturer.isRecording
    } catch (e: UninitializedPropertyAccessException) {
        true
    }

    /**
     * Called once per startCamera(). Returns the use case to add, or null.
     * [targetRotation] is the rotation to start with.
     * [isSupported] asks CameraX whether the current use cases plus the candidate can be bound.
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
            unavailableReason = "Stream only works in the main camera screen"
            return null
        }
        if (mode != CameraMode.CAMERA) {
            unavailableReason = "Stream only works in Camera mode (current: ${mode.name})"
            return null
        }
        if (!wanted) {
            unavailableReason = null // available, just nobody is watching
            return null
        }

        val size = if (aspectRatio == AspectRatio.RATIO_16_9) Size(1280, 720) else Size(1280, 960)
        val useCase = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(
                        AspectRatioStrategy(aspectRatio, AspectRatioStrategy.FALLBACK_RULE_AUTO)
                    )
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
            val reason = "This camera can't stream and take photos at the same time"
            unavailableReason = reason
            Log.w(TAG, reason)
            return null
        }

        useCase.setAnalyzer(executor, ::analyze)
        bound = true
        unavailableReason = null
        return useCase
    }

    /** Null if face tracking doesn't work on this phone, so the plain preview goes on. */
    private fun encodeWithProp(image: ImageProxy, filter: PhotoFilter, prop: Prop): ByteArray? {
        if (propsBroken) return null
        return try {
            val frame = image.toBitmap()
            props.encode(
                if (frame.isMutable) frame else frame.copy(Bitmap.Config.ARGB_8888, true),
                filter, prop, MjpegEncoder.QUALITY,
            )
        } catch (e: Throwable) { // a missing native library is an Error
            Log.e(TAG, "Face tracking failed", e)
            propsBroken = true
            null
        }
    }

    private fun analyze(image: ImageProxy) {
        try {
            // not bound: paused. No viewer: inside the grace period, so don't encode
            if (!bound || !FrameBus.hasViewer || RemoteCapture.editing) return
            val now = image.imageInfo.timestamp
            if (now - lastFrameNs < minFrameIntervalNs) return
            lastFrameNs = now
            val filter = PhotoFilters.current
            val jpeg = filter.prop?.let { encodeWithProp(image, filter, it) } ?: encoder.encode(image, filter)
            FrameBus.publish(jpeg, image.width, image.height)
        } catch (e: Exception) {
            Log.e(TAG, "Frame encode failed", e)
        } finally {
            image.close() // always, or CameraX stops delivering frames
        }
    }
}
