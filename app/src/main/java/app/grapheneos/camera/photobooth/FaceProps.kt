package app.grapheneos.camera.photobooth

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** Something funny done to every face. */
enum class Prop { PARTY_HAT, DISGUISE, BIG_HEAD, BIG_MOUTH, BUG_EYES, TINY_FACE }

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
    private val LEFT_EYE = 33 to 133 // its corners
    private val RIGHT_EYE = 362 to 263
    private val LIPS = 13 to 14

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
                fun between(i: Pair<Int, Int>) = (at(i.first) + at(i.second)) * 0.5f
                Face(
                    listOf(
                        at(TOP), at(CHIN), at(LEFT), at(RIGHT), at(NOSE),
                        between(LEFT_EYE), between(RIGHT_EYE), between(LIPS),
                    ),
                    now,
                )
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
    private val disguise by lazy { Sprite("faces/disguise.png") }

    /** The warps move a grid of this many cells each way. */
    private const val MESH = 36

    /** Draws [prop] on every face in a full-size photo. [photo] must be mutable. */
    fun apply(photo: Bitmap, prop: Prop) {
        val scale = SEARCH_SIZE / max(photo.width, photo.height).toFloat()
        val copy = if (scale >= 1f) photo else Bitmap.createScaledBitmap(
            photo, (photo.width * scale).roundToInt(), (photo.height * scale).roundToInt(), true
        )
        val faces = FaceFinder.find(copy, FaceGeometry.searchRegions(copy.width, copy.height))
        val up = photo.width / copy.width.toFloat()
        if (copy !== photo) copy.recycle()
        draw(photo, prop, faces.map { it.scaled(up) })
    }

    /** Far faces first, so the people in front cover them. */
    fun draw(image: Bitmap, prop: Prop, faces: List<Face>) {
        val canvas = Canvas(image)
        for (face in faces.sortedBy { it.size }) {
            warp(image, canvas, FaceGeometry.bulges(face, prop))
            when (prop) {
                Prop.PARTY_HAT -> draw(canvas, hat, FaceGeometry.hat(face))
                Prop.DISGUISE -> draw(canvas, disguise, FaceGeometry.disguise(face))
                else -> {}
            }
        }
    }

    private fun warp(image: Bitmap, canvas: Canvas, bulges: List<Bulge>) {
        if (bulges.isEmpty()) return
        val x0 = bulges.minOf { it.center.x - it.radius }.toInt().coerceIn(0, image.width - 1)
        val y0 = bulges.minOf { it.center.y - it.radius }.toInt().coerceIn(0, image.height - 1)
        val x1 = bulges.maxOf { it.center.x + it.radius }.toInt().coerceIn(0, image.width)
        val y1 = bulges.maxOf { it.center.y + it.radius }.toInt().coerceIn(0, image.height)
        if (x1 - x0 < 2 || y1 - y0 < 2) return

        val part = Bitmap.createBitmap(image, x0, y0, x1 - x0, y1 - y0) // a copy, as image is mutable
        val grid = FloatArray((MESH + 1) * (MESH + 1) * 2)
        var i = 0
        for (row in 0..MESH) for (col in 0..MESH) {
            val p = Pt(x0 + part.width * col / MESH.toFloat(), y0 + part.height * row / MESH.toFloat())
            val moved = bulges.fold(p) { to, bulge -> to + bulge.shift(p) }
            grid[i++] = moved.x
            grid[i++] = moved.y
        }
        canvas.save()
        canvas.clipRect(x0, y0, x1, y1)
        canvas.drawBitmapMesh(part, MESH, MESH, grid, 0, null, 0, Paint(Paint.FILTER_BITMAP_FLAG))
        canvas.restore()
        part.recycle()
    }

    private fun draw(canvas: Canvas, sprite: Sprite, p: Placement) {
        val bitmap = sprite.forWidth(p.width)
        val matrix = Matrix().apply {
            setTranslate(-p.ax * bitmap.width, -p.ay * bitmap.height)
            postScale(p.width / bitmap.width, p.height / bitmap.height)
            postRotate(p.degrees)
            postTranslate(p.anchor.x, p.anchor.y)
        }
        canvas.drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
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
