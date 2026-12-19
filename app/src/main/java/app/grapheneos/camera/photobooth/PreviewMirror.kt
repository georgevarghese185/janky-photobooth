package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.SharedPreferences

/** The admin's switch for flipping the live preview, so guests see themselves as in a mirror. */
object PreviewMirror {
    private const val PREFS = "photobooth_settings"
    private const val KEY = "mirrorPreview"
    private var prefs: SharedPreferences? = null

    @Volatile
    var enabled = true
        private set

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        enabled = prefs!!.getBoolean(KEY, true)
    }

    fun set(on: Boolean) {
        enabled = on
        prefs?.edit()?.putBoolean(KEY, on)?.apply()
    }
}
