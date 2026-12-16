package app.grapheneos.camera.photobooth

import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/** The multipart/x-mixed-replace body for one /stream connection. */
class MjpegInputStream(private val token: Long) : InputStream() {
    private val closed = AtomicBoolean(false)
    private var part = ByteArray(0)
    private var pos = 0
    private var lastSeq = 0L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed.get()) return -1
        if (pos >= part.size) {
            if (!nextPart()) return -1 // taken over by a newer viewer
        }
        val n = minOf(len, part.size - pos)
        System.arraycopy(part, pos, b, off, n)
        pos += n
        return n
    }

    /** Builds the next part. Returns false if this stream was taken over and must end. */
    private fun nextPart(): Boolean {
        if (closed.get() || !FrameBus.isCurrent(token)) return false
        val frame = FrameBus.awaitNewer(lastSeq, 2000, token)
        if (frame == null && !FrameBus.isCurrent(token)) return false
        // on timeout, resend something so the connection stays alive and a dead socket is noticed
        val jpeg = if (frame != null) {
            lastSeq = frame.seq
            frame.jpeg
        } else {
            FrameBus.latestFrame?.jpeg ?: Placeholder.jpeg(PhotoboothPreview.unavailableReason)
        }
        val header = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)
        part = ByteArray(header.size + jpeg.size + 2).also {
            System.arraycopy(header, 0, it, 0, header.size)
            System.arraycopy(jpeg, 0, it, header.size, jpeg.size)
            it[it.size - 2] = '\r'.code.toByte()
            it[it.size - 1] = '\n'.code.toByte()
        }
        pos = 0
        return true
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) FrameBus.disconnect(token)
    }
}
