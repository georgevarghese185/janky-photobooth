package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.SharedPreferences

/** Whether the tablet app should pin itself. Kept here so the host can switch it from any device. */
object Kiosk {
    private const val PREFS = "photobooth_settings"
    private const val KEY = "kiosk"
    private var prefs: SharedPreferences? = null

    @Volatile
    var on = false
        private set

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        on = prefs!!.getBoolean(KEY, false)
    }

    fun set(value: Boolean) {
        on = value
        prefs?.edit()?.putBoolean(KEY, value)?.apply()
    }
}
