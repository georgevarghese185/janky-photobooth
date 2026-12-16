package app.grapheneos.camera.photobooth

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A response from a Google endpoint. [json] is empty if the body wasn't a JSON object. */
class GoogleResponse(val code: Int, val json: JSONObject) {
    val ok get() = code in 200..299

    /** The OAuth error code, e.g. "invalid_grant". Drive API errors have an object here instead. */
    val oauthError: String?
        get() = json.opt("error") as? String ?: json.opt("error_code") as? String

    /** Something fit to show the admin. */
    fun errorMessage(): String = json.optJSONObject("error")?.optString("message")?.ifEmpty { null }
        ?: json.optString("error_description").ifEmpty { null }
        ?: oauthError
        ?: "HTTP $code"
}

/** Blocking HTTPS calls to Google. Never call these on the main thread. */
object GoogleHttp {

    private const val TIMEOUT_MS = 15_000

    fun postForm(url: String, fields: Map<String, String>): GoogleResponse {
        val body = fields.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
        return request("POST", url, null, "application/x-www-form-urlencoded", body)
    }

    fun get(url: String, accessToken: String): GoogleResponse =
        request("GET", url, accessToken, null, null)

    fun postJson(url: String, accessToken: String, json: JSONObject): GoogleResponse =
        request("POST", url, accessToken, "application/json; charset=UTF-8", json.toString())

    fun encode(text: String): String = URLEncoder.encode(text, "UTF-8")

    private fun request(
        method: String,
        url: String,
        accessToken: String?,
        contentType: String?,
        body: String?,
    ): GoogleResponse {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = false
            accessToken?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                val bytes = body.toByteArray()
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", contentType)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val code = connection.responseCode
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val text = stream?.use { it.readBytes().decodeToString() } ?: ""
            val json = try {
                JSONObject(text)
            } catch (e: org.json.JSONException) {
                if (code in 200..299 && text.isNotBlank()) throw IOException("Unexpected reply from Google")
                JSONObject()
            }
            return GoogleResponse(code, json)
        } finally {
            connection.disconnect()
        }
    }
}
