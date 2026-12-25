package app.grapheneos.camera.photobooth

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.random.Random

/**
 * Uploads, deletes and folder shares on Drive: one persisted, strictly ordered queue with one worker.
 * Retryable errors retry forever; permanent ones mark the op failed and the worker moves on.
 *
 * Lock order is PhotoboothSession, then this queue: never call into the session while holding
 * [lock]. No network calls while holding it either.
 */
object UploadQueue {
    private const val TAG = "UploadQueue"
    private const val PATH = "photobooth/queue.json"

    private const val UPLOAD = "upload"
    private const val DELETE = "delete"
    private const val SHARE = "share"

    private const val PENDING = "pending"
    private const val UPLOADING = "uploading"
    private const val FAILED = "failed"
    private const val DONE = "done"

    private const val BACKOFF_MIN_MS = 5_000L
    private const val BACKOFF_MAX_MS = 60_000L
    private const val NOT_CONNECTED_WAIT_MS = 30_000L
    // a folder that can't be shared (e.g. forbidden by the account) must not block the queue
    private const val SHARE_MAX_ATTEMPTS = 5

    private class Op(
        val seq: Long,
        val type: String,
        val sessionId: String,
        val photoId: String, // empty for shares
        val uri: String?, // uploads only
        var state: String = PENDING,
        var attempts: Int = 0, // failed tries so far
        var started: Boolean = false, // a create may have reached Google: check for it first
        var lastError: String? = null,
        var refusals: Int = 0, // failed tries where Google was reached
        val pickup: Pickup? = null, // null on legacy Drive shares
        var listId: String? = null,
    ) {
        var nextAttemptAt = 0L // elapsedRealtime, in memory only
    }

    private class SessionDrive(
        var folderId: String? = null,
        val files: MutableMap<String, String> = mutableMapOf(), // photo id to Drive file id
        var shareUrl: String? = null,
        var expiresAt: Instant? = null,
        var sharedCount: Int = 0,
    )

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // guarded by lock
    private var appContext: Context? = null
    private var nextSeq = 1L
    private val ops = mutableListOf<Op>() // oldest first
    private val sessions = mutableMapOf<String, SessionDrive>()
    private var status = "idle"
    private var lastError: String? = null
    private var settled = 0L // ops that left the queue or failed

    fun init(context: Context) {
        lock.withLock {
            if (appContext != null) return
            appContext = context.applicationContext
            try {
                load()
            } catch (e: FileNotFoundException) {
                // nothing queued yet
            } catch (e: Exception) {
                Log.w(TAG, "No usable saved queue, starting an empty one", e)
                nextSeq = 1
                ops.clear()
                sessions.clear()
            }
        }
        thread(name = TAG, isDaemon = true) { runWorker() }
    }

    fun enqueueUpload(sessionId: String, photo: SessionPhoto) {
        lock.withLock {
            ops.add(Op(nextSeq++, UPLOAD, sessionId, photo.id, photo.uri.toString()))
            save()
        }
        wake()
    }

    fun enqueueDelete(sessionId: String, photoId: String) {
        lock.withLock {
            val upload = ops.find { it.type == UPLOAD && it.photoId == photoId }
            val onDrive = if (upload != null) {
                // an upload in flight stays, and the delete runs behind it
                if (upload.state != UPLOADING) ops.remove(upload)
                upload.state == UPLOADING || upload.started
            } else {
                sessions[sessionId]?.files?.containsKey(photoId) ?: true // can't tell
            }
            if (onDrive && ops.none { it.type == DELETE && it.photoId == photoId }) {
                ops.add(Op(nextSeq++, DELETE, sessionId, photoId, null))
            }
            save()
        }
        wake()
    }

    /** Called with the session lock. An already committed result wins after a process restart. */
    internal fun enqueueShare(sessionId: String, pickup: Pickup?): String? = lock.withLock {
        val url = sessions[sessionId]?.shareUrl
        if (url != null) return url
        if (ops.none { it.type == SHARE && it.sessionId == sessionId }) {
            ops.add(Op(nextSeq++, SHARE, sessionId, "", null, pickup = pickup))
            save()
        }
        wake()
        null
    }

    /** Admin recovery for guests who left the booth while the network was down. */
    fun recentPickups(): JSONArray = lock.withLock {
        val now = Instant.now()
        val entries = JSONArray()
        for ((id, session) in sessions.entries.toList().asReversed()) {
            val expiry = session.expiresAt ?: continue
            if (session.shareUrl == null || !expiry.isAfter(now)) continue
            entries.put(JSONObject().put("session", id).put("count", session.sharedCount)
                .put("url", session.shareUrl).put("expiresAt", expiry.toString()))
        }
        entries
    }

