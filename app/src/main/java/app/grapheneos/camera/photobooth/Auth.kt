package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

enum class Role {
    GUEST, ADMIN;

    fun allows(required: Role) = this == ADMIN || required == GUEST
}

/** [hash] is SHA-256 of the raw token, which is only ever held by the browser. */
data class Token(
    val id: String,
    val hash: String,
    val role: Role,
    val createdAt: Long,
    val expiresAt: Long?,
    var lastSeen: Long,
    val label: String,
)

/**
 * The admin password, the login tokens and the login throttling.
 * Called from the server's threads and the main thread.
 */
object Auth {
    private const val TAG = "Auth"
    private const val PREFS = "photobooth_auth"
    private const val KEY_SALT = "pw_salt"
    private const val KEY_HASH = "pw_hash"
    private const val KEY_ITERATIONS = "pw_iterations"
    private const val KEY_TOKENS = "tokens"

    const val MIN_PASSWORD_LENGTH = 6
    const val ADMIN_TTL_SEC = 12 * 60 * 60
    private const val ITERATIONS = 120_000
    private const val LABEL_MAX = 120
    private const val PERSIST_SEEN_EVERY_MS = 60_000L

    private const val FREE_FAILURES = 5
    private const val FIRST_LOCK_MS = 30_000L
    private const val MAX_LOCK_MS = 15 * 60_000L

    /**
     * Hold this from the throttle check until the result is recorded, so parallel guesses
     * can't all get in before the first failure counts.
     */
    val loginLock = Any()

    private val random = SecureRandom()
    private var prefs: SharedPreferences? = null
    private val tokens = mutableListOf<Token>()
    private var lastPersistAt = 0L

    private class Attempts(var failures: Int = 0, var lockedUntil: Long = 0)

