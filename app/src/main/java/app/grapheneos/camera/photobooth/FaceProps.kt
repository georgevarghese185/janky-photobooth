package app.grapheneos.camera.photobooth

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** Something funny drawn on every face. */
enum class Prop { PARTY_HAT, BIG_EARS }

/** Finds faces with MediaPipe. Everything runs on the phone. */
@SuppressLint("StaticFieldLeak") // the application context
object FaceFinder {
    private const val MODEL = "face_landmarker.task"
    private const val MAX_FACES = 10
    private const val MIN_SIZE = 14f

    // points of MediaPipe's face mesh
    private const val TOP = 10
    private const val CHIN = 152
    private const val LEFT = 234
    private const val RIGHT = 454
    private const val NOSE = 1
    private const val LEFT_CHEEK = 50
    private const val RIGHT_CHEEK = 280

    private var context: Context? = null
    private var landmarker: FaceLandmarker? = null

    fun init(context: Context) {
        this.context = context.applicationContext
    }

    /** The preview and the saved photo come from different threads, so one at a time. */
    @Synchronized
    fun find(image: Bitmap, regions: List<Region>): List<Face> {
        val finder = landmarker ?: create().also { landmarker = it }
        val now = SystemClock.elapsedRealtime()
        val faces = regions.flatMap { r ->
            val part = Bitmap.createBitmap(image, r.x, r.y, r.w, r.h)
            val result = finder.detect(BitmapImageBuilder(part).build())
            if (part !== image) part.recycle()
            result.faceLandmarks().map { marks ->
                fun at(i: Int) = Pt(r.x + marks[i].x() * r.w, r.y + marks[i].y() * r.h)
                Face(at(TOP), at(CHIN), at(LEFT), at(RIGHT), at(NOSE), at(LEFT_CHEEK), at(RIGHT_CHEEK), now)
            }.filter { it.size >= MIN_SIZE && FaceGeometry.isWhole(it, r, image.width, image.height) }
        }
        return FaceGeometry.withoutDuplicates(faces)
    }

    private fun create() = FaceLandmarker.createFromOptions(
        requireNotNull(context) { "FaceFinder.init wasn't called" },
        FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
            .setRunningMode(RunningMode.IMAGE)
            .setNumFaces(MAX_FACES)
            .build()
    )

    fun asset(name: String): Bitmap = context!!.assets.open(name).use { BitmapFactory.decodeStream(it) }
}

object FaceProps {
    /** Faces are looked for in a copy this long at most. */
    private const val SEARCH_SIZE = 2048

    /** A picture and a small copy, which looks smoother in the preview. */
    private class Sprite(file: String) {
        private val large = FaceFinder.asset(file)
        private val small = Bitmap.createScaledBitmap(large, large.width / 4, large.height / 4, true)
        fun forWidth(w: Float) = if (w < small.width * 1.2f) small else large
    }

    private val hat by lazy { Sprite("faces/hat.png") }
    private val ear by lazy { Sprite("faces/ear.png") }

    /** Draws [prop] on every face in a full-size photo. [photo] must be mutable. */
    fun apply(photo: Bitmap, prop: Prop) {
        val scale = SEARCH_SIZE / max(photo.width, photo.height).toFloat()
        val copy = if (scale >= 1f) photo else Bitmap.createScaledBitmap(
            photo, (photo.width * scale).roundToInt(), (photo.height * scale).roundToInt(), true
        )
        val faces = FaceFinder.find(copy, FaceGeometry.searchRegions(copy.width, copy.height))
        val up = photo.width / copy.width.toFloat()
        if (copy !== photo) copy.recycle()
        draw(photo, prop, faces.map { f ->
            val p = f.points.map { it * up }
            Face(p[0], p[1], p[2], p[3], p[4], p[5], p[6])
        })
    }

    /** Far faces first, so the people in front cover them. */
    fun draw(image: Bitmap, prop: Prop, faces: List<Face>) {
        // read before anything is drawn over the picture
        val work = faces.sortedBy { it.size }.map { it to if (prop == Prop.BIG_EARS) skinColor(image, it) else 0 }
        val canvas = Canvas(image)
        for ((face, skin) in work) when (prop) {
            Prop.PARTY_HAT -> draw(canvas, hat, FaceGeometry.hat(face), null)
            Prop.BIG_EARS -> FaceGeometry.ears(face).forEach { draw(canvas, ear, it, skin) }
        }
    }

    private fun draw(canvas: Canvas, sprite: Sprite, p: Placement, tint: Int?) {
        val bitmap = sprite.forWidth(p.width)
        val matrix = Matrix().apply {
            setTranslate(-p.ax * bitmap.width, -p.ay * bitmap.height)
            postScale((if (p.flip) -1 else 1) * p.width / bitmap.width, p.height / bitmap.height)
            postRotate(p.degrees)
            postTranslate(p.anchor.x, p.anchor.y)
        }
        canvas.drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
            if (tint != null) colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.MULTIPLY)
        })
    }

    /** The average colour of the cheeks, a little lighter because the ear's own shading darkens it. */
    private fun skinColor(image: Bitmap, f: Face): Int {
        var r = 0
        var g = 0
        var b = 0
        var n = 0
        val reach = f.size * 0.04f
        for (cheek in listOf(f.leftCheek, f.rightCheek)) for (dy in -2..2) for (dx in -2..2) {
            val x = (cheek.x + dx * reach / 2).toInt()
            val y = (cheek.y + dy * reach / 2).toInt()
            if (x !in 0 until image.width || y !in 0 until image.height) continue
            val c = image.getPixel(x, y)
            r += Color.red(c)
            g += Color.green(c)
            b += Color.blue(c)
            n++
        }
        if (n == 0) return Color.rgb(224, 172, 140)
        fun lift(sum: Int) = (sum / n * 1.1f).toInt().coerceAtMost(255)
        return Color.rgb(lift(r), lift(g), lift(b))
    }
}

/** Draws a [Prop] on preview frames. Only used on the analyzer thread. */
class LiveProps {
    private var faces = emptyList<Face>()
    private var width = 0
    private var framesSinceSearch = 0
    private val out = ByteArrayOutputStream(256 * 1024)

    /** [frame] must be mutable. Returns it as a JPEG. */
    fun encode(frame: Bitmap, prop: Prop, quality: Int): ByteArray {
        val now = SystemClock.elapsedRealtime()
        if (frame.width != width) { // the phone was turned
            width = frame.width
            faces = emptyList()
        }
        // following known faces is quick; now and then look everywhere for new ones
        val search = faces.isEmpty() || framesSinceSearch >= SEARCH_EVERY
        framesSinceSearch = if (search) 0 else framesSinceSearch + 1
        val regions = if (search) FaceGeometry.searchRegions(frame.width, frame.height)
            else listOf(FaceGeometry.regionAround(faces, frame.width, frame.height))
        faces = FaceGeometry.follow(faces, FaceFinder.find(frame, regions), now, HOLD_MS)
        FaceProps.draw(frame, prop, faces)
        out.reset()
        frame.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    private companion object {
        const val SEARCH_EVERY = 10
        const val HOLD_MS = 400L
    }
}