    /** A finished session's guest link and when it expires, if it still works. */
    fun guestLink(sessionId: String): Pair<String, String?>? = lock.withLock {
        val session = sessions[sessionId] ?: return null
        val url = session.shareUrl ?: return null
        val expiry = session.expiresAt
        if (expiry != null && !expiry.isAfter(Instant.now())) null else url to expiry?.toString()
    }

    /** The host's "Try again": everything that was given up on gets a fresh start, in its old order. */
    fun retryAll() {
        lock.withLock {
            for (op in ops) if (op.state == FAILED) {
                op.state = PENDING
                op.attempts = 0
                op.refusals = 0
                op.nextAttemptAt = 0
            }
            save()
        }
        wake()
        PhotoboothSession.uploadStatusChanged()
    }

    /** Retries the head op now, e.g. after Drive connects. */
    fun wake() {
        lock.withLock {
            head()?.nextAttemptAt = 0
            changed.signalAll()
        }
    }

    fun photoStatus(photoId: String): String = lock.withLock {
        ops.find { it.type == UPLOAD && it.photoId == photoId }?.state
            ?: if (sessions.values.any { photoId in it.files }) DONE else PENDING
    }

    fun statusJson(): JSONObject = lock.withLock {
        JSONObject()
            .put("state", status)
            .put("pending", ops.count { it.state != FAILED })
            .put("failed", ops.count { it.state == FAILED })
            .put("lastError", lastError ?: JSONObject.NULL)
    }

    /** A session's uploads and deletes that are still to run, and those that failed. */
    fun sessionProgress(sessionId: String): JSONObject = lock.withLock {
        val own = ops.filter { it.sessionId == sessionId && it.type != SHARE }
        val failed = own.count { it.state == FAILED }
        JSONObject().put("left", own.size - failed).put("failed", failed)
    }

    /** Changes whenever an op is finished with, successfully or not. */
    fun progressMark(): Long = lock.withLock { settled }

    /** Whether an op is on its first try. A retry in flight doesn't show that anything works. */
    fun isWorkingOnFirstTry(): Boolean = lock.withLock {
        status == "working" && head()?.attempts == 0
    }

    // ---- worker ----

    private fun runWorker() {
        while (true) {
            var op: Op? = null
            try {
                op = takeNext()
                PhotoboothSession.uploadStatusChanged() // outside the queue lock
                process(op)
            } catch (t: Throwable) {
                Log.e(TAG, "Unexpected error", t) // the thread must not die
                op?.let { retry(it, t.message ?: "Unexpected error") }
            }
        }
    }

    private fun head() = ops.firstOrNull { it.state != FAILED }

    /** Blocks until the head op is due, marks it started, and returns it. */
    private fun takeNext(): Op = lock.withLock {
        var next: Op? = null
        while (next == null) {
            val head = head()
            if (head == null) {
                status = "idle"
                changed.await()
                continue
            }
            val delay = head.nextAttemptAt - SystemClock.elapsedRealtime()
            // Drive never calls into the queue while holding its own lock, so asking is safe
            if (!Drive.isConnected()) {
                status = "waiting_for_drive"
                changed.await(NOT_CONNECTED_WAIT_MS, TimeUnit.MILLISECONDS) // or until wake()
            } else if (delay > 0) {
                status = "retrying"
                changed.await(delay, TimeUnit.MILLISECONDS)
            } else {
                if (head.type == UPLOAD) head.state = UPLOADING
                status = "working"
                save()
                next = head
            }
        }
        next
    }

    private fun process(op: Op) {
        try {
            when (op.type) {
                UPLOAD -> upload(op)
                DELETE -> delete(op)
                SHARE -> share(op)
            }
        } catch (e: FileNotFoundException) {
            photoGone(op)
        } catch (e: DriveException) {
            handle(op, e)
        }
    }

    private fun upload(op: Op) {
        val folderId = lock.withLock { sessions[op.sessionId]?.folderId }
            ?: sessionFolder(op.sessionId)
        var fileId = if (op.started) Drive.findPhoto(op.photoId) else null
        if (fileId == null) {
            lock.withLock {
                op.started = true
                save()
            }
            val photo = SessionPhoto(op.photoId, Uri.parse(op.uri), 0)
            fileId = Drive.uploadPhoto(appContext!!, folderId, op.sessionId, photo)
        }
        val uploaded: String = fileId
        finish(op) { it.files[op.photoId] = uploaded }
    }