    private val attempts = HashMap<String, Attempts>()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        try {
            load(p.getString(KEY_TOKENS, null))
        } catch (e: Exception) {
            Log.w(TAG, "No usable saved tokens, everyone has to log in again", e)
            tokens.clear()
        }
    }

    private fun prefs() = prefs!!

    // ---- password ----

    @Synchronized
    fun hasPassword(): Boolean = prefs().contains(KEY_HASH)

    /** Written synchronously: the caller shows the QR code right after. */
    fun setPassword(password: String) {
        require(password.length >= MIN_PASSWORD_LENGTH)
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val hash = pbkdf2(password, salt, ITERATIONS)
        synchronized(this) {
            prefs().edit()
                .putString(KEY_SALT, encode(salt))
                .putString(KEY_HASH, encode(hash))
                .putInt(KEY_ITERATIONS, ITERATIONS)
                .commit()
        }
    }

    fun checkPassword(password: String): Boolean {
        val salt: ByteArray
        val expected: ByteArray
        val iterations: Int
        synchronized(this) {
            val p = prefs()
            salt = decode(p.getString(KEY_SALT, null) ?: return false)
            expected = decode(p.getString(KEY_HASH, null) ?: return false)
            iterations = p.getInt(KEY_ITERATIONS, ITERATIONS)
        }
        // outside the lock: it's slow on purpose, and every request needs lookup()
        return MessageDigest.isEqual(expected, pbkdf2(password, salt, iterations))
    }

    /** Returns false if [current] is wrong. */
    fun changePassword(current: String, new: String, revokeGuests: Boolean): Boolean {
        if (!checkPassword(current)) return false
        setPassword(new)
        if (revokeGuests) revokeAll(Role.GUEST)
        return true
    }

    /** Forgets the password and signs everyone out. */
    @Synchronized
    fun reset() {
        val removed = tokens.toList()
        tokens.clear()
        attempts.clear()
        prefs().edit().clear().commit()
        removed.forEach { FrameBus.disconnectAuth(it.id) }
    }

    private fun pbkdf2(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    // ---- tokens ----

    /** Returns the raw token (for the cookie) and its record. */
    @Synchronized
    fun issue(role: Role, label: String): Pair<String, Token> {
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        val raw = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val now = System.currentTimeMillis()
        val token = Token(
            id = ByteArray(8).also { random.nextBytes(it) }.toHex(),
            hash = sha256(raw),
            role = role,
            createdAt = now,
            expiresAt = if (role == Role.ADMIN) now + ADMIN_TTL_SEC * 1000L else null,
            lastSeen = now,
            label = label.take(LABEL_MAX),
        )
        dropExpired()
        tokens.add(token)
        save(durable = true)
        return raw to token
    }

    @Synchronized
    fun lookup(raw: String): Token? {
        val hash = sha256(raw)
        val token = tokens.find { it.hash == hash } ?: return null
        val now = System.currentTimeMillis()
        if (isExpired(token, now)) {
            tokens.remove(token)
            save()
            return null
        }
        token.lastSeen = now
        // don't write prefs on every thumbnail request
        if (SystemClock.elapsedRealtime() - lastPersistAt >= PERSIST_SEEN_EVERY_MS) save()
        return token
    }

    @Synchronized
    fun exists(id: String): Boolean = tokens.any { it.id == id }

    @Synchronized
    fun list(): List<Token> {
        dropExpired()
        return tokens.map { it.copy() }
    }

    @Synchronized
    fun revoke(id: String): Token? {
        val token = tokens.find { it.id == id } ?: return null
        tokens.remove(token)
        save(durable = true) // a revoked token must not come back if the app is killed
        FrameBus.disconnectAuth(id)
        return token
    }

    @Synchronized
    fun revokeAll(role: Role) {
        tokens.filter { it.role == role }.forEach { revoke(it.id) }
    }

    private fun isExpired(token: Token, now: Long) = token.expiresAt?.let { now >= it } ?: false

    private fun dropExpired() {
        val now = System.currentTimeMillis()
        tokens.removeAll { isExpired(it, now) }
    }

    /** [durable] waits for the disk: apply() loses the write if the app is killed right after. */
    private fun save(durable: Boolean = false) {
        val array = JSONArray()
        for (t in tokens) {
            array.put(
                JSONObject()
                    .put("id", t.id)
                    .put("hash", t.hash)
                    .put("role", t.role.name)
                    .put("createdAt", t.createdAt)
                    .put("expiresAt", t.expiresAt ?: JSONObject.NULL)
                    .put("lastSeen", t.lastSeen)
                    .put("label", t.label)
            )
        }
        lastPersistAt = SystemClock.elapsedRealtime()
        val edit = prefs().edit().putString(KEY_TOKENS, array.toString())
        if (durable) edit.commit() else edit.apply()
    }

    private fun load(saved: String?) {
        tokens.clear()
        val array = JSONArray(saved ?: return)
        for (i in 0 until array.length()) {
            val o = array.getJSONObject(i)
            tokens.add(
                Token(
                    id = o.getString("id"),
                    hash = o.getString("hash"),
                    role = Role.valueOf(o.getString("role")),
                    createdAt = o.getLong("createdAt"),
                    expiresAt = if (o.isNull("expiresAt")) null else o.getLong("expiresAt"),
                    lastSeen = o.getLong("lastSeen"),
                    label = o.getString("label"),
                )
            )
        }
    }

    // ---- throttling ----

    /** Seconds left on [ip]'s lock, or null if it may try now. */
    @Synchronized
    fun loginAllowed(ip: String): Long? {
        val left = (attempts[ip]?.lockedUntil ?: return null) - SystemClock.elapsedRealtime()
        return if (left > 0) (left + 999) / 1000 else null
    }

    @Synchronized
    fun loginFailed(ip: String) {
        val a = attempts.getOrPut(ip) { Attempts() }
        a.failures++
        if (a.failures >= FREE_FAILURES) {
            val doublings = minOf(a.failures - FREE_FAILURES, 10)
            a.lockedUntil = SystemClock.elapsedRealtime() + minOf(FIRST_LOCK_MS shl doublings, MAX_LOCK_MS)
        }
    }

    @Synchronized
    fun loginSucceeded(ip: String) {
        attempts.remove(ip)
    }

    // ---- encoding ----

    private fun sha256(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHex()

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decode(text: String) = Base64.decode(text, Base64.NO_WRAP)
}
