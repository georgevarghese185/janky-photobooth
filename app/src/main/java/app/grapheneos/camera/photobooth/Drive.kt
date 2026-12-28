package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.webkit.MimeTypeMap
import app.grapheneos.camera.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** The message is shown on the admin page. [code] is the HTTP status, 0 if there was none. */
class DriveException(message: String, val code: Int = 0) : Exception(message)

/**
 * The connection to Google Drive: the OAuth device code flow, the tokens and the root folder.
 * Methods that talk to Google block, so keep them off the main thread.
 */
object Drive {
    private const val TAG = "Drive"
    private const val PREFS = "photobooth_drive" // sharedpref, so excluded from backups
    private const val KEY_CLIENT_ID = "client_id"
    private const val KEY_CLIENT_SECRET = "client_secret"
    private const val KEY_REFRESH_TOKEN = "refresh_token"
    private const val KEY_EMAIL = "email"
    private const val KEY_FOLDER_ID = "folder_id"

    private const val DEVICE_CODE_URL = "https://oauth2.googleapis.com/device/code"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val API = "https://www.googleapis.com/drive/v3"
    private const val UPLOAD_API = "https://www.googleapis.com/upload/drive/v3"
    private const val SCOPE = "https://www.googleapis.com/auth/drive.file"
    private const val DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"
    private const val FOLDER_MIME = "application/vnd.google-apps.folder"
    private const val FOLDER_NAME = "Photobooth"
    const val SESSION_FOLDER_MISSING = "Session folder is missing"
    const val UNREACHABLE = "Could not reach Google. Is the phone online?"
    private const val FULL = "Google Drive is full. Make some space, or connect another account."

    private const val CHECK_MS = 30_000L

    /** No answer from Google for this long is a problem. One missed check is just a blip. */
    private const val SILENT_MS = 75_000L

    /** appProperties that mark what this app created, so a lost reply doesn't duplicate it. */
    private const val PROP_SESSION = "pbSession"
    private const val PROP_PHOTO = "pbPhoto"

    /** Ids that are safe to put in a query without escaping. */
    private val ID_REGEX = Regex("[A-Za-z0-9_-]+")

    private class Pending(
        val deviceCode: String,
        val userCode: String,
        val verificationUrl: String,
        val expiresAt: Long, // elapsedRealtime
        var intervalSec: Long,
    )

    private var prefs: SharedPreferences? = null
    private var pending: Pending? = null
    private var accessToken: String? = null
    private var accessExpiresAt = 0L
    private var lastError: String? = null

    /** Bumped on connect, cancel and disconnect, so work that started before is thrown away. */
    private var generation = 0

    private val folderLock = Any()
    private val poller = Executors.newSingleThreadScheduledExecutor()