    /** Finds or creates the session's folder, and remembers it. */
    private fun sessionFolder(sessionId: String): String {
        val root = Drive.rootFolderId()
        val id = Drive.findSessionFolder(root, sessionId)
            ?: Drive.createSessionFolder(root, sessionId)
        lock.withLock {
            sessions.getOrPut(sessionId) { SessionDrive() }.folderId = id
            save()
        }
        return id
    }

    private fun delete(op: Op) {
        val fileId = lock.withLock { sessions[op.sessionId]?.files?.get(op.photoId) }
            ?: Drive.findPhoto(op.photoId)
        if (fileId != null) Drive.deleteFile(fileId)
        finish(op) { it.files.remove(op.photoId) }
    }

    private fun share(op: Op) {
        val pickup = op.pickup
        val url: String
        var count = 0
        if (pickup == null) {
            val folderId = lock.withLock { sessions[op.sessionId]?.folderId }
                ?: sessionFolder(op.sessionId)
            url = Drive.shareFolder(folderId)
        } else {
            val (folderId, files) = lock.withLock {
                val session = sessions[op.sessionId]
                val folder = session?.folderId ?: throw DriveException("No uploaded photos", 400)
                folder to session.files.toMap()
            }
            val manifest = pickup.manifest(files)
            val listId = op.listId ?: Drive.newPickupId()
            lock.withLock {
                op.listId = listId
                // Do not create anything remotely unless retries can use this same ID and key.
                if (!save()) throw DriveException("Could not save pickup for retry", 503)
            }
            Drive.writePickup(folderId, listId, manifest)
            count = manifest.getJSONArray("files").length()
            url = pickup.url(listId)
        }
        finish(op) {
            it.shareUrl = url
            it.expiresAt = pickup?.expiresAt
            it.sharedCount = count
        }
        PhotoboothSession.shareReady(op.sessionId, url) // outside the queue lock
    }

    /** Removes a completed op and records its result. */
    private fun finish(op: Op, record: (SessionDrive) -> Unit) {
        val current = PhotoboothSession.currentId() // before taking the queue lock
        lock.withLock {
            record(sessions.getOrPut(op.sessionId) { SessionDrive() })
            ops.remove(op)
            settled++
            lastError = null
            prune(op.sessionId, current)
            save()
        }
        PhotoboothSession.uploadStatusChanged()
    }

    /** Forgets a past session's file ids once it's done. The folder id stays. */
    private fun prune(sessionId: String, current: String) {
        if (sessionId != current && ops.none { it.sessionId == sessionId }) {
            sessions[sessionId]?.files?.clear()
        }
    }

    private fun photoGone(op: Op) {
        val deleteQueued = lock.withLock {
            val queued = ops.any { it.type == DELETE && it.photoId == op.photoId }
            if (queued) {
                ops.remove(op)
                settled++
                save()
            }
            queued
        }
        if (deleteQueued) {
            PhotoboothSession.uploadStatusChanged()
        } else {
            fail(op, "Photo no longer on the phone")
        }
    }

    private fun handle(op: Op, e: DriveException) {
        val message = e.message ?: "Google Drive error"
        Log.w(TAG, "${describe(op)} failed (${e.code}): $message")
        when {
            e.code == 0 && !Drive.isConnected() -> {
                // not an attempt: the worker waits for Drive
                lock.withLock {
                    op.state = PENDING
                    lastError = message
                    save()
                }
                PhotoboothSession.uploadStatusChanged()
            }
            e.code == 404 -> {
                if (message == Drive.SESSION_FOLDER_MISSING) {
                    lock.withLock { sessions[op.sessionId]?.folderId = null }
                }
                retry(op, message)
            }
            e.code == 0 || e.code == 403 || e.code == 408 || e.code == 429 || e.code >= 500 ->
                retry(op, message)
            else -> fail(op, message)
        }
    }

    private fun describe(op: Op) = "${op.type} of ${op.photoId.ifEmpty { op.sessionId }}"

    private fun retry(op: Op, message: String) {
        // being offline never counts against a share: it has to happen once the network is back
        val refused = message != Drive.UNREACHABLE
        if (op.type == SHARE && refused && op.refusals + 1 >= SHARE_MAX_ATTEMPTS) {
            fail(op, message)
            return
        }
        lock.withLock {
            op.attempts++
            if (refused) op.refusals++
            op.state = PENDING
            op.lastError = message
            lastError = message
            op.nextAttemptAt = SystemClock.elapsedRealtime() + backoff(op.attempts)
            status = "retrying"
            save()
        }
        PhotoboothSession.uploadStatusChanged()
    }

