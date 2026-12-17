package app.grapheneos.camera.photobooth

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** A QR code as a small SVG, with one path for all the dark modules. */
object QrSvg {
    fun of(text: String): String {
        val m = QRCodeWriter().encode(
            text, BarcodeFormat.QR_CODE, 0, 0, // 0 = one unit per module
            mapOf(
                EncodeHintType.MARGIN to 2,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            ),
        )
        val path = StringBuilder()
        for (y in 0 until m.height) {
            for (x in 0 until m.width) {
                if (m[x, y]) path.append("M$x ${y}h1v1h-1z")
            }
        }
        return """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${m.width} ${m.height}" """ +
            """shape-rendering="crispEdges"><rect width="100%" height="100%" fill="#fff"/>""" +
            """<path d="$path" fill="#000"/></svg>"""
    }
}
