package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.SharedPreferences

/**
 * The admin's switches for flipping the live preview, so guests see themselves as in a mirror. The
 * photo frame can stay unflipped, so that a logo on it reads correctly. Saved photos never flip.
 */
object PreviewMirror {
    private const val PREFS = "photobooth_settings"
    private const val KEY = "mirrorPreview"
    private const val FRAME_KEY = "readableFrame"
    private var prefs: SharedPreferences? = null

    @Volatile
    var enabled = true
        private set

    /** Whether the frame stays the right way round while the picture is mirrored. */
    @Volatile
    var frameReadable = true
        private set

    val frameMirrored get() = enabled && !frameReadable

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        enabled = prefs!!.getBoolean(KEY, true)
        frameReadable = prefs!!.getBoolean(FRAME_KEY, true)
    }

    fun set(on: Boolean) {
        enabled = on
        prefs?.edit()?.putBoolean(KEY, on)?.apply()
    }

    fun setFrameReadable(on: Boolean) {
        frameReadable = on
        prefs?.edit()?.putBoolean(FRAME_KEY, on)?.apply()
    }
}
