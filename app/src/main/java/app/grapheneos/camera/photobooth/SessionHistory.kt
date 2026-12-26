package app.grapheneos.camera.photobooth

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** The photos of one group of guests. */
class PhotoGroup(val id: String, val startedAt: Long, val photos: List<SessionPhoto>)

/**
 * Remembers which photos past sessions took, for the host's gallery. Only references: the photos
 * themselves stay where the camera saved them, and one deleted there just goes missing here.
 */
object SessionHistory {
    private const val TAG = "SessionHistory"
    private const val PATH = "photobooth/history.json"

    private var file: AtomicFile? = null
    private val past = mutableListOf<PhotoGroup>() // oldest first

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val f = AtomicFile(File(context.applicationContext.filesDir, PATH))
        file = f
        if (!f.baseFile.exists()) return
        try {
            val saved = JSONArray(String(f.readFully()))
            for (i in 0 until saved.length()) past.add(read(saved.getJSONObject(i)))
        } catch (e: Exception) {
            Log.w(TAG, "No usable history", e)
        }
    }

    @Synchronized
    fun add(group: PhotoGroup) {
        if (group.photos.isEmpty() || past.any { it.id == group.id }) return
        past.add(group)
        save()
    }

    /** Newest first, starting with the session that's on now. */
    fun groups(): List<PhotoGroup> {
        val now = PhotoboothSession.group() // before taking this lock: a session ends the other way round
        return synchronized(this) { listOfNotNull(now) + past.asReversed().filter { it.id != now?.id } }
    }

    fun find(photoId: String): SessionPhoto? = groups().firstNotNullOfOrNull { g -> g.photos.find { it.id == photoId } }

    private fun read(o: JSONObject): PhotoGroup {
        val photos = o.getJSONArray("photos")
        return PhotoGroup(o.getString("id"), o.getLong("startedAt"), List(photos.length()) {
            val p = photos.getJSONObject(it)
            SessionPhoto(p.getString("id"), Uri.parse(p.getString("uri")), p.getLong("takenAt"))
        })
    }

    private fun save() {
        val f = file ?: return
        val all = JSONArray()
        for (g in past) {
            val photos = JSONArray()
            for (p in g.photos) {
                photos.put(JSONObject().put("id", p.id).put("uri", p.uri.toString()).put("takenAt", p.takenAt))
            }
            all.put(JSONObject().put("id", g.id).put("startedAt", g.startedAt).put("photos", photos))
        }
        var out: FileOutputStream? = null
        try {
            f.baseFile.parentFile?.mkdirs()
            out = f.startWrite()
            out.write(all.toString().toByteArray())
            f.finishWrite(out)
        } catch (e: Exception) { // the booth goes on without it
            if (out != null) f.failWrite(out)
            Log.e(TAG, "Could not save the history", e)
        }
    }
}