    private fun fail(op: Op, message: String) {
        Log.w(TAG, "Giving up on ${describe(op)}: $message")
        lock.withLock {
            op.state = FAILED
            op.lastError = message
            lastError = message
            settled++
            save()
        }
        PhotoboothSession.uploadStatusChanged()
        if (op.type == SHARE) PhotoboothSession.shareFailed(op.sessionId, message)
    }

    private fun backoff(attempts: Int): Long {
        // the shift is capped so it can't overflow
        val base = minOf(BACKOFF_MIN_MS shl (attempts - 1).coerceIn(0, 10), BACKOFF_MAX_MS)
        return (base * Random.nextDouble(0.8, 1.2)).toLong()
    }

    // ---- persistence, with the lock held ----

    private fun file() = AtomicFile(File(appContext!!.filesDir, PATH))

    private fun save(): Boolean {
        val file = file()
        var out: FileOutputStream? = null
        try {
            file.baseFile.parentFile?.mkdirs()
            out = file.startWrite()
            out.write(json().toString().toByteArray())
            file.finishWrite(out)
            return true
        } catch (e: Exception) {
            // don't crash the app over persistence
            if (out != null) file.failWrite(out)
            Log.e(TAG, "Could not save the queue", e)
            return false
        }
    }

    private fun json(): JSONObject {
        val opArray = JSONArray()
        for (op in ops) {
            opArray.put(
                JSONObject()
                    .put("seq", op.seq)
                    .put("type", op.type)
                    .put("sessionId", op.sessionId)
                    .put("photoId", op.photoId)
                    .putOpt("uri", op.uri)
                    .put("state", op.state)
                    .put("attempts", op.attempts)
                    .put("refusals", op.refusals)
                    .put("started", op.started)
                    .putOpt("lastError", op.lastError)
                    .putOpt("pickup", op.pickup?.json())
                    .putOpt("listId", op.listId)
            )
        }
        val sessionObject = JSONObject()
        for ((id, session) in sessions) {
            val files = JSONObject()
            for ((photoId, fileId) in session.files) files.put(photoId, fileId)
            sessionObject.put(
                id,
                JSONObject()
                    .putOpt("folderId", session.folderId)
                    .putOpt("shareUrl", session.shareUrl)
                    .putOpt("expiresAt", session.expiresAt?.toString())
                    .put("sharedCount", session.sharedCount)
                    .put("files", files)
            )
        }
        return JSONObject().put("nextSeq", nextSeq).put("ops", opArray).put("sessions", sessionObject)
    }

    private fun load() {
        val saved = JSONObject(String(file().readFully()))
        nextSeq = saved.getLong("nextSeq")
        val opArray = saved.getJSONArray("ops")
        for (i in 0 until opArray.length()) {
            val o = opArray.getJSONObject(i)
            val op = Op(
                seq = o.getLong("seq"),
                type = o.getString("type"),
                sessionId = o.getString("sessionId"),
                photoId = o.getString("photoId"),
                uri = o.optString("uri").ifEmpty { null },
                state = o.getString("state"),
                attempts = o.getInt("attempts"),
                started = o.getBoolean("started"),
                lastError = o.optString("lastError").ifEmpty { null },
                refusals = o.optInt("refusals"),
                pickup = if (o.has("pickup")) Pickup.read(o.getJSONObject("pickup")) else null,
                listId = o.optString("listId").ifEmpty { null },
            )
            // the app stopped mid-upload
            if (op.state == UPLOADING) {
                op.state = PENDING
                op.started = true
            }
            ops.add(op)
        }
        val sessionObject = saved.getJSONObject("sessions")
        for (id in sessionObject.keys()) {
            val o = sessionObject.getJSONObject(id)
            val session = SessionDrive(
                folderId = o.optString("folderId").ifEmpty { null },
                shareUrl = o.optString("shareUrl").ifEmpty { null },
                expiresAt = o.optString("expiresAt").takeIf { it.isNotEmpty() }?.let(Instant::parse),
                sharedCount = o.optInt("sharedCount"),
            )
            val files = o.getJSONObject("files")
            for (photoId in files.keys()) session.files[photoId] = files.getString(photoId)
            sessions[id] = session
        }
    }
}
