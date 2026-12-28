package app.grapheneos.camera.photobooth

import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A point in image pixels, y down. */
data class Pt(val x: Float, val y: Float) {
    operator fun plus(o: Pt) = Pt(x + o.x, y + o.y)
    operator fun minus(o: Pt) = Pt(x - o.x, y - o.y)
    operator fun times(k: Float) = Pt(x * k, y * k)
    val length get() = hypot(x, y)
}

/**
 * The few landmarks the props need, in [points]. Left and right are the image's, not the person's.
 * [grown] is how much of its full size the prop has, for a face that was only just found.
 */
class Face(val points: List<Pt>, val seenMs: Long = 0, val grown: Float = 1f) {
    val top get() = points[0]
    val chin get() = points[1]
    val left get() = points[2]
    val right get() = points[3]
    val nose get() = points[4]
    val leftEye get() = points[5]
    val rightEye get() = points[6]
    val mouth get() = points[7]

    val center = (top + chin) * 0.5f
    val eyes = (leftEye + rightEye) * 0.5f

    /** Face width. A turned head looks narrower, so the height counts too. */
    val size = max((right - left).length, (top - chin).length * 0.78f)

    /** Unit vector from the chin to the forehead. */
    val up = (top - chin) * (1f / max(1f, (top - chin).length))

    /** Clockwise tilt of the head in degrees. */
    val tilt = Math.toDegrees(atan2(up.x.toDouble(), -up.y.toDouble())).toFloat()

    fun isSameAs(o: Face) = (center - o.center).length < 0.5f * max(size, o.size)

    /** Moves from [old] to this face: slow for jitter, at once for a real movement. */
    fun smoothedFrom(old: Face): Face {
        val move = (center - old.center).length / max(1f, size)
        val k = (0.4f + move * 6f).coerceAtMost(1f)
        return Face(points.zip(old.points) { n, o -> o + (n - o) * k }, seenMs, grown)
    }

    fun scaled(k: Float) = Face(points.map { it * k }, seenMs, grown)
    fun movedBy(d: Pt) = Face(points.map { it + d }, seenMs, grown)
    fun grownTo(k: Float) = Face(points, seenMs, k)
}

class Region(val x: Int, val y: Int, val w: Int, val h: Int)

/** Where to draw a picture: its (ax, ay) spot lands on [anchor], and it's turned by [degrees]. */
class Placement(
    val anchor: Pt, val ax: Float, val ay: Float, val width: Float, val height: Float, val degrees: Float,
) {
    fun scaled(k: Float) = if (k == 1f) this else Placement(anchor, ax, ay, width * k, height * k, degrees)
}

/** Magnifies (k > 0) or shrinks (k < 0) a round patch. Nothing moves at its edge. Folds above k = 1.2. */
class Bulge(val center: Pt, val radius: Float, val k: Float) {
    /** How far the picture at [p] moves. */
    fun shift(p: Pt): Pt {
        val d = p - center
        val q = 1f - (d.x * d.x + d.y * d.y) / (radius * radius)
        return if (q <= 0f) Pt(0f, 0f) else d * (k * q * q)
    }
}

object FaceGeometry {
    const val HAT_ASPECT = 400f / 500f

    /**
     * The face detector shrinks what it gets to a small square, so faces at the back of a group get
     * lost. Overlapping tiles show it those faces bigger. The whole image comes last.
     */
    fun searchRegions(w: Int, h: Int): List<Region> {
        val side = (min(w, h) * 0.6f).roundToInt()
        fun starts(length: Int): List<Int> {
            val n = max(2, Math.ceil((length - side) / (side * 0.65)).toInt() + 1)
            return List(n) { ((length - side) * it / (n - 1f)).roundToInt() }
        }
        return starts(h).flatMap { y -> starts(w).map { x -> Region(x, y, side, side) } } + Region(0, 0, w, h)
    }

    /** A box around the known faces, with room for them to move. */
    fun regionAround(faces: List<Face>, w: Int, h: Int): Region {
        val pad = faces.maxOf { it.size } * 0.9f
        val all = faces.flatMap { it.points }
        val x0 = (all.minOf { it.x } - pad).toInt().coerceIn(0, w - 1)
        val y0 = (all.minOf { it.y } - pad).toInt().coerceIn(0, h - 1)
        val x1 = (all.maxOf { it.x } + pad).toInt().coerceIn(x0 + 1, w)
        val y1 = (all.maxOf { it.y } + pad).toInt().coerceIn(y0 + 1, h)
        return Region(x0, y0, x1 - x0, y1 - y0)
    }

