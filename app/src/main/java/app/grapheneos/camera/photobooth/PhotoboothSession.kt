package app.grapheneos.camera.photobooth

import android.content.Context
import android.net.Uri
import android.os.SystemClock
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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** [uri] is what the tablet shows and Drive gets. [originalUri] is set if that's a framed copy. */
data class SessionPhoto(val id: String, val uri: Uri, val takenAt: Long, val originalUri: Uri? = null)

/**
 * The current photobooth session, persisted so it survives app restarts.
 * Called from the server's threads, the main thread and the upload worker.
 *
 * A session goes from [ACTIVE] to [ENDING] (uploading, then sharing) to [SHARED] (the tablet shows
 * the link), and then a new one starts.
 */
object PhotoboothSession {
    private const val TAG = "PhotoboothSession"
    private const val PATH = "photobooth/session.json"

    const val ACTIVE = "active"
    const val ENDING = "ending"
    const val SHARED = "shared"

    private const val STALL_MS = 60_000L
    private const val WATCH_EVERY_MS = 2_000L
    private const val NOTICE_MS = 8_000L
    private const val GIVE_UP_NOTICE = "We couldn't put your photos online just now. " +
        "They're safe on the booth and will upload later. Ask the host for the link."

    /** Photo ids are CapturedItem date strings. Validate before lookup. */
    val PHOTO_ID_REGEX = Regex("[0-9_]{1,40}")

    private var appContext: Context? = null
    private var id = ""
    private var startedAt = 0L
    private val photos = mutableListOf<SessionPhoto>() // oldest first
    private var state = ACTIVE
    private var shareUrl: String? = null
    private var pickup: Pickup? = null
    private var frame: String? = null // pinned by the first photo; see frameName()

    // in memory only; times are elapsedRealtime
    private var notice: String? = null
    private var noticeAt = 0L
    private var lastMark = -1L // the upload queue's progress, as last seen
    private var lastProgressAt = 0L
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private var watch: ScheduledFuture<*>? = null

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

    /**
     * The frame for the next photo, or null. A session keeps the one its first photo was taken
     * with, so a new upload applies from the next session.
     */
    @Synchronized
    fun frameName(): String? = if (photos.isEmpty()) PhotoFrame.current(appContext!!) else frame

    /** [framed] is the framed copy of the item, made with [frameUsed]. */
    @Synchronized
    fun add(item: CapturedItem, frameUsed: String?, framed: Uri?): SessionPhoto {
        if (photos.isEmpty()) frame = frameUsed
        val now = System.currentTimeMillis()
        val photo = if (framed == null) {
            SessionPhoto(item.dateString, item.uri, now)
        } else {
            SessionPhoto(item.dateString, framed, now, item.uri)
        }
        photos.add(photo)
        changed()
        return photo
    }

    @Synchronized
    fun currentId(): String = id

    /** The current session's photos for the host's gallery, or null if there are none yet. */
    @Synchronized
    fun group(): PhotoGroup? = if (photos.isEmpty()) null else PhotoGroup(id, startedAt, photos.toList())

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
    fun isActive(): Boolean = state == ACTIVE

    @Synchronized
    fun state(): String = state

    /** Null unless the current session is shared. */
    @Synchronized
    fun shareUrl(requestedId: String?): String? = shareUrl.takeIf {
        state == SHARED && (requestedId == null || requestedId == id)
    }

    /**
     * Ends the session and queues sharing its folder. If Drive isn't connected, a new session
     * starts at once, and the folder gets shared once Drive is back.
     */
    fun end(): JSONObject {
        val connected = Drive.isConnected() // before taking the session lock
        synchronized(this) {
            if (state != ACTIVE) return toJson()
            if (photos.isEmpty()) {
                newSession()
                changed()
                return toJson()
            }
            pickup = PickupSettings.read(appContext!!).freeze(photos.map { it.id })
            // Persist the selection and mode before the queue can publish or the next group starts.
            state = ENDING
            changed()
            val ready = UploadQueue.enqueueShare(id, pickup)
            when {
                ready != null -> shareReady(id, ready)
                connected -> startWatch()
                else -> giveUp("Drive not connected")
            }
        }
        return toJson()
    }

    /** Leaves the QR screen. */
    @Synchronized
    fun next(): JSONObject {
        if (state == SHARED) {
            newSession()
            changed()
        }
        return toJson()
    }

    /**
     * Stops waiting for a session that's ending. Its uploads and its share stay queued, so the
     * folder still gets shared.
     */
    @Synchronized
    fun leave(): JSONObject {
        if (state == ENDING) {
            stopWatch()
            newSession()
            changed()
        }
        return toJson()
    }

