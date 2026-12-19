package app.grapheneos.camera.photobooth

import android.os.SystemClock

/**
 * The optional second screen (`/view`). It's there as long as it keeps polling, so a dead battery
 * or lost Wi-Fi drops it too. Also holds the controller's countdown for it to show.
 */
object Viewfinder {
    private const val TIMEOUT_MS = 5_000L
    private const val GALLERY_TIMEOUT_MS = 6_000L

    @Volatile
    private var seenAtMs = 0L

    @Volatile
    private var countdownEndsAtMs = 0L

    @Volatile
    private var galleryId: String? = null

    @Volatile
    private var galleryAtMs = 0L

    /** The photo the controller has open in its gallery, for the second screen to show. */
    fun gallery(): String? =
        galleryId?.takeIf { SystemClock.elapsedRealtime() - galleryAtMs < GALLERY_TIMEOUT_MS }

    /** The controller repeats this while its gallery is open, so a closed tab doesn't leave a photo up. */
    fun showGallery(id: String?) {
        galleryId = id
        galleryAtMs = SystemClock.elapsedRealtime()
    }

    val present: Boolean
        get() = seenAtMs != 0L && SystemClock.elapsedRealtime() - seenAtMs < TIMEOUT_MS

    fun seen() {
        seenAtMs = SystemClock.elapsedRealtime()
    }

    /** The page was closed, so don't wait for the timeout. */
    fun gone() {
        seenAtMs = 0L
    }

    fun startCountdown(seconds: Int) {
        countdownEndsAtMs = SystemClock.elapsedRealtime() + seconds * 1000L
    }

    fun cancelCountdown() {
        countdownEndsAtMs = 0L
    }

    /** Null when no countdown is running. */
    fun countdownMs(): Long? =
        (countdownEndsAtMs - SystemClock.elapsedRealtime()).takeIf { it > 0 }
}