    /** False if the edge of the region cuts through the face, unless that's the edge of the image. */
    fun isWhole(f: Face, r: Region, w: Int, h: Int) = f.points.all {
        (r.x == 0 || it.x > r.x + 2) && (r.x + r.w >= w || it.x < r.x + r.w - 2) &&
            (r.y == 0 || it.y > r.y + 2) && (r.y + r.h >= h || it.y < r.y + r.h - 2)
    }

    fun withoutDuplicates(faces: List<Face>): List<Face> =
        faces.fold(emptyList()) { kept, f -> if (kept.any { it.isSameAs(f) }) kept else kept + f }

    /** [faces] without the jitter, going by where they were drawn a frame ago. */
    fun steady(faces: List<Face>, drawn: List<Face>): List<Face> =
        faces.map { f -> drawn.find { it.isSameAs(f) }?.let(f::smoothedFrom) ?: f }

    fun hat(f: Face): Placement {
        val width = f.size * 0.85f
        return Placement(f.top + f.up * (f.size * 0.2f), 0.5f, 0.93f, width, width / HAT_ASPECT, f.tilt + 7f)
    }

    /** On the hair, just above the forehead. The numbers are where the picture's own forehead is. */
    fun flowers(f: Face) = crown(f, 1.65f, 1200f / 560f, 0.6f, 0.12f)
    fun tiara(f: Face) = crown(f, 1.45f, 1000f / 520f, 0.82f, 0.17f)
    fun rings(f: Face) = crown(f, 1.65f, 1100f / 640f, 0.8f, 0.18f)
    fun veil(f: Face) = crown(f, 3.4f, 1400f / 1500f, 0.115f, 0.18f)
    fun butterflies(f: Face) = crown(f, 2.4f, 1200f / 900f, 0.42f, 0.15f)

    /** [width] and [above] are in face sizes; [ay] is the spot that goes [above] the forehead. */
    private fun crown(f: Face, width: Float, aspect: Float, ay: Float, above: Float) = Placement(
        f.top + f.up * (f.size * above), 0.5f, ay, f.size * width, f.size * width / aspect, f.tilt,
    )

    /** Around the head, with the cheeks blushing. The picture's middle is the middle of the face. */
    fun hearts(f: Face) = Placement(f.center, 0.5f, 0.5f, f.size * 2.4f, f.size * 2.4f, f.tilt)

    fun heartGlasses(f: Face): Placement {
        // on a turned head the eyes look closer together
        val width = max((f.rightEye - f.leftEye).length, f.size * 0.36f) / 0.42f
        return Placement(f.eyes, 0.5f, 0.5f, width, width * 0.42f, f.tilt)
    }

    /** Glasses over the eyes and a moustache above the mouth, stretched to fit both. */
    fun disguise(f: Face): Placement {
        val eyesToMouth = (f.eyes - f.mouth).let { it.x * f.up.x + it.y * f.up.y }.coerceAtLeast(f.size * 0.2f)
        // on a turned head the eyes look closer together
        val between = max((f.rightEye - f.leftEye).length, f.size * 0.36f)
        return Placement(f.eyes, 0.5f, 130f / 420f, between / 0.4f, eyesToMouth * 0.93f * 420f / 215f, f.tilt)
    }

    fun bulges(f: Face, prop: Prop): List<Bulge> {
        val s = f.size
        return when (prop) {
            Prop.DISGUISE -> listOf(Bulge(f.nose, s * 0.27f, 1f))
            Prop.BIG_MOUTH -> listOf(Bulge(f.mouth, s * 0.62f, 1.1f))
            Prop.BUG_EYES -> {
                // the circles must not overlap, or the nose bridge folds
                val r = max((f.rightEye - f.leftEye).length * 0.54f, s * 0.2f)
                listOf(Bulge(f.leftEye, r, 1.1f), Bulge(f.rightEye, r, 1.1f))
            }
            else -> emptyList()
        }
    }
}