    @Synchronized
    fun shareReady(sessionId: String, url: String) {
        if (sessionId != id || state != ENDING) return // a session that was given up on
        state = SHARED
        shareUrl = url
        stopWatch()
        changed()
    }

    @Synchronized
    fun shareFailed(sessionId: String, message: String) {
        if (sessionId == id && state == ENDING) giveUp("Sharing failed: $message")
    }

    /** Picks up a session that was ending when the app stopped. Needs the upload queue. */
    @Synchronized
    fun resume() {
        if (state != ENDING) return
        val ready = UploadQueue.enqueueShare(id, pickup)
        if (ready == null) startWatch() else shareReady(id, ready)
    }

    /** For the tablet, so no URIs. */
    @Synchronized
    fun toJson(): JSONObject {
        val o = json(withUri = false).put("revision", revision).put("state", state)
        if (state != ACTIVE) {
            val share = UploadQueue.sessionProgress(id) // the lock order allows this
            share.put("mode", if (pickup == null) "drive" else "pickup")
            share.putOpt("expiresAt", pickup?.expiresAt?.toString())
            if (state == SHARED) share.put("url", shareUrl)
            o.put("share", share)
        }
        val age = SystemClock.elapsedRealtime() - noticeAt
        if (notice != null && age < NOTICE_MS) {
            o.put("notice", JSONObject().put("text", notice).put("remainingMs", NOTICE_MS - age))
        }
        return o
    }

    // ---- giving up on a session that's ending ----

    /** Starts a new session and tells the guests why. Lock held. */
    private fun giveUp(reason: String) {
        Log.w(TAG, "Giving up on sharing session $id: $reason")
        notice = if (pickup != null) {
            "Your photo link isn’t ready. Ask the host for your photos."
        } else GIVE_UP_NOTICE
        noticeAt = SystemClock.elapsedRealtime()
        stopWatch()
        newSession()
        changed()
    }

    private fun startWatch() {
        stopWatch()
        lastMark = -1 // so the first check counts as progress
        lastProgressAt = SystemClock.elapsedRealtime()
        watch = watchdog.scheduleWithFixedDelay(
            ::checkEnding, WATCH_EVERY_MS, WATCH_EVERY_MS, TimeUnit.MILLISECONDS
        )
    }

    private fun stopWatch() {
        watch?.cancel(false)
        watch = null
    }

    private fun checkEnding() {
        try {
            val mark = UploadQueue.progressMark() // ask the queue before taking the session lock
            val working = UploadQueue.isWorkingOnFirstTry()
            synchronized(this) {
                if (state != ENDING) return
                val now = SystemClock.elapsedRealtime()
                if (mark != lastMark || working) {
                    lastMark = mark
                    lastProgressAt = now
                } else if (now - lastProgressAt >= STALL_MS) {
                    giveUp("No upload progress for ${STALL_MS / 1000} s")
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Watchdog failed", t) // an exception would cancel the schedule
        }
    }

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
                o.putOpt("originalUri", p.originalUri?.toString())
            } else {
                o.put("upload", UploadQueue.photoStatus(p.id))
            }
            array.put(o)
        }
        val o = JSONObject().put("id", id).put("startedAt", startedAt).put("photos", array)
        if (withUri) {
            o.put("state", state).putOpt("shareUrl", shareUrl).putOpt("frame", frame)
                .putOpt("pickup", pickup?.json())
        }
        return o
    }

    private fun changed() {
        revision++
        save()
    }

    private fun newSession() {
        group()?.let(SessionHistory::add)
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
        PhotoFilters.current = PhotoFilters.NONE // the next group starts plain
        frame = null
        state = ACTIVE
        shareUrl = null
        pickup = null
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
            SessionPhoto(
                o.getString("id"), Uri.parse(o.getString("uri")), o.getLong("takenAt"),
                o.optString("originalUri").ifEmpty { null }?.let(Uri::parse),
            )
        }
        id = saved.getString("id")
        startedAt = saved.getLong("startedAt")
        photos.clear()
        photos.addAll(loaded)
        frame = saved.optString("frame").ifEmpty { null }
        pickup = if (saved.has("pickup")) Pickup.read(saved.getJSONObject("pickup")) else null
        shareUrl = saved.optString("shareUrl").ifEmpty { null }
        state = when (saved.optString("state")) {
            ENDING -> ENDING
            SHARED -> if (shareUrl != null) SHARED else ENDING
            else -> ACTIVE
        }
    }
}
