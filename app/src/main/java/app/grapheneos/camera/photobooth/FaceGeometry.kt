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

/** The few landmarks the props need. Left and right are the image's, not the person's. */
class Face(
    val top: Pt, val chin: Pt, val left: Pt, val right: Pt, val nose: Pt, val leftCheek: Pt, val rightCheek: Pt,
    val seenMs: Long = 0,
) {
    val points get() = listOf(top, chin, left, right, nose, leftCheek, rightCheek)
    val center = (top + chin) * 0.5f

    /** Face width. A turned head looks narrower, so the height counts too. */
    val size = max((right - left).length, (top - chin).length * 0.78f)

    /** Unit vectors along the head. */
    val up = (top - chin) * (1f / max(1f, (top - chin).length))
    val across = Pt(-up.y, up.x)

    /** Clockwise tilt of the head in degrees. */
    val tilt = Math.toDegrees(atan2(up.x.toDouble(), -up.y.toDouble())).toFloat()

    /** Where the nose is between the sides: 0.5 looks at the camera, 0 and 1 are full profile. */
    val turn: Float = run {
        val w = right - left
        val d = nose - left
        val len = w.x * w.x + w.y * w.y
        if (len < 1f) 0.5f else ((d.x * w.x + d.y * w.y) / len).coerceIn(0f, 1f)
    }

    fun isSameAs(o: Face) = (center - o.center).length < 0.5f * max(size, o.size)

    /** Moves from [old] to this face: slow for jitter, at once for a real movement. */
    fun smoothedFrom(old: Face): Face {
        val move = (center - old.center).length / max(1f, size)
        val k = (0.4f + move * 6f).coerceAtMost(1f)
        val p = points.zip(old.points) { n, o -> o + (n - o) * k }
        return Face(p[0], p[1], p[2], p[3], p[4], p[5], p[6], seenMs)
    }
}

class Region(val x: Int, val y: Int, val w: Int, val h: Int)

/** Where to draw a picture: [anchor] is the image point its (ax, ay) spot lands on, turned by [degrees]. */
class Placement(
    val anchor: Pt, val ax: Float, val ay: Float, val width: Float, val height: Float,
    val degrees: Float, val flip: Boolean = false,
)

object FaceGeometry {
    const val HAT_ASPECT = 400f / 500f
    const val EAR_ASPECT = 310f / 500f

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

    /** [found] smoothed against [old], plus old faces that were missed only just now. */
    fun follow(old: List<Face>, found: List<Face>, nowMs: Long, holdMs: Long): List<Face> =
        found.map { f -> old.find { it.isSameAs(f) }?.let(f::smoothedFrom) ?: f } +
            old.filter { o -> nowMs - o.seenMs in 0 until holdMs && found.none { it.isSameAs(o) } }

    fun hat(f: Face): Placement {
        val width = f.size * 0.85f
        return Placement(f.top + f.up * (f.size * 0.2f), 0.5f, 0.93f, width, width / HAT_ASPECT, f.tilt + 7f)
    }

    /** The ear on the far side of a turned head shrinks, then goes. */
    fun ears(f: Face): List<Placement> = listOf(true, false).mapNotNull { isLeft ->
        val room = if (isLeft) f.turn else 1f - f.turn
        val visible = ((room - 0.12f) / 0.23f).coerceIn(0f, 1f)
        if (visible == 0f) return@mapNotNull null
        val height = f.size * 1.0f
        Placement(
            (if (isLeft) f.left else f.right) - f.up * (f.size * 0.04f), 0.1f, 0.55f,
            height * EAR_ASPECT * (0.4f + 0.6f * visible), height, f.tilt, flip = isLeft,
        )
    }
}
