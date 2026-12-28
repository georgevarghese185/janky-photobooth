package app.grapheneos.camera.photobooth

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.core.content.ContextCompat
import app.grapheneos.camera.CameraMode
import app.grapheneos.camera.CapturedItem
import app.grapheneos.camera.ui.activities.MainActivity
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class CaptureFailure(val httpStatus: Int, message: String) : Exception(message)

/**
 * Takes a photo on behalf of the tablet, through the app's normal capture and save path.
 * State is only touched on the main thread, except where noted. This is the only thing that adds
 * photos to the session, which keeps the phone's own shots out of it.
 */
object RemoteCapture {
    private const val TAG = "RemoteCapture"
    private const val AF_TIMEOUT_MS = 1000L
    private const val AF_AUTO_CANCEL_S = 3L
    private const val REQUEST_TIMEOUT_MS = 15_000L
    private const val END_TIMEOUT_MS = 5_000L

    private val main = Handler(Looper.getMainLooper())
    private var activity: WeakReference<MainActivity>? = null
    private var appContext: Context? = null
    private var pending: CompletableFuture<SessionPhoto>? = null
    private val framer = Executors.newSingleThreadExecutor()

    /** Read by the server and PhotoboothPreview. */
    @Volatile
    var inFlight = false
        private set

    /** Photos the camera has taken for the tablet. The screens flash when it goes up. */
    @Volatile
    var shots = 0
        private set

    /** True while a filter or frame is put on a photo. The preview rests, so that it's done sooner. */
    @Volatile
    var editing = false
        private set

    /** True from the request until the camera has taken the picture. */
    @Volatile
    var holdStill = false
        private set

    /** MainActivity.onResume */
    fun attach(a: MainActivity) {
        activity = WeakReference(a)
        appContext = a.applicationContext
    }

    /** MainActivity.onPause */
    fun detach(a: MainActivity) {
        if (activity?.get() === a) activity = null
        pending?.let { finish(it, null, CaptureFailure(503, "Camera app left the foreground")) }
    }

    /** Called from a server thread. Blocks until the photo is saved. */
    fun capture(): SessionPhoto {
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
    }

