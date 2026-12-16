package app.grapheneos.camera.photobooth

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream

/** The frame shown when there's no camera image: a reason as text on dark grey. */
object Placeholder {
    private const val WIDTH = 960
    private const val HEIGHT = 720

    private var cachedReason: String? = null
    private var cached: ByteArray? = null

    @Synchronized
    fun jpeg(reason: String?): ByteArray {
        cached?.let { if (cachedReason == reason) return it }

        val text = reason ?: "Waiting for camera…"
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.DKGRAY)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 40f
            textAlign = Paint.Align.CENTER
        }
        // shrink long reasons to fit on one line
        val maxWidth = WIDTH - 40f
        val width = paint.measureText(text)
        if (width > maxWidth) paint.textSize *= maxWidth / width
        canvas.drawText(text, WIDTH / 2f, HEIGHT / 2f, paint)

        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        bitmap.recycle()

        return out.toByteArray().also {
            cached = it
            cachedReason = reason
        }
    }
}
