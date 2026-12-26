package app.grapheneos.camera.photobooth

import android.content.Context
import app.grapheneos.camera.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64

/** Blank origin preserves the original Drive folder QR. Settings apply when a session ends. */
internal class PickupSettings(val origin: String, val days: Int) {
    init {
        require(days in 1..30)
        if (origin.isNotEmpty()) {
            val uri = URI.create(origin)
            require(origin.length <= 255 && uri.scheme == "https" && !uri.host.isNullOrEmpty())
            require(uri.rawUserInfo == null && uri.rawPath.isEmpty() && uri.rawQuery == null &&
                uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535))
        }
    }

    fun json() = JSONObject().put("origin", origin).put("days", days)

    fun store(context: Context) = prefs(context).edit().putString("settings", json().toString()).commit()

    fun freeze(photoIds: List<String>, now: Instant = Instant.now()): Pickup? {
        if (origin.isEmpty()) return null
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        return Pickup(origin, now.plus(days.toLong(), ChronoUnit.DAYS), secret, photoIds.toList())
    }

    companion object {
        private fun prefs(context: Context) = context.getSharedPreferences("pickup", Context.MODE_PRIVATE)

        fun read(context: Context): PickupSettings {
            val raw = prefs(context).getString("settings", null)
                ?: return PickupSettings(BuildConfig.DEFAULT_PICKUP_ORIGIN, 7)
            val saved = JSONObject(raw)
            return PickupSettings(saved.getString("origin"), saved.getInt("days"))
        }
    }
}

/** Private app storage only. The Drive document contains a digest, never the URL or secret. */
internal class Pickup(
    val origin: String,
    val expiresAt: Instant,
    private val secret: String,
    private val kept: List<String>,
) {
    fun url(listId: String): String {
        require(validId(listId))
        return "$origin/p#$listId.$secret"
    }

    fun json() = JSONObject()
        .put("origin", origin)
        .put("expiresAt", expiresAt.toString())
        .put("secret", secret)
        .put("kept", JSONArray(kept))

    fun manifest(uploaded: Map<String, String>, now: Instant = Instant.now()): JSONObject {
        // A failed remote deletion leaves the ID in uploaded. Only the final selection decides.
        val files = kept.mapNotNull(uploaded::get)
        if (files.isEmpty()) throw DriveException("No kept photos were uploaded", 400)
        if (files.any { !validId(it) } || files.distinct().size != files.size) {
            throw DriveException("Invalid uploaded file list", 400)
        }
        if (!expiresAt.isAfter(now)) throw DriveException("Pickup window expired", 410)
        val digest = MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8))
        val result = JSONObject()
            .put("version", 1)
            .put("expiresAt", expiresAt.toString())
            .put("secretSha256", digest.joinToString("") { "%02x".format(it) })
            .put("files", JSONArray(files))
        if (result.toString().toByteArray().size > MAX_BYTES) {
            throw DriveException("Too many photos for one link", 400)
        }
        return result
    }

    companion object {
        const val NAME = "pickup.json"
        const val MIME = "application/json"
        const val MAX_BYTES = 64 * 1024
        private val idPattern = Regex("[A-Za-z0-9_-]{10,160}")

        fun validId(value: String) = idPattern.matches(value)

        fun read(saved: JSONObject): Pickup {
            val kept = saved.getJSONArray("kept")
            return Pickup(
                saved.getString("origin"), Instant.parse(saved.getString("expiresAt")),
                saved.getString("secret"), List(kept.length()) { kept.getString(it) },
            )
        }

        fun matches(expected: JSONObject, actual: JSONObject): Boolean {
            val desired = expected.getJSONArray("files")
            val found = actual.optJSONArray("files") ?: return false
            return actual.length() == expected.length() && actual.opt("version") == 1 &&
                actual.opt("expiresAt") == expected.getString("expiresAt") &&
                actual.opt("secretSha256") == expected.getString("secretSha256") &&
                found.length() == desired.length() &&
                (0 until desired.length()).all { found.opt(it) == desired.getString(it) }
        }
    }
}
