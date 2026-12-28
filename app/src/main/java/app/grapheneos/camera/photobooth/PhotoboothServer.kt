package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import app.grapheneos.camera.BuildConfig
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.DataInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URLEncoder

class PhotoboothServer(private val context: Context, port: Int) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "PhotoboothServer"
        private const val MIME_HTML = "text/html; charset=utf-8"
        private const val MIME_JSON = "application/json; charset=utf-8"
        private const val MIME_JS = "text/javascript; charset=utf-8"
        private const val MIME_CSS = "text/css; charset=utf-8"

        private const val SLIDE_SIZE = 1600
        private const val GUEST_COOKIE = "pb_guest"
        private const val ADMIN_COOKIE = "pb_admin"
        private const val GUEST_MAX_AGE_SEC = 400 * 24 * 60 * 60 // Chrome's cap
        private const val MAX_BODY_BYTES = 4096L
        private const val FRAME_UPLOAD_PATH = "/api/admin/overlay"
        private const val SETUP_MESSAGE = "Finish setup on the phone"
    }

    private val startedAt = SystemClock.elapsedRealtime()

    private class Request(
        val session: IHTTPSession,
        val match: MatchResult,
        /** The caller's highest valid token, if any. */
        val auth: Token?,
        val body: JSONObject?,
    )

    /** A null [role] means public. [page] routes answer with HTML, redirects included. */
    private class Route(
        val method: Method,
        val path: Regex,
        val role: Role?,
        val page: Boolean,
        val handler: (Request) -> Response,
    )

    private fun get(path: String, role: Role?, handler: (Request) -> Response) =
        Route(Method.GET, Regex(path), role, false, handler)

    private fun post(path: String, role: Role?, handler: (Request) -> Response) =
        Route(Method.POST, Regex(path), role, false, handler)

    private fun delete(path: String, role: Role?, handler: (Request) -> Response) =
        Route(Method.DELETE, Regex(path), role, false, handler)

    private fun page(path: String, role: Role?, file: String) =
        Route(Method.GET, Regex(path), role, true) { asset("web/$file", MIME_HTML) }

    private fun script(path: String, role: Role?, file: String) =
        get(path, role) { asset("web/$file", MIME_JS) }

    private val routes = listOf(
        page("/login", null, "login.html"),
        script("/login\\.js", null, "login.js"),
        get("/app\\.css", null) { asset("web/app.css", MIME_CSS) },
        get("/host\\.css", Role.ADMIN) { asset("web/host.css", MIME_CSS) },
        script("/dial\\.js", Role.ADMIN, "dial.js"),
        // public: the login page uses them too
        get("/filters/([a-z]+)\\.webp", null) { filterPicture(it.match.groupValues[1]) },
        get("/fonts/(outfit|inter|jetbrains-mono)\\.woff2", null) { font(it.match.groupValues[1]) },
        get("/fonts/instrument-serif-italic\\.ttf", null) { asset("web/fonts/instrument-serif-italic.ttf", "font/ttf") },
        post("/api/login", null, ::login),

        page("/|/index\\.html", Role.GUEST, "index.html"),
        script("/app\\.js", Role.GUEST, "app.js"),
        script("/frame\\.js", Role.GUEST, "frame.js"),
        script("/health\\.js", Role.GUEST, "health.js"),
        page("/view", Role.GUEST, "view.html"),
        script("/view\\.js", Role.GUEST, "view.js"),
        get("/api/view", Role.GUEST) { viewfinderPoll() },
        delete("/api/view", Role.GUEST) { Viewfinder.gone(); noContent() },
        post("/api/countdown/([235])", Role.GUEST) {
            Viewfinder.startCountdown(it.match.groupValues[1].toInt())
            noContent()
        },
        post("/api/view/gallery/([^/]+)", Role.GUEST) {
            Viewfinder.showGallery(it.match.groupValues[1])
            noContent()
        },
        delete("/api/view/gallery", Role.GUEST) { Viewfinder.showGallery(null); noContent() },
        delete("/api/countdown", Role.GUEST) { Viewfinder.cancelCountdown(); noContent() },
        get("/stream", Role.GUEST) { stream(it) },
        get("/api/frame\\.jpg", Role.GUEST) { singleFrame() },
        get("/api/status", Role.GUEST) { status(it.auth!!.role) },
        get("/api/session", Role.GUEST) { json(PhotoboothSession.toJson()) },
        get("/api/admin/filters", Role.ADMIN) { filtersInfo() },
        post("/api/admin/filters/(on|off)", Role.ADMIN) {
            PhotoFilters.setEnabled(it.match.groupValues[1] == "on")
            filtersInfo()
        },
        get("/api/admin/look", Role.ADMIN) { json(CameraLook.toJson()) },
        post("/api/admin/look", Role.ADMIN) {
            try {
                CameraLook.set(it.body ?: JSONObject())
                json(CameraLook.toJson())
            } catch (e: JSONException) {
                error(Response.Status.BAD_REQUEST, "That setting can't be used")
            } catch (e: IllegalArgumentException) {
                error(Response.Status.BAD_REQUEST, e.message ?: "That setting can't be used")
            }
        },
        get("/api/admin/mirror", Role.ADMIN) { mirrorInfo() },
        post("/api/admin/mirror/(on|off)", Role.ADMIN) {
            PreviewMirror.set(it.match.groupValues[1] == "on")
            mirrorInfo()
        },
        post("/api/admin/mirror/logo/(on|off)", Role.ADMIN) {
            PreviewMirror.setFrameReadable(it.match.groupValues[1] == "on")
            mirrorInfo()
        },
        post("/api/filter/([a-z0-9]{1,16})", Role.GUEST) {
            val f = PhotoFilters.byId(it.match.groupValues[1])
            if (f == null) {
                notFound()
            } else {
                PhotoFilters.current = f
                noContent()
            }
        },
        get("/api/capture", Role.GUEST) { captureProgress() },
        post("/api/capture", Role.GUEST) { capture() },
        post("/api/session/end", Role.GUEST) { endSession() },
        post("/api/session/next", Role.GUEST) { nextSession() },
        post("/api/session/leave", Role.GUEST) { json(PhotoboothSession.leave()) },
        get("/api/session/share-qr\\.svg", Role.GUEST) { shareQr(it.session.parameters["s"]?.firstOrNull()) },
        get("/api/photos/([^/]+)", Role.GUEST) { photo(it.match.groupValues[1]) },
        get("/api/photos/([^/]+)/thumb", Role.GUEST) { thumbnail(it.match.groupValues[1]) },
        delete("/api/photos/([^/]+)", Role.GUEST) { deletePhoto(it.match.groupValues[1]) },

        page("/photos", Role.ADMIN, "photos.html"),
        script("/photos\\.js", Role.ADMIN, "photos.js"),
        get("/api/admin/photos", Role.ADMIN) { allPhotos() },
        post("/api/admin/slideshow/(on|off|all|picked)", Role.ADMIN) {
            Slideshow.setMode(it.match.groupValues[1])
            noContent()
        },
        post("/api/admin/slideshow/photos", Role.ADMIN, ::chooseForSlideshow),
        post("/api/admin/kiosk/(on|off)", Role.ADMIN) {
            Kiosk.set(it.match.groupValues[1] == "on")
            noContent()
        },
        get("/api/slideshow", Role.GUEST) {
            json(JSONObject().put("photos", JSONArray(Slideshow.photos().map { p -> p.id })))
        },
        get("/api/slideshow/([0-9_]{1,40})", Role.GUEST) { slide(it.match.groupValues[1]) },
        get("/api/admin/photos/qr/([0-9A-Za-z_-]{1,40})", Role.ADMIN) { groupQr(it.match.groupValues[1]) },
        get("/api/admin/photos/([0-9_]{1,40})", Role.ADMIN) { pastPhoto(it.match.groupValues[1], ::fullImage) },
        get("/api/admin/photos/([0-9_]{1,40})/thumb", Role.ADMIN) { pastPhoto(it.match.groupValues[1], ::thumbImage) },
        page("/admin", Role.ADMIN, "admin.html"),
        script("/admin\\.js", Role.ADMIN, "admin.js"),
        script("/hostlock\\.js", Role.ADMIN, "hostlock.js"),
        post("/api/admin/headline", Role.ADMIN) {
            Headline.set(it.body?.optString("text").orEmpty())
            noContent()
        },
        get("/api/admin/host-qr", Role.ADMIN) { addressQr("admin") },
        get("/api/admin/tablet-qr", Role.ADMIN) { addressQr("") },
        post("/api/admin/uploads/retry", Role.ADMIN) { UploadQueue.retryAll(); noContent() },
        page("/status\\.html", Role.ADMIN, "status.html"),
        script("/status\\.js", Role.ADMIN, "status.js"),
        script("/viewer\\.js", Role.ADMIN, "viewer.js"),
        get("/api/admin/tokens", Role.ADMIN) { listTokens(it.auth!!) },
        delete("/api/admin/tokens", Role.ADMIN) { Auth.revokeAll(Role.GUEST); noContent() },
        delete("/api/admin/tokens/([0-9a-f]{16})", Role.ADMIN) {
            if (Auth.revoke(it.match.groupValues[1]) != null) noContent() else notFound()
        },
        post("/api/admin/password", Role.ADMIN, ::changePassword),
        post("/api/logout", Role.ADMIN, ::logout),
        get("/api/admin/pickup", Role.ADMIN) { json(PickupSettings.read(context).json()) },
        post("/api/admin/pickup", Role.ADMIN, ::configurePickup),
        get("/api/admin/pickup/recent", Role.ADMIN) {
            json(JSONObject().put("links", UploadQueue.recentPickups()))
        },

        get("/api/admin/drive", Role.ADMIN) { json(Drive.toJson()) },
        post("/api/admin/drive/connect", Role.ADMIN, ::connectDrive),
        post("/api/admin/drive/cancel", Role.ADMIN) { Drive.cancel(); json(Drive.toJson()) },
        post("/api/admin/drive/folder", Role.ADMIN) { drive { Drive.finishSetup() } },
        post("/api/admin/drive/check", Role.ADMIN) { drive { Drive.check(now = true) } },
        delete("/api/admin/drive", Role.ADMIN) { drive { Drive.disconnect() } },

        // "overlay" is the photo frame; /api/frame.jpg is a frame of the video stream
        get("/api/overlay/(frame-[0-9]{1,20})", Role.GUEST) { overlay(it.match.groupValues[1]) },
        get("/api/admin/overlay", Role.ADMIN) { overlayInfo() },
        post(FRAME_UPLOAD_PATH, Role.ADMIN, ::uploadOverlay),
        delete("/api/admin/overlay", Role.ADMIN) {
            PhotoFrame.remove(context, PhotoboothSession.frameName())
            overlayInfo()
        },
    )

    override fun serve(session: IHTTPSession): Response {
        val response = try {
            handle(session)
        } catch (e: Exception) {
            Log.e(TAG, "Error serving ${session.uri}", e)
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Internal error")
        }
        // a refused upload leaves its body unread, so the connection can't be reused
        if (session.uri == FRAME_UPLOAD_PATH && session.method == Method.POST &&
            response.status != Response.Status.OK
        ) {
            response.addHeader("Connection", "close")
        }
        response.addHeader("X-Content-Type-Options", "nosniff")
        response.addHeader("Referrer-Policy", "no-referrer")
        return response
    }

    private fun handle(session: IHTTPSession): Response {
        val m = session.method
        val length = session.headers["content-length"]
        // the upload reads its own body, once the caller has been checked
        val upload = m == Method.POST && session.uri == FRAME_UPLOAD_PATH
        if (!upload && length != null && (length.toLongOrNull() ?: Long.MAX_VALUE) > MAX_BODY_BYTES) {
            // the body stays unread, so the connection can't be reused
            return error(Response.Status.PAYLOAD_TOO_LARGE, "Request too large")
                .apply { addHeader("Connection", "close") }
        }
        // before any early return: an unread body would break keep-alive
        val body = if (!upload && (m == Method.POST || m == Method.DELETE)) readJson(session) else null

        val uri = session.uri
        val samePath = routes.mapNotNull { r -> r.path.matchEntire(uri)?.let { r to it } }
        val found = samePath.firstOrNull { it.first.method == m }

        if (!Auth.hasPassword()) return setupRequired(found?.first?.page == true)
        if (found == null) return if (samePath.isEmpty()) notFound() else methodNotAllowed()
        val (route, match) = found

        if ((m == Method.POST || m == Method.DELETE) && !sameOrigin(session)) {
            return error(Response.Status.FORBIDDEN, "Cross-origin request")
        }

        val auth = caller(session)
        val required = route.role
        if (required != null && (auth == null || !auth.role.allows(required))) {
            return when {
                // a guest asking for an admin page is sent to the admin login
                route.page -> redirectToLogin(uri)
                auth == null -> error(Response.Status.UNAUTHORIZED, "login required")
                else -> error(Response.Status.FORBIDDEN, "admin login required")
            }
        }
        return route.handler(Request(session, match, auth, body))
    }

    /** Null when there is no body or it isn't a JSON object. */
    private fun readJson(session: IHTTPSession): JSONObject? = try {
        // NanoHTTPD assumes US-ASCII without a charset, which would mangle passwords
        if (session.headers["content-type"]?.startsWith("application/json") == true) {
            session.headers["content-type"] = "application/json; charset=UTF-8"
        }
        val files = HashMap<String, String>()
        session.parseBody(files)
        files["postData"]?.let { JSONObject(it) }
    } catch (e: Exception) {
        Log.w(TAG, "Could not read the request body", e)
        null
    }

    private fun sameOrigin(session: IHTTPSession): Boolean {
        val host = session.headers["host"] ?: return false
        return session.headers["origin"] == "https://$host"
    }

    private fun cookieToken(session: IHTTPSession, name: String): Token? =
        session.cookies.read(name)?.let { Auth.lookup(it) }

    private fun caller(session: IHTTPSession): Token? =
        cookieToken(session, ADMIN_COOKIE)?.takeIf { it.role == Role.ADMIN }
            ?: cookieToken(session, GUEST_COOKIE)

    private fun redirectToLogin(next: String): Response {
        @Suppress("DEPRECATION") // browsers handle 302 fine for a GET
        val response = newFixedLengthResponse(Response.Status.FOUND, MIME_PLAINTEXT, "")
        val encoded = URLEncoder.encode(next, "UTF-8").replace("%2F", "/")
        response.addHeader("Location", "/login?next=$encoded")
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    private fun setupRequired(page: Boolean): Response {
        if (!page) return error(Response.Status.SERVICE_UNAVAILABLE, SETUP_MESSAGE)
        val html = "<!DOCTYPE html><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<title>Photobooth</title><h1>$SETUP_MESSAGE</h1>"
        return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, MIME_HTML, html)
            .apply { addHeader("Cache-Control", "no-store") }
    }

    private fun setCookie(response: Response, name: String, value: String, maxAgeSec: Int) {
        // NanoHTTPD keeps one value per header name, so only one cookie per response
        response.addHeader(
            "Set-Cookie",
            "$name=$value; Max-Age=$maxAgeSec; Path=/; HttpOnly; Secure; SameSite=Strict"
        )
    }

    private fun login(request: Request): Response {
        val password = request.body?.opt("password") as? String
        val role = when (request.body?.opt("role")) {
            "guest" -> Role.GUEST
            "admin" -> Role.ADMIN
            else -> null
        }
        if (password == null || role == null) {
            return error(Response.Status.BAD_REQUEST, "password and role are required")
        }
        val session = request.session
        val ip = session.remoteIpAddress
        synchronized(Auth.loginLock) {
            Auth.loginAllowed(ip)?.let { return throttled(it) }
            if (!Auth.checkPassword(password)) {
                Auth.loginFailed(ip)
                return error(Response.Status.UNAUTHORIZED, "Wrong password")
            }
            Auth.loginSucceeded(ip)
            if (role == Role.GUEST) {
                // the same tablet logging in again shouldn't be listed twice
                cookieToken(session, GUEST_COOKIE)?.let { Auth.revoke(it.id) }
            }
            val (raw, _) = Auth.issue(role, session.headers["user-agent"] ?: "")
            return noContent().also {
                if (role == Role.ADMIN) {
                    setCookie(it, ADMIN_COOKIE, raw, Auth.ADMIN_TTL_SEC)
                } else {
                    setCookie(it, GUEST_COOKIE, raw, GUEST_MAX_AGE_SEC)
                }
            }
        }
    }

    private fun throttled(retryAfterSec: Long) = json(
        JSONObject().put("error", "Too many tries").put("retryAfterSec", retryAfterSec),
        Response.Status.TOO_MANY_REQUESTS
    )

    private fun logout(request: Request): Response {
        Auth.revoke(request.auth!!.id)
        return noContent().also { setCookie(it, ADMIN_COOKIE, "", 0) }
    }

    private fun listTokens(caller: Token): Response {
        val array = JSONArray()
        for (t in Auth.list()) {
            array.put(
                JSONObject()
                    .put("id", t.id)
                    .put("role", t.role.name.lowercase())
                    .put("createdAt", t.createdAt)
                    .put("lastSeen", t.lastSeen)
                    .put("expiresAt", t.expiresAt ?: JSONObject.NULL)
                    .put("label", t.label)
                    .put("current", t.id == caller.id)
            )
        }
        return json(JSONObject().put("tokens", array).put("certFingerprint", TlsCert.fingerprint()))
    }

    private fun changePassword(request: Request): Response {
        val current = request.body?.opt("current") as? String
        val new = request.body?.opt("new") as? String
        if (current == null || new == null) {
            return error(Response.Status.BAD_REQUEST, "current and new are required")
        }
        if (new.length < Auth.MIN_PASSWORD_LENGTH) {
            return error(
                Response.Status.BAD_REQUEST,
                "The new password needs at least ${Auth.MIN_PASSWORD_LENGTH} characters"
            )
        }
        val revokeGuests = request.body.optBoolean("revokeGuests")
        val ip = request.session.remoteIpAddress
        synchronized(Auth.loginLock) {
            Auth.loginAllowed(ip)?.let { return throttled(it) }
            if (!Auth.changePassword(current, new, revokeGuests)) {
                Auth.loginFailed(ip)
                return error(Response.Status.UNAUTHORIZED, "Wrong password")
            }
            Auth.loginSucceeded(ip)
        }
        return noContent()
    }

    private fun configurePickup(request: Request): Response {
        val body = request.body
        val origin = body?.opt("origin") as? String
            ?: return error(Response.Status.BAD_REQUEST, "Choose a delivery mode")
        val mode = body.optString("mode")
        if (!((mode == "drive" && origin.isEmpty()) || (mode == "pickup" && origin.isNotBlank()))) {
            return error(Response.Status.BAD_REQUEST, "Choose a delivery mode and check the site address")
        }
        val settings = try {
            val normalized = origin.trim().removeSuffix("/")
            require(mode == "drive" || normalized.isNotEmpty())
            PickupSettings(normalized, body.optInt("days"))
        } catch (_: IllegalArgumentException) {
            return error(Response.Status.BAD_REQUEST, "Enter an HTTPS origin and 1 to 30 days")
        }
        if (!settings.store(context)) {
            return error(Response.Status.INTERNAL_ERROR, "Could not save pickup settings")
        }
        return json(settings.json())
    }

    private fun connectDrive(request: Request): Response = drive {
        Drive.connect(
            request.body?.optString("clientId") ?: "",
            request.body?.optString("clientSecret") ?: "",
        )
    }

    /** Runs a Drive action and answers with the resulting state. */
    private fun drive(action: () -> Unit): Response = try {
        action()
        json(Drive.toJson())
    } catch (e: DriveException) {
        // not 401, which the admin page takes to mean it's logged out
        error(Response.Status.CONFLICT, e.message ?: "Google Drive failed")
    }

    private fun mirrorInfo() = json(
        JSONObject().put("enabled", PreviewMirror.enabled).put("frameReadable", PreviewMirror.frameReadable)
    )

    private fun filtersInfo() = json(JSONObject().put("enabled", PhotoFilters.enabled))

    private fun overlayInfo(): Response {
        val info = PhotoFrame.current(context)?.let { PhotoFrame.info(context, it) }
        return json(JSONObject().put("frame", info?.toJson() ?: JSONObject.NULL))
    }

    private fun uploadOverlay(request: Request): Response {
        val length = request.session.headers["content-length"]?.toLongOrNull() ?: 0
        if (length <= 0) return error(Response.Status.BAD_REQUEST, "Choose an image")
        if (length > PhotoFrame.MAX_UPLOAD_BYTES) {
            return error(
                Response.Status.PAYLOAD_TOO_LARGE,
                "The file is too large: ${PhotoFrame.MAX_UPLOAD_BYTES / 1024 / 1024} MB at most"
            )
        }
        val bytes = ByteArray(length.toInt())
        DataInputStream(request.session.inputStream).readFully(bytes)
        return try {
            PhotoFrame.set(context, bytes, PhotoboothSession.frameName())
            overlayInfo()
        } catch (e: IllegalArgumentException) {
            error(Response.Status.BAD_REQUEST, e.message ?: "That image can't be used")
        }
    }

    /** A name is never reused, so it can be cached for good. */
    private fun overlay(name: String): Response {
        val file = PhotoFrame.file(context, name)
        if (!file.isFile || file.length() == 0L) return notFound()
        // the type only has to be an image: browsers look at the content
        return image(
            newFixedLengthResponse(Response.Status.OK, "image/png", file.inputStream(), file.length())
        )
    }

    /** The frame the next photo gets, for the previews. */
    private fun frameJson(): Any = PhotoboothSession.frameName()
        ?.let { PhotoFrame.info(context, it) }?.toJson() ?: JSONObject.NULL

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

    /** The viewfinder's heartbeat, answered with what it needs to draw. */
    private fun viewfinderPoll(): Response {
        Viewfinder.seen()
        return json(
            JSONObject()
                .put("viewer", FrameBus.currentViewerId ?: JSONObject.NULL)
                .put("width", FrameBus.latestFrame?.width ?: JSONObject.NULL)
                .put("height", FrameBus.latestFrame?.height ?: JSONObject.NULL)
                .put("countdownMs", Viewfinder.countdownMs() ?: JSONObject.NULL)
                .put("shots", RemoteCapture.shots)
                .put("holdStill", RemoteCapture.holdStill)
                .put("gallery", Viewfinder.gallery() ?: JSONObject.NULL)
                .put("revision", PhotoboothSession.revision)
                .put("frame", frameJson())
                .put("mirrored", PreviewMirror.enabled)
                .put("frameMirrored", PreviewMirror.frameMirrored)
                .put("cameraInForeground", PhotoboothService.cameraInForeground)
                .put("unavailableReason", PhotoboothPreview.unavailableReason ?: JSONObject.NULL)
        )
    }

    /** Polled by the controller while its capture request is waiting. */
    private fun captureProgress(): Response = json(JSONObject().put("shots", RemoteCapture.shots))

    private fun capture(): Response = try {
        Viewfinder.cancelCountdown()
        val p = RemoteCapture.capture()
        json(JSONObject().put("photo", JSONObject().put("id", p.id).put("takenAt", p.takenAt)))
    } catch (e: CaptureFailure) {
        error(statusFor(e.httpStatus), e.message ?: "Capture failed")
    }

    private fun endSession(): Response = try {
        json(RemoteCapture.endSession())
    } catch (e: CaptureFailure) {
        error(statusFor(e.httpStatus), e.message ?: "Could not end the session")
    }

    private fun nextSession(): Response =
        if (PhotoboothSession.state() == PhotoboothSession.ENDING) {
            error(Response.Status.CONFLICT, "Still uploading")
        } else {
            json(PhotoboothSession.next())
        }

    /** Only ever encodes the current session's link, never anything from the request. */
    private fun shareQr(sessionId: String?): Response {
        val url = PhotoboothSession.shareUrl(sessionId) ?: return notFound()
        return newFixedLengthResponse(Response.Status.OK, "image/svg+xml", QrSvg.of(url))
            .apply { addHeader("Cache-Control", "no-store") }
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

    private fun photo(id: String): Response = withPhoto(id) { image(fullImage(it)) }

    private fun thumbnail(id: String): Response = withPhoto(id) { image(thumbImage(it)) }

    private fun fullImage(photo: SessionPhoto): Response {
        val (stream, length) = SessionPhotos.open(context, photo)
        return if (length >= 0) {
            newFixedLengthResponse(Response.Status.OK, "image/jpeg", stream, length)
        } else {
            newChunkedResponse(Response.Status.OK, "image/jpeg", stream)
        }
    }

    private fun thumbImage(photo: SessionPhoto): Response {
        val jpeg = SessionPhotos.thumbnail(context, photo)
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", jpeg.inputStream(), jpeg.size.toLong())
    }

    // ---- the host's gallery: every session, not only the current one ----

    private fun allPhotos(): Response {
        val current = PhotoboothSession.currentId()
        val active = PhotoboothSession.isActive()
        val groups = JSONArray()
        for (g in SessionHistory.groups()) {
            val photos = JSONArray()
            for (p in g.photos) photos.put(
                JSONObject().put("id", p.id).put("takenAt", p.takenAt).put("inShow", Slideshow.includes(p.id))
            )
            val o = JSONObject().put("id", g.id).put("startedAt", g.startedAt).put("photos", photos)
                .put("current", active && g.id == current)
            UploadQueue.guestLink(g.id)?.let { (url, expiresAt) -> o.put("url", url).putOpt("expiresAt", expiresAt) }
            groups.put(o)
        }
        return json(JSONObject().put("groups", groups).put("mode", Slideshow.mode))
    }

    /** Opens a page of the booth on another device: the host's, or the booth itself. */
    private fun addressQr(path: String): Response {
        val url = NetworkInfo.serverUrl(listeningPort) ?: return notFound()
        return newFixedLengthResponse(Response.Status.OK, "image/svg+xml", QrSvg.of(url + path))
            .apply { addHeader("Cache-Control", "no-store") }
    }

    private fun groupQr(sessionId: String): Response {
        val url = UploadQueue.guestLink(sessionId)?.first ?: return notFound()
        return newFixedLengthResponse(Response.Status.OK, "image/svg+xml", QrSvg.of(url))
            .apply { addHeader("Cache-Control", "no-store") }
    }

    private fun chooseForSlideshow(request: Request): Response {
        val ids = request.body?.optJSONArray("ids")
        val show = request.body?.opt("show") as? Boolean
        if (ids == null || show == null) return error(Response.Status.BAD_REQUEST, "ids and show are required")
        val valid = (0 until ids.length()).map { ids.optString(it) }.filter { PhotoboothSession.PHOTO_ID_REGEX.matches(it) }
        Slideshow.setShown(valid, show)
        return noContent()
    }

    /** Guests can only ask for what the slideshow shows anyway. */
    private fun slide(id: String): Response {
        if (Slideshow.photos().none { it.id == id }) return notFound()
        return pastPhoto(id) {
            val jpeg = SessionPhotos.scaled(context, it, SLIDE_SIZE)
            newFixedLengthResponse(Response.Status.OK, "image/jpeg", jpeg.inputStream(), jpeg.size.toLong())
        }
    }

    /** Not kept by the tablet's browser, since guests use it too. */
    private fun pastPhoto(id: String, block: (SessionPhoto) -> Response): Response {
        val photo = SessionHistory.find(id) ?: return notFound()
        return try {
            block(photo).apply { addHeader("Cache-Control", "no-store") }
        } catch (e: IOException) { // deleted from the phone
            notFound()
        } catch (e: SecurityException) { // the same, for photos of an earlier install
            notFound()
        }
    }

    private fun deletePhoto(id: String): Response = withPhoto(id) { photo ->
        if (!PhotoboothSession.isActive()) {
            return@withPhoto error(Response.Status.CONFLICT, "This session has ended")
        }
        val sessionId = PhotoboothSession.currentId()
        try {
            SessionPhotos.delete(context, photo)
            UploadQueue.enqueueDelete(sessionId, photo.id)
            noContent()
        } catch (e: SecurityException) {
            Log.w(TAG, "Not allowed to delete ${photo.id}", e)
            error(
                Response.Status.CONFLICT,
                "Can't delete this photo from here. Delete it in the phone's gallery."
            )
        }
    }

    private fun withPhoto(id: String, block: (SessionPhoto) -> Response): Response {
        if (!PhotoboothSession.PHOTO_ID_REGEX.matches(id)) return notFound()
        val photo = PhotoboothSession.find(id) ?: return notFound()
        return try {
            block(photo)
        } catch (e: FileNotFoundException) {
            // deleted outside the app, so drop it from the strip too
            val sessionId = PhotoboothSession.currentId()
            PhotoboothSession.remove(id)
            UploadQueue.enqueueDelete(sessionId, id)
            notFound()
        }
    }

    // an id never changes content
    private fun image(response: Response) =
        response.apply { addHeader("Cache-Control", "private, max-age=86400") }

    // not a text type, or NanoHTTPD would gzip a body onto the 204
    private fun noContent() = newFixedLengthResponse(
        Response.Status.NO_CONTENT, "application/octet-stream", ByteArray(0).inputStream(), 0
    )

    private fun asset(path: String, mime: String): Response {
        val bytes = context.assets.open(path).use { it.readBytes() }
        return newFixedLengthResponse(Response.Status.OK, mime, bytes.inputStream(), bytes.size.toLong())
    }

    /** The picker's example of what a filter does. */
    private fun filterPicture(id: String): Response =
        if (PhotoFilters.byId(id) == null) notFound() else asset("web/filters/$id.webp", "image/webp")

    private fun font(name: String): Response = asset("web/fonts/$name.woff2", "font/woff2")
        .apply { addHeader("Cache-Control", "public, max-age=31536000") }

    private fun stream(request: Request): Response {
        val session = request.session
        val authId = request.auth!!.id
        // validated because it's echoed back in /api/status
        val id = session.parameters["viewer"]?.firstOrNull()
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
            ?: "anonymous"
        val token = FrameBus.connect(id, authId) // ends any previous viewer
        // revoked between the auth check and connect()
        if (!Auth.exists(authId)) FrameBus.disconnectAuth(authId)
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

    private fun status(role: Role): Response {
        if (role == Role.GUEST) PhotoboothSetup.tabletSeen() // the host's pages ask too
        val bm = context.getSystemService(BatteryManager::class.java)
        val json = JSONObject().apply {
            put("app", "Photobooth")
            put("role", role.name.lowercase())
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
                put("mirrored", PreviewMirror.enabled)
                put("frameMirrored", PreviewMirror.frameMirrored)
                put("unavailableReason", PhotoboothPreview.unavailableReason ?: JSONObject.NULL)
            })
            put("batteryTempC", batteryTempC() ?: JSONObject.NULL)
            put("session", PhotoboothSession.summaryJson())
            put("upload", UploadQueue.statusJson())
            put("driveConnected", Drive.isConnected())
            put("driveProblem", Drive.problem() ?: JSONObject.NULL)
            put("driveChecked", Drive.isChecked())
            put("tabletConnected", PhotoboothSetup.tabletConnected)
            put("headline", Headline.text)
            put("slideshow", Slideshow.enabled)
            put("kiosk", Kiosk.on)
            if (role == Role.ADMIN) put("certStart", TlsCert.fingerprint().take(11))
            put("build", BuildConfig.BOOTH_VERSION)
            put("capturing", RemoteCapture.inFlight)
            put("viewfinder", Viewfinder.present)
            put("frame", frameJson())
            put("filter", PhotoFilters.current.id)
            put("filters", PhotoFilters.listJson())
        }
        return json(json)
    }
}
