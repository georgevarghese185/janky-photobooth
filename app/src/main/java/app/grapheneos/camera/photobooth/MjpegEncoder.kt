package app.grapheneos.camera.photobooth

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/** YUV_420_888 to JPEG. Not thread-safe: it reuses its buffers. */
class MjpegEncoder(private val quality: Int = QUALITY) {
    companion object {
        const val QUALITY = 80
    }

    private var nv21 = ByteArray(0)
    private val out = ByteArrayOutputStream(256 * 1024)

    private val liveFilter = LiveFilter()

    fun encode(image: ImageProxy, filter: PhotoFilter = PhotoFilters.NONE): ByteArray {
        val w = image.width
        val h = image.height
        val needed = w * h * 3 / 2
        if (nv21.size != needed) nv21 = ByteArray(needed)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        // Y: copy row by row (rowStride may be > width)
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        var pos = 0
        for (row in 0 until h) {
            yBuf.position(row * yRowStride)
            yBuf.get(nv21, pos, w)
            pos += w
        }

        // VU interleaved (NV21 order is V then U)
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vPixStride = vPlane.pixelStride
        for (row in 0 until h / 2) {
            for (col in 0 until w / 2) {
                nv21[pos++] = vBuf.get(row * vRowStride + col * vPixStride)
                nv21[pos++] = uBuf.get(row * uRowStride + col * uPixStride)
            }
        }

        liveFilter.apply(nv21, w, h, filter)

        out.reset()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)
        return out.toByteArray()
    }
}
