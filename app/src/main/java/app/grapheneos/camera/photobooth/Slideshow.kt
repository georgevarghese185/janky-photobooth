package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.SharedPreferences

/**
 * The photos that play on the tablet's welcome screen while nobody uses it. Only from groups that
 * have finished, and never one the host has hidden.
 */
object Slideshow {
    private const val PREFS = "photobooth_settings"
    private const val KEY_ENABLED = "slideshow"
    private const val KEY_HIDDEN = "slideshowHidden"
    private const val MAX = 60

    private var prefs: SharedPreferences? = null
    private val hidden = mutableSetOf<String>()

    @Volatile
    var enabled = true
        private set

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        enabled = p.getBoolean(KEY_ENABLED, true)
        hidden += p.getStringSet(KEY_HIDDEN, null).orEmpty()
    }

    fun setEnabled(on: Boolean) {
        enabled = on
        prefs?.edit()?.putBoolean(KEY_ENABLED, on)?.apply()
    }

    @Synchronized
    fun setHidden(photoId: String, hide: Boolean) {
        if (hide) hidden += photoId else hidden -= photoId
        prefs?.edit()?.putStringSet(KEY_HIDDEN, hidden.toSet())?.apply()
    }

    @Synchronized
    fun isHidden(photoId: String) = photoId in hidden

    /** Newest first. */
    fun photos(): List<SessionPhoto> {
        if (!enabled) return emptyList()
        val current = PhotoboothSession.currentId()
        return SessionHistory.groups().filter { it.id != current }
            .flatMap { it.photos.asReversed() }.filterNot { isHidden(it.id) }.take(MAX)
    }
}
