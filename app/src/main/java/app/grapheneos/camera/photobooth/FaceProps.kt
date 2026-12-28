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
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Something pretty or funny done to every face. */
enum class Prop {
    FLOWERS, RINGS, VEIL, TIARA, BUTTERFLIES, HEARTS, HEART_GLASSES,
    PARTY_HAT, DISGUISE, BIG_MOUTH, BUG_EYES,
}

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
    fun find(image: Bitmap, regions: List<Region>, takenMs: Long = SystemClock.elapsedRealtime()): List<Face> {
        val finder = landmarker ?: create().also { landmarker = it }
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
                    takenMs,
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

    private val sprites = HashMap<String, Sprite>()

    private val PICTURES = mapOf(
        Prop.FLOWERS to "flowers.webp",
        Prop.RINGS to "rings.webp",
        Prop.VEIL to "veil.webp",
        Prop.TIARA to "tiara.webp",
        Prop.BUTTERFLIES to "butterflies.webp",
        Prop.HEARTS to "hearts.webp",
        Prop.HEART_GLASSES to "heartglasses.webp",
        Prop.PARTY_HAT to "hat.png",
        Prop.DISGUISE to "disguise.png",
    )

    /** The preview and the saved photo come from different threads. */
    private fun sprite(name: String) = synchronized(sprites) { sprites.getOrPut(name) { Sprite("faces/$name") } }

    /** The faces the live picture had last, and the size of that picture. */
    private class Seen(val faces: List<Face>, val width: Int, val height: Int, val atMs: Long)

    @Volatile
    private var seen: Seen? = null

    /** Loads the picture for [prop], which would hold up the first frame that needs it. */
    fun prepare(prop: Prop) {
        PICTURES[prop]?.let { sprite(it) }
    }

    fun remember(faces: List<Face>, width: Int, height: Int) {
        seen = Seen(faces, width, height, SystemClock.elapsedRealtime())
    }

    /** The live picture's faces are still a good hint for this long. */
    private const val HINT_MS = 4000L

    /**
     * Looking everywhere takes many searches. The live picture just did that, so look around where it
     * had faces, and everywhere only if that doesn't find them all again.
     */
    private fun findIn(copy: Bitmap): List<Face> {
        val hint = seen?.takeIf {
            it.faces.isNotEmpty() && SystemClock.elapsedRealtime() - it.atMs < HINT_MS &&
                abs(it.width / it.height.toFloat() - copy.width / copy.height.toFloat()) < 0.02f
        }
        if (hint != null) {
            val near = hint.faces.map { it.scaled(copy.width / hint.width.toFloat()) }
            val found = FaceFinder.find(copy, listOf(FaceGeometry.regionAround(near, copy.width, copy.height)))
            if (found.size >= near.size) return found
        }
        return FaceFinder.find(copy, FaceGeometry.searchRegions(copy.width, copy.height))
    }

    /** The warps move a grid of this many cells each way. */
    private const val MESH = 36

    /** Draws [prop] on every face in a full-size photo. [photo] must be mutable. */
    fun apply(photo: Bitmap, prop: Prop) {
        val scale = SEARCH_SIZE / max(photo.width, photo.height).toFloat()
        val copy = if (scale >= 1f) photo else Bitmap.createScaledBitmap(
            photo, (photo.width * scale).roundToInt(), (photo.height * scale).roundToInt(), true
        )
        val faces = findIn(copy)
        val up = photo.width / copy.width.toFloat()
        if (copy !== photo) copy.recycle()
        draw(photo, prop, faces.map { it.scaled(up) })
    }

    /** Far faces first, so the people in front cover them. */
    fun draw(image: Bitmap, prop: Prop, faces: List<Face>) {
        val canvas = Canvas(image)
        for (face in faces.sortedBy { it.size }) {
            warp(image, canvas, FaceGeometry.bulges(face, prop).map { Bulge(it.center, it.radius, it.k * face.grown) })
            val picture = PICTURES[prop]?.let { sprite(it) } ?: continue
            when (prop) {
                Prop.FLOWERS -> draw(canvas, picture, FaceGeometry.flowers(face).scaled(face.grown))
                Prop.RINGS -> draw(canvas, picture, FaceGeometry.rings(face).scaled(face.grown))
                Prop.VEIL -> draw(canvas, picture, FaceGeometry.veil(face).scaled(face.grown))
                Prop.TIARA -> draw(canvas, picture, FaceGeometry.tiara(face).scaled(face.grown))
                Prop.BUTTERFLIES -> draw(canvas, picture, FaceGeometry.butterflies(face).scaled(face.grown))
                Prop.HEARTS -> draw(canvas, picture, FaceGeometry.hearts(face).scaled(face.grown))
                Prop.HEART_GLASSES -> draw(canvas, picture, FaceGeometry.heartGlasses(face).scaled(face.grown))
                Prop.PARTY_HAT -> draw(canvas, picture, FaceGeometry.hat(face).scaled(face.grown))
                Prop.DISGUISE -> draw(canvas, picture, FaceGeometry.disguise(face).scaled(face.grown))
                Prop.BIG_MOUTH, Prop.BUG_EYES -> {}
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

/**
 * Draws a [Prop] on preview frames. Only used on the analyzer thread. The faces are found on another
 * one, so the picture never waits for them: the prop shows up when they're found.
 */
class LiveProps {
    private val searcher = Executors.newSingleThreadExecutor { Thread(it, "face-search") }
    private val tracker = FaceTracker()
    private var drawn = emptyList<Face>()
    private var colored: Bitmap? = null
    private val out = ByteArrayOutputStream(256 * 1024)

    // the searcher's picture: only touched here while it isn't searching
    private var copy: Bitmap? = null
    private var searchedMs = 0L

    @Volatile private var searching = false
    @Volatile private var failure: Throwable? = null

    /** [frame] must be mutable. Returns it as a JPEG with the filter's colours and its [prop]. */
    fun encode(frame: Bitmap, filter: PhotoFilter, prop: Prop, quality: Int): ByteArray {
        failure?.let { throw it }
        val now = SystemClock.elapsedRealtime()
        if (!searching && now - searchedMs >= SEARCH_EVERY_MS) search(frame, prop, now)

        drawn = FaceGeometry.steady(tracker.at(now), drawn)
        // until everything has been searched, the photo had better look for itself
        FaceProps.remember(if (tracker.sawEverything) drawn else emptyList(), frame.width, frame.height)
        val image = if (filter.rgb === PhotoFilters.NONE.rgb) frame else {
            val target = colored?.takeIf { it.width == frame.width && it.height == frame.height }
                ?: Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also { colored = it }
            target.also { FilterRender.recolor(frame, filter.rgb, it) }
        }
        FaceProps.draw(image, prop, drawn)
        out.reset()
        image.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    private fun search(frame: Bitmap, prop: Prop, now: Long) {
        // the phone was turned, or no face filter was on for a while
        if (copy?.width != frame.width || copy?.height != frame.height || now - searchedMs > FORGET_MS) {
            tracker.reset()
            drawn = emptyList()
        }
        val picture = copy?.takeIf { it.width == frame.width && it.height == frame.height }
            ?: Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also { copy = it }
        Canvas(picture).drawBitmap(frame, 0f, 0f, null)
        searchedMs = now
        searching = true
        searcher.execute {
            try {
                FaceProps.prepare(prop)
                val regions = tracker.regions(picture.width, picture.height)
                tracker.update(FaceFinder.find(picture, regions, now), now)
            } catch (e: Throwable) { // a missing native library is an Error
                failure = e
            } finally {
                searching = false
            }
        }
    }

    private companion object {
        const val SEARCH_EVERY_MS = 60L // leaves the phone some room to breathe
        const val FORGET_MS = 3000L
    }
}