    /**
     * Called from a server thread. Ends the session on the main thread, so no capture can slip
     * into a session that's ending.
     */
    fun endSession(): JSONObject {
        val future = CompletableFuture<JSONObject>()
        main.post {
            if (inFlight) {
                future.completeExceptionally(CaptureFailure(409, "A photo is being taken, try again"))
            } else {
                try {
                    future.complete(PhotoboothSession.end())
                } catch (e: Exception) {
                    Log.e(TAG, "Could not end the session", e)
                    future.completeExceptionally(e)
                }
            }
        }
        try {
            return future.get(END_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw CaptureFailure(504, "The phone is busy, try again")
        } catch (e: ExecutionException) {
            throw e.cause as? CaptureFailure ?: CaptureFailure(500, "Could not end the session")
        }
    }

    /** Triggers AF, then shoots when it reports back or after AF_TIMEOUT_MS. */
    private fun start(future: CompletableFuture<SessionPhoto>) {
        if (inFlight) {
            future.completeExceptionally(CaptureFailure(409, "Already taking a photo"))
            return
        }
        if (!PhotoboothSession.isActive()) {
            future.completeExceptionally(CaptureFailure(409, "This session has ended"))
            return
        }
        val a = try {
            checkReady()
        } catch (e: CaptureFailure) {
            future.completeExceptionally(e)
            return
        }
        inFlight = true
        holdStill = true
        pending = future

        // a point that doesn't depend on any view: the centre
        val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
        val action = FocusMeteringAction
            .Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(AF_AUTO_CANCEL_S, TimeUnit.SECONDS)
            .build()

        var proceeded = false
        val proceed = object : Runnable {
            override fun run() {
                if (proceeded) return
                proceeded = true
                main.removeCallbacks(this)
                shoot(future)
            }
        }
        main.postDelayed(proceed, AF_TIMEOUT_MS)
        try {
            // only a "done" signal: a failed or cancelled AF must not block the capture
            a.camConfig.camera!!.cameraControl.startFocusAndMetering(action)
                .addListener(proceed, ContextCompat.getMainExecutor(a))
        } catch (e: Exception) {
            Log.w(TAG, "Could not start focusing", e)
            proceed.run()
        }
    }

    private fun shoot(future: CompletableFuture<SessionPhoto>) {
        if (pending !== future) return // already failed: detach or timeout
        // the phone may have changed mode during AF
        val a = try {
            checkReady()
        } catch (e: CaptureFailure) {
            finish(future, null, e)
            return
        }
        val onShutter = {
            if (pending === future) {
                shots++
                holdStill = false
            }
        }
        val started = a.imageCapturer.takePicture(onShutter) { item, error -> finish(future, item, error) }
        if (!started) finish(future, null, CaptureFailure(409, "Phone is busy, try again"))
    }

    private fun checkReady(): MainActivity {
        val a = activity?.get()
        if (a == null || a.isFinishing || a.isDestroyed || !PhotoboothService.cameraInForeground) {
            throw CaptureFailure(503, "Open the Photobooth app on the phone")
        }
        if (a.javaClass != MainActivity::class.java) {
            throw CaptureFailure(409, "Capture only works in the main camera screen")
        }
        try {
            val problem = when {
                a.camConfig.currentMode != CameraMode.CAMERA ->
                    CaptureFailure(409, "Switch the phone to Camera mode")
                a.camConfig.camera == null || a.camConfig.imageCapture == null ->
                    CaptureFailure(503, "Camera is starting, try again")
                a.cdTimer.isRunning -> CaptureFailure(409, "The phone's self-timer is running")
                a.imageCapturer.isTakingPicture -> CaptureFailure(409, "Phone is busy, try again")
                a.videoCapturer.isRecording -> CaptureFailure(409, "Phone is recording a video")
                else -> null
            }
            if (problem != null) throw problem
        } catch (e: UninitializedPropertyAccessException) {
            throw CaptureFailure(503, "Camera is starting, try again")
        }
        return a
    }

    /** Ignores calls for a request that's already over, so late or duplicate callbacks are fine. */
    private fun finish(future: CompletableFuture<SessionPhoto>, item: CapturedItem?, error: Exception?) {
        if (pending !== future) return
        pending = null
        holdStill = false
        if (item == null) {
            inFlight = false
            future.completeExceptionally(
                error as? CaptureFailure ?: CaptureFailure(500, "Capture failed: ${error?.message}")
            )
            return
        }
        // The photo is saved, so from here it goes into the session whatever happens to the
        // activity. inFlight stays true, so the session can't end under it.
        val context = appContext!!
        val frame = PhotoboothSession.frameName()
        val filter = PhotoFilters.current.takeIf { it !== PhotoFilters.NONE }
        if (frame == null && filter == null) {
            addToSession(future, item, null, null)
            return
        }
        editing = true
        framer.execute {
            val framed = try {
                PhotoFrame.apply(context, item.uri, frame, filter, "PB_${item.dateString}.jpg")
            } catch (e: Throwable) { // out of memory too: an unedited photo beats a lost one
                Log.e(TAG, "Could not add the frame or filter", e)
                null
            } finally {
                editing = false
            }
            main.post { addToSession(future, item, frame, framed) }
        }
    }

    private fun addToSession(
        future: CompletableFuture<SessionPhoto>,
        item: CapturedItem,
        frame: String?,
        framed: Uri?,
    ) {
        inFlight = false
        try {
            val photo = PhotoboothSession.add(item, frame, framed)
            queueUpload(photo)
            future.complete(photo)
        } catch (e: Exception) {
            Log.e(TAG, "Could not add the photo to the session", e)
            future.completeExceptionally(
                CaptureFailure(500, "Saved, but couldn't add it to the session")
            )
        }
    }

    private fun queueUpload(photo: SessionPhoto) {
        try {
            UploadQueue.enqueueUpload(PhotoboothSession.currentId(), photo)
        } catch (e: Exception) {
            // the photo is saved and in the strip, so the capture still succeeded
            Log.e(TAG, "Could not queue the upload", e)
        }
    }
}
