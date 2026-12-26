package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.SharedPreferences

/** The welcome message on the tablet. The host can change it any time. */
object Headline {
    private const val PREFS = "photobooth_settings"
    private const val KEY = "headline"
    private const val DEFAULT = "Ready to make memories?"
    private const val MAX = 60

    private var prefs: SharedPreferences? = null

    @Volatile
    var text = DEFAULT
        private set

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        text = p.getString(KEY, null) ?: DEFAULT
    }

    /** Blank brings the default back. */
    fun set(value: String) {
        val clean = value.replace(Regex("\\s+"), " ").trim().take(MAX)
        text = clean.ifEmpty { DEFAULT }
        prefs?.edit()?.putString(KEY, clean.ifEmpty { null })?.apply()
    }
}
