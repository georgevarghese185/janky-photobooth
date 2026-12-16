package app.grapheneos.camera.photobooth

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import app.grapheneos.camera.CapturedItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SessionPhoto(val id: String, val uri: Uri, val takenAt: Long)

/**
 * The current photobooth session, persisted so it survives app restarts.
 * Called from the server's threads and the main thread.
 */
object PhotoboothSession {
    private const val TAG = "PhotoboothSession"
    private const val PATH = "photobooth/session.json"

    /** Photo ids are CapturedItem date strings. Validate before lookup. */
    val PHOTO_ID_REGEX = Regex("[0-9_]{1,40}")

    private var appContext: Context? = null
    private var id = ""
    private var startedAt = 0L
    private val photos = mutableListOf<SessionPhoto>() // oldest first

    /**
     * Bumped on every change. In memory only; starts at the current time so a page never mistakes
     * a restarted app's revision for the old one.
     */
    @Volatile
    var revision = System.currentTimeMillis()
        private set

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        try {
            load()
        } catch (e: Exception) {
            Log.w(TAG, "No usable saved session, starting a new one", e)
            newSession()
            save()
        }
    }

    @Synchronized
    fun add(item: CapturedItem): SessionPhoto {
        val photo = SessionPhoto(item.dateString, item.uri, System.currentTimeMillis())
        photos.add(photo)
        changed()
        return photo
    }

    @Synchronized
    fun currentId(): String = id

    /** Makes the tablet reload. Upload states aren't stored here, so nothing to save. */
    @Synchronized
    fun uploadStatusChanged() {
        revision++
    }

    @Synchronized
    fun find(photoId: String): SessionPhoto? = photos.find { it.id == photoId }

    /** Removes the entry only, not the file. */
    @Synchronized
    fun remove(photoId: String): Boolean {
        val removed = photos.removeAll { it.id == photoId }
        if (removed) changed()
        return removed
    }

    @Synchronized
    fun end(): JSONObject {
        newSession()
        changed()
        return toJson()
    }

    /** For the tablet, so no URIs. */
    @Synchronized
    fun toJson(): JSONObject = json(withUri = false).put("revision", revision)

    @Synchronized
    fun summaryJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("revision", revision)
        .put("photoCount", photos.size)

    private fun json(withUri: Boolean): JSONObject {
        val array = JSONArray()
        for (p in photos) {
            val o = JSONObject().put("id", p.id).put("takenAt", p.takenAt)
            if (withUri) {
                o.put("uri", p.uri.toString())
            } else {
                o.put("upload", UploadQueue.photoStatus(p.id))
            }
            array.put(o)
        }
        return JSONObject().put("id", id).put("startedAt", startedAt).put("photos", array)
    }

    private fun changed() {
        revision++
        save()
    }

    private fun newSession() {
        val previous = id
        startedAt = System.currentTimeMillis()
        val base = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(startedAt))
        // two sessions can end within the same second
        id = base
        if (previous == base || previous.startsWith("$base-")) {
            val n = previous.removePrefix(base).removePrefix("-").toIntOrNull() ?: 1
            id = "$base-${n + 1}"
        }
        photos.clear()
    }

    private fun file() = AtomicFile(File(appContext!!.filesDir, PATH))

    private fun save() {
        val file = file()
        var out: FileOutputStream? = null
        try {
            file.baseFile.parentFile?.mkdirs()
            out = file.startWrite()
            out.write(json(withUri = true).toString().toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            // don't crash the app over persistence
            if (out != null) file.failWrite(out)
            Log.e(TAG, "Could not save the session", e)
        }
    }

    private fun load() {
        val saved = JSONObject(String(file().readFully()))
        val array = saved.getJSONArray("photos")
        val loaded = (0 until array.length()).map {
            val o = array.getJSONObject(it)
            SessionPhoto(o.getString("id"), Uri.parse(o.getString("uri")), o.getLong("takenAt"))
        }
        id = saved.getString("id")
        startedAt = saved.getLong("startedAt")
        photos.clear()
        photos.addAll(loaded)
    }
}
