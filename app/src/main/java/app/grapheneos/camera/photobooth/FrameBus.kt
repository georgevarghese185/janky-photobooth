package app.grapheneos.camera.photobooth

import android.os.SystemClock

/** Hands the newest preview JPEG from the analyzer thread to the HTTP stream threads. */
object FrameBus {
    class Frame(val seq: Long, val jpeg: ByteArray, val width: Int, val height: Int, val atMs: Long)

    private val lock = Object()
    private var latest: Frame? = null
    private var nextSeq = 1L

    // the single viewer slot; token 0 means "nobody"
    private var nextToken = 1L
    private var viewerToken = 0L
    private var viewerId: String? = null
    private var viewerAuthId: String? = null

    // fps measurement
    private var fpsWindowStart = SystemClock.elapsedRealtime()
    private var fpsWindowCount = 0

    @Volatile
    var measuredFps = 0.0
        private set

    val hasViewer: Boolean get() = synchronized(lock) { viewerToken != 0L }
    val currentViewerId: String? get() = synchronized(lock) { viewerId }
    val latestFrame: Frame? get() = synchronized(lock) { latest }

    fun isCurrent(token: Long): Boolean = synchronized(lock) { token == viewerToken }

    fun publish(jpeg: ByteArray, width: Int, height: Int) {
        synchronized(lock) {
            latest = Frame(nextSeq++, jpeg, width, height, SystemClock.elapsedRealtime())
            lock.notifyAll()
        }
        val now = SystemClock.elapsedRealtime()
        fpsWindowCount++
        if (now - fpsWindowStart >= 1000) {
            measuredFps = fpsWindowCount * 1000.0 / (now - fpsWindowStart)
            fpsWindowStart = now
            fpsWindowCount = 0
        }
    }

    /**
     * Blocks until a frame newer than [afterSeq] exists, [timeoutMs] passes, or [token] is no
     * longer the current viewer. Returns the newer frame, or null on timeout or takeover
     * (the caller checks [isCurrent] to tell them apart).
     */
    fun awaitNewer(afterSeq: Long, timeoutMs: Long, token: Long): Frame? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        synchronized(lock) {
            while (true) {
                if (token != viewerToken) return null
                val f = latest
                if (f != null && f.seq > afterSeq) return f
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) return null
                lock.wait(left)
            }
        }
    }

    /**
     * Makes [id] the viewer, ending any previous one. [authId] is the login token it connected
     * with. Returns this connection's token.
     */
    fun connect(id: String, authId: String): Long {
        val hadViewer: Boolean
        val token: Long
        synchronized(lock) {
            hadViewer = viewerToken != 0L
            token = nextToken++
            viewerToken = token
            viewerId = id
            viewerAuthId = authId
            lock.notifyAll() // wakes the old stream so it sees it was taken over
        }
        if (!hadViewer) PhotoboothPreview.onViewerChanged()
        return token
    }

    /** Called when a stream closes. Does nothing if that stream was already taken over. */
    fun disconnect(token: Long) {
        synchronized(lock) {
            if (token != viewerToken) return
            freeSlot()
        }
        PhotoboothPreview.onViewerChanged()
    }

    /** Ends the stream if the login token [authId] owns it. */
    fun disconnectAuth(authId: String) {
        synchronized(lock) {
            if (viewerToken == 0L || viewerAuthId != authId) return
            freeSlot()
            lock.notifyAll()
        }
        PhotoboothPreview.onViewerChanged()
    }

    private fun freeSlot() {
        viewerToken = 0L
        viewerId = null
        viewerAuthId = null
    }

    /** Called when the stream use case is unbound, so stale frames aren't served as live. */
    fun clearLatest() {
        synchronized(lock) { latest = null }
        measuredFps = 0.0
    }
}
