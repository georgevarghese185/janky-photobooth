package app.grapheneos.camera.photobooth

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import app.grapheneos.camera.BuildConfig
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject

class PhotoboothServer(private val context: Context, port: Int) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "PhotoboothServer"
        private const val MIME_HTML = "text/html; charset=utf-8"
        private const val MIME_JSON = "application/json; charset=utf-8"
    }

    private val startedAt = SystemClock.elapsedRealtime()

    override fun serve(session: IHTTPSession): Response {
        if (session.method != Method.GET) {
            return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "Method not allowed")
        }
        return try {
            when (session.uri) {
                "/", "/index.html" -> asset("web/index.html", MIME_HTML)
                "/api/status" -> status()
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error serving ${session.uri}", e)
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Internal error")
        }
    }

    private fun asset(path: String, mime: String): Response {
        val bytes = context.assets.open(path).use { it.readBytes() }
        return newFixedLengthResponse(Response.Status.OK, mime, bytes.inputStream(), bytes.size.toLong())
    }

    private fun status(): Response {
        val bm = context.getSystemService(BatteryManager::class.java)
        val json = JSONObject().apply {
            put("app", "Janky Photobooth")
            put("version", BuildConfig.VERSION_NAME)
            put("uptimeSec", (SystemClock.elapsedRealtime() - startedAt) / 1000)
            put("ip", NetworkInfo.lanIpv4() ?: JSONObject.NULL)
            put("port", listeningPort)
            put("batteryPercent", bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1)
            put("charging", bm?.isCharging ?: false)
            put("cameraInForeground", PhotoboothService.cameraInForeground)
            put("serverTimeMs", System.currentTimeMillis())
        }
        return newFixedLengthResponse(Response.Status.OK, MIME_JSON, json.toString()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }
}