    // How the last check went. A saved token alone doesn't mean that Drive still works.
    private val checker = Executors.newSingleThreadScheduledExecutor()
    private var watch: ScheduledFuture<*>? = null
    private var checked = false // Google has said yes since the app started or connected
    private var answeredAt = 0L // elapsedRealtime of that yes, or of when the wait for it began
    private var refusal: String? = null // Google answered, but it isn't usable

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // a booth's own build brings its client along; one entered on the admin page wins
        if (!p.contains(KEY_CLIENT_ID) && BuildConfig.DEFAULT_DRIVE_CLIENT_ID.isNotEmpty()) {
            p.edit().putString(KEY_CLIENT_ID, BuildConfig.DEFAULT_DRIVE_CLIENT_ID)
                .putString(KEY_CLIENT_SECRET, BuildConfig.DEFAULT_DRIVE_CLIENT_SECRET).apply()
        }
        prefs = p
    }

    private fun prefs() = prefs!!

    private fun saved(key: String): String? = prefs().getString(key, null)

    /** Whether it's signed in. See [problem] for whether that still works. */
    @Synchronized
    fun isConnected(): Boolean = saved(KEY_REFRESH_TOKEN) != null

    /** What the admin page shows. Never includes a secret or token. */
    @Synchronized
    fun toJson(): JSONObject {
        expirePending()
        val p = pending
        val folderId = saved(KEY_FOLDER_ID)
        val state = when {
            p != null -> "pending"
            isConnected() -> "connected"
            else -> "disconnected"
        }
        return JSONObject()
            .put("state", state)
            .put("clientId", saved(KEY_CLIENT_ID) ?: "")
            .put("hasSecret", saved(KEY_CLIENT_SECRET) != null)
            .put("email", saved(KEY_EMAIL) ?: JSONObject.NULL)
            .put("folderName", FOLDER_NAME)
            .put(
                "folderUrl",
                folderId?.let { "https://drive.google.com/drive/folders/$it" } ?: JSONObject.NULL
            )
            .put("userCode", p?.userCode ?: JSONObject.NULL)
            .put("verificationUrl", p?.verificationUrl ?: JSONObject.NULL)
            .put(
                "expiresInSec",
                p?.let { (it.expiresAt - SystemClock.elapsedRealtime()) / 1000 } ?: JSONObject.NULL
            )
            .put("error", lastError ?: JSONObject.NULL)
            .put("problem", problem() ?: JSONObject.NULL)
            .put("problemText", refusal ?: if (problem() != null) UNREACHABLE else JSONObject.NULL)
    }

    // ---- is it still working? ----

    /** Asks Google every [CHECK_MS] while the booth runs. Call it once the upload queue is ready. */
    @Synchronized
    fun startWatching() {
        if (watch != null) return
        answeredAt = SystemClock.elapsedRealtime()
        watch = checker.scheduleWithFixedDelay({
            try {
                check()
            } catch (e: Exception) { // it would end the schedule
                Log.e(TAG, "Drive check failed", e)
            }
        }, 0, CHECK_MS, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun stopWatching() {
        watch?.cancel(false)
        watch = null
    }

    /**
     * Makes a real request, so a sign-in that was ended elsewhere is noticed: [accessToken] then
     * forgets it. With [now], no answer counts as a problem straight away.
     */
    fun check(now: Boolean = false) {
        val started = synchronized(this) {
            if (!isConnected()) return
            generation
        }
        val answer = try {
            val r = driveCall {
                GoogleHttp.get("$API/about?fields=user(emailAddress),storageQuota(limit,usage)", it)
            }
            val quota = r.json.optJSONObject("storageQuota")
            val limit = quota?.optString("limit")?.toLongOrNull() // missing if it's unlimited
            val usage = quota?.optString("usage")?.toLongOrNull()
            if (limit != null && usage != null && usage >= limit) FULL else null
        } catch (e: DriveException) {
            if (e.message == UNREACHABLE || e.code == 429 || e.code >= 500) {
                if (now) synchronized(this) { answeredAt = SystemClock.elapsedRealtime() - SILENT_MS - 1 }
                return // problem() notices if it lasts
            }
            e.message ?: "Google Drive failed"
        }
        val recovered = synchronized(this) {
            if (started != generation) return // signed out, or in again, meanwhile
            val before = problem()
            refusal = answer
            if (answer == null) markWorking()
            before != null && answer == null
        }
        if (recovered) UploadQueue.wake() // outside the lock, like in poll()
    }

    @Synchronized
    private fun markWorking() {
        refusal = null
        checked = true
        answeredAt = SystemClock.elapsedRealtime()
    }

    /** Why a signed-in Drive can't be used: "full", "refused" or "offline". Null if it's fine. */
    @Synchronized
    fun problem(): String? = when {
        !isConnected() -> null
        refusal == FULL -> "full"
        refusal != null -> "refused"
        SystemClock.elapsedRealtime() - answeredAt > SILENT_MS -> "offline"
        else -> null
    }

    /** False until Google has answered for the first time. */
    @Synchronized
    fun isChecked(): Boolean = checked

    // ---- connecting ----

    /** Asks Google for a user code. A blank value means "use the saved one". */
    fun connect(clientId: String, clientSecret: String) {
        val id: String
        val secret: String
        val started: Int
        synchronized(this) {
            if (isConnected()) throw DriveException("Disconnect first")
            id = clientId.ifBlank { saved(KEY_CLIENT_ID) ?: "" }.trim()
            // a saved secret belongs to the saved client ID, not to a new one
            secret = clientSecret.trim().ifEmpty {
                saved(KEY_CLIENT_SECRET)?.takeIf { id == saved(KEY_CLIENT_ID) } ?: ""
            }
            if (id.isEmpty() || secret.isEmpty()) {
                throw DriveException("Enter the client ID and client secret")
            }
            prefs().edit().putString(KEY_CLIENT_ID, id).putString(KEY_CLIENT_SECRET, secret).apply()
            pending = null
            lastError = null
            started = ++generation
        }
        val r = try {
            GoogleHttp.postForm(DEVICE_CODE_URL, mapOf("client_id" to id, "scope" to SCOPE))
        } catch (e: IOException) {
            Log.w(TAG, "Could not reach Google", e)
            throw DriveException(UNREACHABLE)
        }
        if (!r.ok) throw DriveException("Google refused: ${r.errorMessage()}")
        val deviceCode = r.json.optString("device_code")
        val userCode = r.json.optString("user_code")
        if (deviceCode.isEmpty() || userCode.isEmpty()) {
            throw DriveException("Unexpected reply from Google")
        }
        synchronized(this) {
            if (started != generation) return
            val p = Pending(
                deviceCode = deviceCode,
                userCode = userCode,
                verificationUrl = r.json.optString("verification_url")
                    .ifEmpty { "https://www.google.com/device" },
                expiresAt = SystemClock.elapsedRealtime() + r.json.optLong("expires_in", 1800) * 1000,
                intervalSec = r.json.optLong("interval", 5).coerceAtLeast(1),
            )
            pending = p
            schedulePoll(started, p.intervalSec)
        }
    }

    @Synchronized
    fun cancel() {
        generation++
        pending = null
        lastError = null
    }

    private fun schedulePoll(started: Int, delaySec: Long) {
        poller.schedule({
            try {
                poll(started)
            } catch (e: Exception) {
                Log.w(TAG, "Sign-in poll failed", e)
                fail(started, "Sign-in failed, try again")
            }
        }, delaySec, TimeUnit.SECONDS)
    }

    @Synchronized
    private fun fail(started: Int, message: String) {
        if (started != generation) return
        pending = null
        lastError = message
    }

    @Synchronized
    private fun expirePending() {
        val p = pending ?: return
        if (SystemClock.elapsedRealtime() >= p.expiresAt) {
            fail(generation, "The code expired, try again")
        }
    }

    private fun poll(started: Int) {
        val p: Pending
        val fields: Map<String, String>
        synchronized(this) {
            expirePending()
            if (started != generation) return
            p = pending ?: return
            fields = mapOf(
                "client_id" to saved(KEY_CLIENT_ID)!!,
                "client_secret" to saved(KEY_CLIENT_SECRET)!!,
                "device_code" to p.deviceCode,
                "grant_type" to DEVICE_GRANT,
            )
        }
        val r = try {
            GoogleHttp.postForm(TOKEN_URL, fields)
        } catch (e: IOException) {
            Log.w(TAG, "Could not reach Google, will retry", e)
            schedulePoll(started, p.intervalSec)
            return
        }
        if (!r.ok) {
            when {
                r.oauthError == "authorization_pending" -> schedulePoll(started, p.intervalSec)
                r.oauthError == "slow_down" -> {
                    p.intervalSec += 5
                    schedulePoll(started, p.intervalSec)
                }
                r.code >= 500 -> schedulePoll(started, p.intervalSec)
                r.oauthError == "access_denied" -> fail(started, "Access was denied")
                r.oauthError == "expired_token" -> fail(started, "The code expired, try again")
                else -> fail(started, "Google refused: ${r.errorMessage()}")
            }
            return
        }
        val refresh = r.json.optString("refresh_token")
        if (refresh.isEmpty()) {
            fail(started, "Google sent no refresh token")
            return
        }
        synchronized(this) {
            if (started != generation) return
            // durable: losing it means signing in again
            prefs().edit().putString(KEY_REFRESH_TOKEN, refresh).commit()
            rememberAccessToken(r.json)
            markWorking()
            pending = null
        }
        // the connection stands even if these fail: the admin page offers a retry
        try {
            finishSetup()
        } catch (e: DriveException) {
            synchronized(this) { if (started == generation) lastError = e.message }
        }
        UploadQueue.wake() // outside the lock: the queue asks Drive things under its own
    }

    /** Looks up the account and makes sure the root folder exists. */
    fun finishSetup() {
        val started = synchronized(this) {
            lastError = null
            generation
        }
        val r = driveCall { GoogleHttp.get("$API/about?fields=user(emailAddress)", it) }
        val email = r.json.optJSONObject("user")?.optString("emailAddress") ?: ""
        synchronized(this) {
            if (started != generation) return
            if (email.isNotEmpty()) prefs().edit().putString(KEY_EMAIL, email).apply()
        }
        rootFolderId()
        check()
        UploadQueue.wake()
    }

    /**
     * Forgets this phone's sign-in. The client ID and secret stay. It isn't revoked at Google: that
     * ends the access of every phone that uses the same account and client, not just this one's.
     */
    @Synchronized
    fun disconnect() {
        forgetTokens()
        lastError = null
    }

    @Synchronized
    private fun forgetTokens() {
        generation++
        pending = null
        accessToken = null
        refusal = null
        checked = false
        prefs().edit()
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_EMAIL)
            .remove(KEY_FOLDER_ID)
            .commit()
    }

    // ---- using the connection ----

    @Synchronized
    private fun rememberAccessToken(json: JSONObject) {
        accessToken = json.optString("access_token").ifEmpty { null }
        // renewed a minute early
        accessExpiresAt =
            SystemClock.elapsedRealtime() + (json.optLong("expires_in", 3600) - 60) * 1000
    }

    /** A valid access token, refreshed if needed. */
    private fun accessToken(): String {
        val fields: Map<String, String>
        val started: Int
        synchronized(this) {
            accessToken?.takeIf { SystemClock.elapsedRealtime() < accessExpiresAt }
                ?.let { return it }
            fields = mapOf(
                "client_id" to (saved(KEY_CLIENT_ID) ?: ""),
                "client_secret" to (saved(KEY_CLIENT_SECRET) ?: ""),
                "refresh_token" to (saved(KEY_REFRESH_TOKEN)
                    ?: throw DriveException("Google Drive isn’t connected")),
                "grant_type" to "refresh_token",
            )
            started = generation
        }
        val r = GoogleHttp.postForm(TOKEN_URL, fields)
        synchronized(this) {
            if (started != generation) throw DriveException("The connection changed, try again")
            if (r.oauthError == "invalid_grant") {
                // revoked from the Google account, or expired
                forgetTokens()
                lastError = "Google ended the connection. Connect again."
                throw DriveException(lastError!!)
            }
            if (!r.ok) throw DriveException("Google refused: ${r.errorMessage()}", r.code)
            rememberAccessToken(r.json)
            return accessToken ?: throw DriveException("Unexpected reply from Google")
        }
    }

    /**
     * Runs [call] with an access token, once more with a fresh one if Google rejects it.
     * A 404 is returned to the caller; any other failure throws.
     */
    private fun driveCall(call: (String) -> GoogleResponse): GoogleResponse {
        val r = try {
            val first = call(accessToken())
            if (first.code == 401) {
                synchronized(this) { accessToken = null }
                call(accessToken())
            } else {
                first
            }
        } catch (e: IOException) {
            Log.w(TAG, "Could not reach Google", e)
            throw DriveException(UNREACHABLE)
        }
        if (!r.ok && r.code != 404) {
            throw DriveException("Google Drive: ${r.errorMessage()}", r.code)
        }
        return r
    }

    /**
     * The id of the root folder, which is created if it's missing or in the trash.
     * The drive.file scope only shows folders this app made, so a same-named one isn't picked up.
     */
    fun rootFolderId(): String = synchronized(folderLock) {
        val started = synchronized(this) { generation }
        val id = existingFolder(synchronized(this) { saved(KEY_FOLDER_ID) })
            ?: findFolder()
            ?: createFolder()
        synchronized(this) {
            if (started != generation) throw DriveException("The connection changed, try again")
            prefs().edit().putString(KEY_FOLDER_ID, id).apply()
        }
        id
    }

    private fun existingFolder(id: String?): String? {
        if (id == null) return null
        val r = driveCall { GoogleHttp.get("$API/files/${GoogleHttp.encode(id)}?fields=trashed", it) }
        return id.takeIf { r.ok && !r.json.optBoolean("trashed") }
    }

    private fun findFolder(): String? {
        val q = "name = '$FOLDER_NAME' and mimeType = '$FOLDER_MIME' " +
            "and 'root' in parents and trashed = false"
        val url = "$API/files?q=${GoogleHttp.encode(q)}&orderBy=createdTime&fields=files(id)"
        val r = driveCall { GoogleHttp.get(url, it) }
        return r.json.optJSONArray("files")?.optJSONObject(0)?.optString("id")?.ifEmpty { null }
    }

    private fun createFolder(): String {
        val metadata = JSONObject().put("name", FOLDER_NAME).put("mimeType", FOLDER_MIME)
        val r = driveCall { GoogleHttp.postJson("$API/files?fields=id", it, metadata) }
        return r.json.optString("id").ifEmpty {
            throw DriveException("Google Drive: ${r.errorMessage()}")
        }
    }

    // ---- photos ----

    fun findSessionFolder(rootId: String, sessionId: String): String? {
        require(ID_REGEX.matches(rootId) && ID_REGEX.matches(sessionId))
        return findFirst(
            "'$rootId' in parents and mimeType = '$FOLDER_MIME' and trashed = false " +
                "and appProperties has { key='$PROP_SESSION' and value='$sessionId' }"
        )
    }

    fun createSessionFolder(rootId: String, sessionId: String): String {
        val metadata = JSONObject()
            .put("name", sessionId)
            .put("mimeType", FOLDER_MIME)
            .put("parents", JSONArray().put(rootId))
            .put("appProperties", JSONObject().put(PROP_SESSION, sessionId))
        val r = driveCall { GoogleHttp.postJson("$API/files?fields=id", it, metadata) }
        if (r.code == 404) throw DriveException("Photobooth folder is missing", 404)
        return idOf(r)
    }

    fun findPhoto(photoId: String): String? {
        require(ID_REGEX.matches(photoId))
        return findFirst(
            "appProperties has { key='$PROP_PHOTO' and value='$photoId' } and trashed = false"
        )
    }

    /**
     * Uploads the original file and returns its Drive id. A FileNotFoundException means the
     * local photo is gone.
     */
    fun uploadPhoto(
        context: Context,
        folderId: String,
        sessionId: String,
        photo: SessionPhoto,
    ): String {
        val mime = context.contentResolver.getType(photo.uri) ?: "image/jpeg"
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "jpg"
        var bytes: ByteArray? = null
        val (first, declared) = SessionPhotos.open(context, photo)
        val length = first.use { stream ->
            if (declared != AssetFileDescriptor.UNKNOWN_LENGTH) {
                declared
            } else {
                // only some SAF providers
                stream.readBytes().also { bytes = it }.size.toLong()
            }
        }

        val metadata = JSONObject()
            .put("name", "${photo.id}.$extension")
            .put("parents", JSONArray().put(folderId))
            .put(
                "appProperties",
                JSONObject().put(PROP_PHOTO, photo.id).put(PROP_SESSION, sessionId)
            )
        val headers = mapOf(
            "X-Upload-Content-Type" to mime,
            "X-Upload-Content-Length" to length.toString(),
        )
        val start = driveCall {
            GoogleHttp.postJson(
                "$UPLOAD_API/files?uploadType=resumable&fields=id", it, metadata, headers
            )
        }
        if (start.code == 404) throw DriveException(SESSION_FOLDER_MISSING, 404)
        val location = start.location ?: throw DriveException("Unexpected reply from Google", 500)

        val r = driveCall { token ->
            // opened here because driveCall may run this twice
            val stream = bytes?.let { ByteArrayInputStream(it) }
                ?: SessionPhotos.open(context, photo).first
            GoogleHttp.putStream(location, token, mime, stream, length)
        }
        if (r.code == 404) throw DriveException("Upload expired", 404)
        return idOf(r)
    }

    /** Permanent, not to the trash. A file that's already gone is fine. */
    fun deleteFile(fileId: String) {
        driveCall { GoogleHttp.delete("$API/files/${GoogleHttp.encode(fileId)}", it) }
    }

    fun newPickupId(): String {
        val r = driveCall { GoogleHttp.get("$API/files/generateIds?count=1&space=drive", it) }
        val id = r.json.optJSONArray("ids")?.optString(0)
        if (id == null || !Pickup.validId(id)) throw DriveException("Missing Drive file ID", 503)
        return id
    }

    /** Creates the session's photo list. [shareFile] makes it readable. */
    fun writePickup(folderId: String, listId: String, content: JSONObject) {
        require(Pickup.validId(listId) && Pickup.validId(folderId))
        val metadata = JSONObject().put("id", listId).put("name", Pickup.NAME)
            .put("mimeType", Pickup.MIME).put("parents", JSONArray().put(folderId))
        try {
            val r = driveCall {
                GoogleHttp.createJsonFile(
                    "$UPLOAD_API/files?uploadType=multipart&fields=id", it, metadata, content
                )
            }
            if (r.code == 404) throw DriveException(SESSION_FOLDER_MISSING, 404)
            if (idOf(r) != listId) throw DriveException("Unexpected pickup file ID", 400)
            return
        } catch (e: DriveException) {
            if (e.code != 409) throw e
        }

        // The first create may have succeeded before we lost the reply. Verify before reusing it.
        val path = "$API/files/$listId"
        val previous = driveCall {
            GoogleHttp.get("$path?fields=name,mimeType,parents,trashed,size", it)
        }
        val meta = previous.json
        val parents = meta.optJSONArray("parents")
        if (!previous.ok || meta.optString("name") != Pickup.NAME ||
            meta.optString("mimeType") != Pickup.MIME || meta.optBoolean("trashed", true) ||
            meta.optInt("size") !in 1..Pickup.MAX_BYTES || parents?.length() != 1 ||
            parents.optString(0) != folderId
        ) throw DriveException("Existing pickup file does not match this session", 400)
        val media = driveCall { GoogleHttp.get("$path?alt=media", it) }
        if (!media.ok || !Pickup.matches(content, media.json)) {
            throw DriveException("Existing pickup content does not match this session", 400)
        }
    }

    /** Makes a file or folder viewable by anyone with its link. False if it's gone. */
    fun shareFile(id: String): Boolean {
        // repeating this is harmless: Drive keeps a single "anyone" permission
        val permission = JSONObject()
            .put("role", "reader")
            .put("type", "anyone")
            .put("allowFileDiscovery", false)
        return driveCall {
            GoogleHttp.postJson("$API/files/${GoogleHttp.encode(id)}/permissions?fields=id", it, permission)
        }.ok
    }

    /** Makes the folder viewable by anyone with the link, and returns that link. */
    fun shareFolder(folderId: String): String {
        require(ID_REGEX.matches(folderId))
        val url = "$API/files/${GoogleHttp.encode(folderId)}"
        if (!shareFile(folderId)) throw DriveException(SESSION_FOLDER_MISSING, 404)
        val r = driveCall { GoogleHttp.get("$url?fields=webViewLink", it) }
        if (r.code == 404) throw DriveException(SESSION_FOLDER_MISSING, 404)
        return r.json.optString("webViewLink").ifEmpty {
            throw DriveException("Unexpected reply from Google", 500)
        }
    }

    private fun findFirst(query: String): String? {
        val url = "$API/files?q=${GoogleHttp.encode(query)}&fields=files(id)"
        val r = driveCall { GoogleHttp.get(url, it) }
        return r.json.optJSONArray("files")?.optJSONObject(0)?.optString("id")?.ifEmpty { null }
    }

    private fun idOf(r: GoogleResponse): String = r.json.optString("id").ifEmpty {
        throw DriveException("Google Drive: ${r.errorMessage()}")
    }
}
