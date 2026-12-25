package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.SharedPreferences

/**
 * The photos that play on the tablet's welcome screen while nobody uses it. Only from groups that
 * have finished. The host plays all of them, except those taken out, or only the ones put in.
 */
object Slideshow {
    private const val PREFS = "photobooth_settings"
    private const val KEY_ENABLED = "slideshow"
    private const val KEY_ONLY_CHOSEN = "slideshowOnlyChosen"
    private const val KEY_HIDDEN = "slideshowHidden"
    private const val KEY_CHOSEN = "slideshowChosen"
    private const val MAX = 80

    private var prefs: SharedPreferences? = null
    private val hidden = mutableSetOf<String>()
    private val chosen = mutableSetOf<String>()

    @Volatile
    var enabled = true
        private set

    @Volatile
    private var onlyChosen = false

    val mode get() = if (!enabled) "off" else if (onlyChosen) "picked" else "all"

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        enabled = p.getBoolean(KEY_ENABLED, true)
        onlyChosen = p.getBoolean(KEY_ONLY_CHOSEN, false)
        hidden += p.getStringSet(KEY_HIDDEN, null).orEmpty()
        chosen += p.getStringSet(KEY_CHOSEN, null).orEmpty()
    }

    /** "off", "all" or "picked". "on" goes back to whichever it was. */
    @Synchronized
    fun setMode(mode: String) {
        enabled = mode != "off"
        if (mode == "all") onlyChosen = false
        if (mode == "picked") onlyChosen = true
        prefs?.edit()?.putBoolean(KEY_ENABLED, enabled)?.putBoolean(KEY_ONLY_CHOSEN, onlyChosen)?.apply()
    }

    @Synchronized
    fun setShown(photoIds: List<String>, show: Boolean) {
        if (show) {
            hidden -= photoIds.toSet()
            chosen += photoIds
        } else {
            hidden += photoIds
            chosen -= photoIds.toSet()
        }
        prefs?.edit()?.putStringSet(KEY_HIDDEN, hidden.toSet())?.putStringSet(KEY_CHOSEN, chosen.toSet())?.apply()
    }

    @Synchronized
    fun includes(photoId: String) = if (onlyChosen) photoId in chosen else photoId !in hidden

    /** Newest first. */
    fun photos(): List<SessionPhoto> {
        if (!enabled) return emptyList()
        val current = PhotoboothSession.currentId()
        return SessionHistory.groups().filter { it.id != current }
            .flatMap { it.photos.asReversed() }.filter { includes(it.id) }.take(MAX)
    }
}
