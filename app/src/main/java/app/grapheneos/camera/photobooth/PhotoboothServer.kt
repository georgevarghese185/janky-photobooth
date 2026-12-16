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
import java.io.FileNotFoundException

class PhotoboothServer(private val context: Context, port: Int) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "PhotoboothServer"
        private const val MIME_HTML = "text/html; charset=utf-8"
        private const val MIME_JSON = "application/json; charset=utf-8"
        private const val MIME_JS = "text/javascript; charset=utf-8"
        private const val MIME_CSS = "text/css; charset=utf-8"
    }

    private val startedAt = SystemClock.elapsedRealtime()

    private val photoPath = Regex("^/api/photos/([^/]+)(/thumb)?$")

    private val knownPaths = setOf(
        "/", "/index.html", "/app.js", "/app.css", "/status.html", "/api/status", "/stream",
        "/api/frame.jpg", "/api/capture", "/api/session", "/api/session/end",
    )

    override fun serve(session: IHTTPSession): Response = try {
        val uri = session.uri
        val m = session.method
        if (m == Method.POST) drainBody(session)
        val photoMatch = photoPath.matchEntire(uri)
        when {
            m == Method.GET && (uri == "/" || uri == "/index.html") -> asset("web/index.html", MIME_HTML)
            m == Method.GET && uri == "/app.js" -> asset("web/app.js", MIME_JS)
            m == Method.GET && uri == "/app.css" -> asset("web/app.css", MIME_CSS)
            m == Method.GET && uri == "/status.html" -> asset("web/status.html", MIME_HTML)
            m == Method.GET && uri == "/api/status" -> status()
            m == Method.GET && uri == "/stream" -> stream(session)
            m == Method.GET && uri == "/api/frame.jpg" -> singleFrame()
            m == Method.POST && uri == "/api/capture" -> capture()
            m == Method.GET && uri == "/api/session" -> json(PhotoboothSession.toJson())
            m == Method.POST && uri == "/api/session/end" -> json(PhotoboothSession.end())
            photoMatch != null ->
                photo(m, photoMatch.groupValues[1], photoMatch.groupValues[2].isNotEmpty())
            uri in knownPaths -> methodNotAllowed()
            else -> notFound()
        }
    } catch (e: Exception) {
        Log.e(TAG, "Error serving ${session.uri}", e)
        newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Internal error")
    }

    /** No route takes a body, but an unread one would break keep-alive. */
    private fun drainBody(session: IHTTPSession) {
        try {
            session.parseBody(HashMap())
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the request body", e)
        }
    }

    private fun notFound() =
        newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")

    private fun methodNotAllowed() =
        newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "Method not allowed")

    private fun json(obj: JSONObject, status: Response.IStatus = Response.Status.OK): Response =
        newFixedLengthResponse(status, MIME_JSON, obj.toString()).apply {
            addHeader("Cache-Control", "no-store")
        }

    private fun error(status: Response.IStatus, message: String) =
        json(JSONObject().put("error", message), status)

    private fun capture(): Response = try {
        val p = RemoteCapture.capture()
        json(JSONObject().put("photo", JSONObject().put("id", p.id).put("takenAt", p.takenAt)))
    } catch (e: CaptureFailure) {
        error(statusFor(e.httpStatus), e.message ?: "Capture failed")
    }

    private fun statusFor(code: Int): Response.IStatus = when (code) {
        409 -> Response.Status.CONFLICT
        503 -> Response.Status.SERVICE_UNAVAILABLE
        504 -> GatewayTimeout
        else -> Response.Status.INTERNAL_ERROR
    }

    /** NanoHTTPD has no 504. */
    private object GatewayTimeout : Response.IStatus {
        override fun getDescription() = "504 Gateway Timeout"
        override fun getRequestStatus() = 504
    }

    private fun photo(method: Method, id: String, thumb: Boolean): Response {
        if (!PhotoboothSession.PHOTO_ID_REGEX.matches(id)) return notFound()
        val photo = PhotoboothSession.find(id) ?: return notFound()
        return try {
            when {
                method == Method.GET && thumb -> {
                    val jpeg = SessionPhotos.thumbnail(context, photo)
                    image(newFixedLengthResponse(
                        Response.Status.OK, "image/jpeg", jpeg.inputStream(), jpeg.size.toLong()
                    ))
                }
                method == Method.GET -> {
                    val (stream, length) = SessionPhotos.open(context, photo)
                    image(
                        if (length >= 0) {
                            newFixedLengthResponse(Response.Status.OK, "image/jpeg", stream, length)
                        } else {
                            newChunkedResponse(Response.Status.OK, "image/jpeg", stream)
                        }
                    )
                }
                method == Method.DELETE && !thumb -> delete(photo)
                else -> methodNotAllowed()
            }
        } catch (e: FileNotFoundException) {
            // deleted outside the app, so drop it from the strip too
            PhotoboothSession.remove(id)
            notFound()
        }
    }

    // an id never changes content
    private fun image(response: Response) =
        response.apply { addHeader("Cache-Control", "private, max-age=86400") }

    private fun delete(photo: SessionPhoto): Response = try {
        SessionPhotos.delete(context, photo)
        // not a text type, or NanoHTTPD would gzip a body onto the 204
        newFixedLengthResponse(
            Response.Status.NO_CONTENT, "application/octet-stream", ByteArray(0).inputStream(), 0
        )
    } catch (e: SecurityException) {
        Log.w(TAG, "Not allowed to delete ${photo.id}", e)
        error(
            Response.Status.CONFLICT,
            "Can't delete this photo from here. Delete it in the phone's gallery."
        )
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
            put("session", PhotoboothSession.summaryJson())
            put("capturing", RemoteCapture.inFlight)
        }
        return json(json)
    }
}
