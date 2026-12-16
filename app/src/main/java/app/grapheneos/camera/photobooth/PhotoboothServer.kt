package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
                "/status.html" -> asset("web/status.html", MIME_HTML)
                "/api/status" -> status()
                "/stream" -> stream(session)
                "/api/frame.jpg" -> singleFrame()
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

    private fun stream(session: IHTTPSession): Response {
        // validated because it's echoed back in /api/status
        val id = session.parameters["viewer"]?.firstOrNull()
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
            ?: "anonymous"
        val token = FrameBus.connect(id) // ends any previous viewer
        return try {
            newChunkedResponse(
                Response.Status.OK, "multipart/x-mixed-replace; boundary=frame", MjpegInputStream(token)
            ).apply {
                addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
                addHeader("Pragma", "no-cache")
                addHeader("Connection", "close")
            }
        } catch (e: Exception) {
            FrameBus.disconnect(token) // don't leave a phantom viewer bound
            throw e
        }
    }

    /** For debugging only. Not a viewer, so it never binds or takes over the stream. */
    private fun singleFrame(): Response {
        val jpeg = FrameBus.latestFrame?.jpeg
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "No frame")
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", jpeg.inputStream(), jpeg.size.toLong())
            .apply { addHeader("Cache-Control", "no-store") }
    }

    private fun batteryTempC(): Double? {
        // a null receiver registers nothing, it only reads the sticky broadcast
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val tenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return if (tenths == Int.MIN_VALUE) null else tenths / 10.0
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
            put("stream", JSONObject().apply {
                val frame = FrameBus.latestFrame
                put("viewer", FrameBus.currentViewerId ?: JSONObject.NULL)
                put("bound", PhotoboothPreview.bound)
                put("fps", Math.round(FrameBus.measuredFps * 10) / 10.0)
                put("width", frame?.width ?: JSONObject.NULL)
                put("height", frame?.height ?: JSONObject.NULL)
                put("mirrored", PhotoboothPreview.frontCamera)
                put("unavailableReason", PhotoboothPreview.unavailableReason ?: JSONObject.NULL)
            })
            put("batteryTempC", batteryTempC() ?: JSONObject.NULL)
        }
        return newFixedLengthResponse(Response.Status.OK, MIME_JSON, json.toString()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }
}
