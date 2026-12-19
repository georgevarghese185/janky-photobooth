package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * One look, described once and drawn twice: [LiveFilter] for the tablet's preview frames (YUV, on
 * the CPU, cheap) and [FilterRender] for the saved photo (full resolution). Both use the same
 * numbers, so the preview and the photo match.
 *
 * Steps, in order: [rgb] colour matrix, [tone] curve on brightness, [glow], [outline], [split]
 * tint by brightness, [vignette], [grain].
 */
class PhotoFilter(
    val id: String,
    val name: String,
    /** Row-major 3x4: output R, G, B rows; input R, G, B, then an offset in 0..255 units. */
    val rgb: FloatArray,
    /** Brightness curve: 256 entries, input 0..255 to output 0..255. Null is "unchanged". */
    val tone: ByteArray? = null,
    /** Tint by brightness: shadow Cb, shadow Cr, highlight Cb, highlight Cr (blue/red, about +-20). */
    val split: FloatArray? = null,
    /** Bloom around bright areas, 0..1. */
    val glow: Float = 0f,
    /** How dark the outlines drawn along edges are, 0..1. */
    val outline: Float = 0f,
    /** How much the corners are darkened, 0..1. */
    val vignette: Float = 0f,
    /** Grain amplitude as a fraction of full brightness, 0..1. */
    val grain: Float = 0f,
) {
    /** True if the saved photo needs the per-pixel pass after the colour matrix. */
    val needsPixelPass get() = tone != null || split != null || glow > 0f || outline > 0f
}

object PhotoFilters {
    private const val LR = 0.299
    private const val LG = 0.587
    private const val LB = 0.114

    // 3x4 row-major, as DoubleArray while composing
    private fun identity() = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0)

    /** Applies [a], then [b]. */
    private fun then(a: DoubleArray, b: DoubleArray): DoubleArray {
        val r = DoubleArray(12)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                var s = 0.0
                for (k in 0 until 3) s += b[row * 4 + k] * a[k * 4 + col]
                r[row * 4 + col] = s
            }
            var o = b[row * 4 + 3]
            for (k in 0 until 3) o += b[row * 4 + k] * a[k * 4 + 3]
            r[row * 4 + 3] = o
        }
        return r
    }

    private fun chain(vararg steps: DoubleArray) = steps.fold(identity(), ::then)

    private fun saturation(s: Double) = doubleArrayOf(
        LR * (1 - s) + s, LG * (1 - s), LB * (1 - s), 0.0,
        LR * (1 - s), LG * (1 - s) + s, LB * (1 - s), 0.0,
        LR * (1 - s), LG * (1 - s), LB * (1 - s) + s, 0.0,
    )

    /** Scales around mid-grey. */
    private fun contrast(c: Double) = doubleArrayOf(
        c, 0.0, 0.0, 128 * (1 - c), 0.0, c, 0.0, 128 * (1 - c), 0.0, 0.0, c, 128 * (1 - c),
    )

    private fun tint(r: Double, g: Double, b: Double) =
        doubleArrayOf(r, 0.0, 0.0, 0.0, 0.0, g, 0.0, 0.0, 0.0, 0.0, b, 0.0)

    private fun smooth(x: Double) = x * x * (3 - 2 * x)

    /**
     * A brightness curve. [contrast] > 0 is an S-curve, < 0 flattens. [gamma] < 1 brightens.
     * [lift] raises the blacks and [crush] lowers the whites, as fractions of full range.
     * [levels] > 1 posterizes into that many bands with soft steps.
     */
    private fun tone(
        contrast: Double = 0.0, gamma: Double = 1.0, lift: Double = 0.0, crush: Double = 0.0, levels: Int = 0,
    ) = ByteArray(256) { i ->
        var x = (i / 255.0).pow(gamma)
        x += contrast * (smooth(x) - x)
        if (levels > 1) {
            val t = x * levels
            val base = floor(t)
            x = (base + smooth(((t - base - 0.35) / 0.3).coerceIn(0.0, 1.0))) / levels
        }
        x = lift + x.coerceIn(0.0, 1.0) * (1 - lift - crush)
        (x.coerceIn(0.0, 1.0) * 255 + 0.5).toInt().toByte()
    }

    private fun look(
        id: String, name: String, m: DoubleArray,
        tone: ByteArray? = null, split: FloatArray? = null,
        glow: Float = 0f, outline: Float = 0f, vignette: Float = 0f, grain: Float = 0f,
    ) = PhotoFilter(id, name, FloatArray(12) { m[it].toFloat() }, tone, split, glow, outline, vignette, grain)

    val NONE = look("none", "Original", identity())

    val all: List<PhotoFilter> = listOf(
        NONE,
        look("bw", "B&W", chain(saturation(0.0), contrast(1.05)), tone = tone(contrast = 0.35)),
        look(
            "sepia", "Sepia", chain(saturation(0.0), tint(1.08, 0.97, 0.82)),
            tone = tone(contrast = 0.15, lift = 0.05),
        ),
        look(
            "warm", "Warm", chain(tint(1.05, 1.0, 0.9), saturation(1.1)),
            tone = tone(contrast = 0.12), split = floatArrayOf(0f, 2f, -5f, 7f),
        ),
        look(
            "cool", "Cool", chain(tint(0.94, 1.0, 1.06), saturation(1.05)),
            tone = tone(contrast = 0.1), split = floatArrayOf(6f, -2f, 1f, -3f),
        ),
        look("vivid", "Vivid", chain(saturation(1.4)), tone = tone(contrast = 0.35)),
        look("fade", "Fade", chain(saturation(0.8)), tone = tone(contrast = -0.05, lift = 0.1, crush = 0.03)),
        look(
            "soft", "Soft", chain(saturation(1.1), tint(1.03, 1.0, 0.97)),
            tone = tone(contrast = -0.15, gamma = 0.9),
        ),
        look(
            "film", "Film", chain(saturation(0.85), tint(1.04, 1.0, 0.92)),
            tone = tone(contrast = 0.2, lift = 0.05, crush = 0.03),
            split = floatArrayOf(6f, -4f, -5f, 6f), vignette = 0.35f, grain = 0.06f,
        ),
        // teal shadows, orange highlights
        look(
            "cinema", "Cinema", chain(saturation(1.1)),
            tone = tone(contrast = 0.3, lift = 0.03), split = floatArrayOf(14f, -10f, -12f, 14f),
        ),
        look(
            "dreamy", "Dreamy", chain(saturation(1.08), tint(1.02, 1.0, 1.0)),
            tone = tone(contrast = -0.1, gamma = 0.92), glow = 0.7f,
        ),
        look(
            "comic", "Comic", chain(saturation(1.6), contrast(1.1)),
            tone = tone(contrast = 0.2, levels = 5), outline = 0.85f,
        ),
    )

    private const val PREFS = "photobooth_settings"
    private const val KEY_ENABLED = "filtersEnabled"
    private var prefs: SharedPreferences? = null

    /** The admin's switch. Off means every preview frame and photo is Original. */
    @Volatile
    var enabled = true
        private set

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        enabled = prefs!!.getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(on: Boolean) {
        enabled = on
        prefs?.edit()?.putBoolean(KEY_ENABLED, on)?.apply()
    }

    /** What the tablet picked. Changed by the tablet. */
    @Volatile
    private var selected: PhotoFilter = NONE

    /** What the next preview frame and the next photo use. */
    var current: PhotoFilter
        get() = if (enabled) selected else NONE
        set(value) { selected = value }

    fun byId(id: String): PhotoFilter? = all.find { it.id == id }

    /** Empty when filters are off, which hides the picker. */
    fun listJson(): JSONArray = JSONArray().also { list ->
        if (enabled) all.forEach { list.put(JSONObject().put("id", it.id).put("name", it.name)) }
    }
}

// ---- steps shared by the preview and the photo ----

private const val EDGE_LOW = 20f
private const val EDGE_RANGE = 40f

/** Edge strength 0..1 from the brightness change across a pixel. */
private fun edgeStrength(gradient: Int): Float = ((gradient - EDGE_LOW) / EDGE_RANGE).coerceIn(0f, 1f)

/**
 * Brightness after the tone curve, glow and outline. [bloom] is the blurred bright-pass at this
 * pixel (0..255) and [edge] the edge strength (0..1).
 */
private fun shapeLuma(f: PhotoFilter, yIn: Float, bloom: Float, edge: Float): Float {
    var y = if (yIn < 0f) 0f else if (yIn > 255f) 255f else yIn
    val t = f.tone
    if (t != null) y = (t[(y + 0.5f).toInt()].toInt() and 0xFF).toFloat()
    if (f.glow > 0f) y += f.glow * (255f - y) * bloom / 255f
    if (f.outline > 0f) y *= 1f - f.outline * edge
    return y
}

/** Blue/red shift for a pixel of brightness [y], from [PhotoFilter.split]. */
private fun splitCb(s: FloatArray, y: Float) = s[0] + (s[2] - s[0]) * (y / 255f)
private fun splitCr(s: FloatArray, y: Float) = s[1] + (s[3] - s[1]) * (y / 255f)

/**
 * A small blurred copy of the image's brightness, for the glow. The blur radius is a fixed share of
 * the image width, so the preview and the photo glow alike.
 */
private class GlowMap(val w: Int, val h: Int) {
    private val cell = max(1, (w / 320f).roundToInt())
    private val sw = (w + cell - 1) / cell
    private val sh = (h + cell - 1) / cell
    private val sum = FloatArray(sw * sh)
    private val cnt = IntArray(sw * sh)
    private val blur = FloatArray(sw * sh)
    private val colMap = IntArray(w) { min(it / cell, sw - 1) }
    private val rowMap = IntArray(h) { min(it / cell, sh - 1) * sw }

    fun reset() {
        sum.fill(0f)
        cnt.fill(0)
    }

    /** Takes every [stride]th pixel of row [y]; [luma] gives the brightness at x. */
    inline fun addRow(y: Int, stride: Int, luma: (Int) -> Int) {
        if (y % stride != 0) return
        val base = rowOf(y)
        var x = 0
        while (x < w) {
            val i = base + colOf(x)
            addSample(i, luma(x))
            x += stride
        }
    }

    fun rowOf(y: Int) = rowMap[y]
    fun colOf(x: Int) = colMap[x]
    fun addSample(i: Int, v: Int) {
        sum[i] += v
        cnt[i]++
    }

    fun finish() {
        val avg = FloatArray(sw * sh) { if (cnt[it] > 0) sum[it] / cnt[it] else 0f }
        val tmp = FloatArray(sw * sh)
        val r = 3
        for (y in 0 until sh) for (x in 0 until sw) {
            var s = 0f
            for (k in -r..r) s += avg[y * sw + (x + k).coerceIn(0, sw - 1)]
            tmp[y * sw + x] = s / (2 * r + 1)
        }
        for (y in 0 until sh) for (x in 0 until sw) {
            var s = 0f
            for (k in -r..r) s += tmp[(y + k).coerceIn(0, sh - 1) * sw + x]
            // bright-pass: only the lighter areas bloom
            blur[y * sw + x] = ((s / (2 * r + 1) - 80f) * (255f / 175f)).coerceIn(0f, 255f)
        }
    }

    fun bloomAt(rowBase: Int, x: Int) = blur[rowBase + colMap[x]]
}

/**
 * Applies a [PhotoFilter] to NV21 frames in place. Not thread-safe: it reuses its tables.
 * The colour matrix is converted to the YCbCr space the frame is in, so no RGB pass is needed.
 */
class LiveFilter {
    private val noise = ByteArray(NOISE_SIZE).also { java.util.Random(7).nextBytes(it) }
    private var noiseOffset = 0

    private var qFor: PhotoFilter? = null
    private val q = FloatArray(12)

    private var vigW = 0
    private var vigH = 0
    private var vigStrength = -1f
    private var vig = FloatArray(0)

    private var glowMap: GlowMap? = null
    private var edge = ByteArray(0)

    fun apply(nv21: ByteArray, w: Int, h: Int, f: PhotoFilter) {
        if (f === PhotoFilters.NONE) return
        if (qFor !== f) {
            toYuv(f.rgb, q)
            qFor = f
        }
        val gains = if (f.vignette > 0f) vignette(w, h, f.vignette) else null
        val amp = f.grain * 255f
        noiseOffset = (noiseOffset + 7919) and (NOISE_SIZE - 1)
        val split = f.split

        // both look at the frame as the camera gave it, so they come before anything is changed
        var glow: GlowMap? = null
        if (f.glow > 0f) {
            glow = glowMap?.takeIf { it.w == w && it.h == h } ?: GlowMap(w, h).also { glowMap = it }
            glow.reset()
            for (y in 0 until h step 2) glow.addRow(y, 2) { x -> nv21[y * w + x].toInt() and 0xFF }
            glow.finish()
        }
        val useEdge = f.outline > 0f
        if (useEdge) computeEdges(nv21, w, h)

        val q00 = q[0]; val q01 = q[1]; val q02 = q[2]; val o0 = q[3]
        val q10 = q[4]; val q11 = q[5]; val q12 = q[6]; val o1 = q[7]
        val q20 = q[8]; val q21 = q[9]; val q22 = q[10]; val o2 = q[11]
        val ySize = w * h

        var by = 0
        while (by + 1 < h) {
            val gRow0 = glow?.rowOf(by) ?: 0
            val gRow1 = glow?.rowOf(by + 1) ?: 0
            var bx = 0
            while (bx + 1 < w) {
                val i0 = by * w + bx
                val i1 = i0 + w
                val uv = ySize + (by shr 1) * w + bx // NV21: V first, then U
                val cr = (nv21[uv].toInt() and 0xFF) - 128
                val cb = (nv21[uv + 1].toInt() and 0xFF) - 128
                val y00 = nv21[i0].toInt() and 0xFF
                val y01 = nv21[i0 + 1].toInt() and 0xFF
                val y10 = nv21[i1].toInt() and 0xFF
                val y11 = nv21[i1 + 1].toInt() and 0xFF
                val chromaY = (y00 + y01 + y10 + y11) * 0.25f

                val yBase = q01 * cb + q02 * cr + o0
                var b0 = 0f; var b1 = 0f; var b2 = 0f; var b3 = 0f
                if (glow != null) {
                    b0 = glow.bloomAt(gRow0, bx); b1 = glow.bloomAt(gRow0, bx + 1)
                    b2 = glow.bloomAt(gRow1, bx); b3 = glow.bloomAt(gRow1, bx + 1)
                }
                var e0 = 0f; var e1 = 0f; var e2 = 0f; var e3 = 0f
                if (useEdge) {
                    e0 = (edge[i0].toInt() and 0xFF) / 255f; e1 = (edge[i0 + 1].toInt() and 0xFF) / 255f
                    e2 = (edge[i1].toInt() and 0xFF) / 255f; e3 = (edge[i1 + 1].toInt() and 0xFF) / 255f
                }
                val s0 = shapeLuma(f, q00 * y00 + yBase, b0, e0)
                val s1 = shapeLuma(f, q00 * y01 + yBase, b1, e1)
                val s2 = shapeLuma(f, q00 * y10 + yBase, b2, e2)
                val s3 = shapeLuma(f, q00 * y11 + yBase, b3, e3)

                var g = 1f; var g1 = 1f; var g2 = 1f; var g3 = 1f
                if (gains != null) {
                    g = gains[i0]; g1 = gains[i0 + 1]; g2 = gains[i1]; g3 = gains[i1 + 1]
                }
                var n0 = 0f; var n1 = 0f; var n2 = 0f; var n3 = 0f
                if (amp > 0f) {
                    n0 = noise[(i0 + noiseOffset) and (NOISE_SIZE - 1)] * (amp / 128f)
                    n1 = noise[(i0 + 1 + noiseOffset) and (NOISE_SIZE - 1)] * (amp / 128f)
                    n2 = noise[(i1 + noiseOffset) and (NOISE_SIZE - 1)] * (amp / 128f)
                    n3 = noise[(i1 + 1 + noiseOffset) and (NOISE_SIZE - 1)] * (amp / 128f)
                }
                nv21[i0] = clamp(s0 * g + n0).toByte()
                nv21[i0 + 1] = clamp(s1 * g1 + n1).toByte()
                nv21[i1] = clamp(s2 * g2 + n2).toByte()
                nv21[i1 + 1] = clamp(s3 * g3 + n3).toByte()

                var newCb = q10 * chromaY + q11 * cb + q12 * cr + o1
                var newCr = q20 * chromaY + q21 * cb + q22 * cr + o2
                if (split != null) {
                    val sy = (s0 + s1 + s2 + s3) * 0.25f
                    newCb += splitCb(split, sy)
                    newCr += splitCr(split, sy)
                }
                val avgG = (g + g1 + g2 + g3) * 0.25f
                nv21[uv] = clamp(newCr * avgG + 128f).toByte()
                nv21[uv + 1] = clamp(newCb * avgG + 128f).toByte()
                bx += 2
            }
            by += 2
        }
    }

    private fun clamp(v: Float): Int = if (v <= 0f) 0 else if (v >= 255f) 255 else (v + 0.5f).toInt()

    /** Edge strength per pixel from the brightness plane, before it's changed. */
    private fun computeEdges(nv21: ByteArray, w: Int, h: Int) {
        if (edge.size != w * h) edge = ByteArray(w * h) else edge.fill(0)
        for (y in 1 until h - 1) {
            var i = y * w + 1
            for (x in 1 until w - 1) {
                val gx = abs((nv21[i + 1].toInt() and 0xFF) - (nv21[i - 1].toInt() and 0xFF))
                val gy = abs((nv21[i + w].toInt() and 0xFF) - (nv21[i - w].toInt() and 0xFF))
                edge[i] = (edgeStrength(gx + gy) * 255f).toInt().toByte()
                i++
            }
        }
    }

    /** Brightness multiplier per pixel: 1 in the centre, 1 - strength in the corners. */
    private fun vignette(w: Int, h: Int, strength: Float): FloatArray {
        if (w == vigW && h == vigH && strength == vigStrength) return vig
        val cx = (w - 1) / 2f
        val cy = (h - 1) / 2f
        val inv = 1f / (cx * cx + cy * cy)
        if (vig.size != w * h) vig = FloatArray(w * h)
        for (y in 0 until h) {
            val dy = (y - cy) * (y - cy)
            for (x in 0 until w) {
                val dx = (x - cx) * (x - cx)
                vig[y * w + x] = 1f - strength * (dx + dy) * inv
            }
        }
        vigW = w; vigH = h; vigStrength = strength
        return vig
    }

    private companion object {
        const val NOISE_SIZE = 1 shl 16

        /** RGB 3x4 to the same change on (Y, Cb, Cr), with Cb and Cr centred on 0. */
        fun toYuv(rgb: FloatArray, out: FloatArray) {
            val t = arrayOf(
                doubleArrayOf(0.299, 0.587, 0.114),
                doubleArrayOf(-0.168736, -0.331264, 0.5),
                doubleArrayOf(0.5, -0.418688, -0.081312),
            )
            val inv = arrayOf(
                doubleArrayOf(1.0, 0.0, 1.402),
                doubleArrayOf(1.0, -0.344136, -0.714136),
                doubleArrayOf(1.0, 1.772, 0.0),
            )
            for (row in 0 until 3) {
                // (T * M) row
                val tm = DoubleArray(3) { c -> (0 until 3).sumOf { k -> t[row][k] * rgb[k * 4 + c] } }
                for (col in 0 until 3) {
                    out[row * 4 + col] = (0 until 3).sumOf { k -> tm[k] * inv[k][col] }.toFloat()
                }
                out[row * 4 + 3] = (0 until 3).sumOf { k -> t[row][k] * rgb[k * 4 + 3] }.toFloat()
            }
        }
    }
}

/** Applies a [PhotoFilter] to a full-size photo. */
object FilterRender {
    private const val REFERENCE_WIDTH = 1280 // the preview's width; grain and outlines are sized to it
    private const val BAND = 128

    /** Returns a new bitmap and recycles [src]. */
    fun render(src: Bitmap, f: PhotoFilter): Bitmap {
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val m = f.rgb
        val matrix = ColorMatrix(
            floatArrayOf(
                m[0], m[1], m[2], 0f, m[3],
                m[4], m[5], m[6], 0f, m[7],
                m[8], m[9], m[10], 0f, m[11],
                0f, 0f, 0f, 1f, 0f,
            )
        )
        canvas.drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(matrix)
        })
        src.recycle()

        if (f.needsPixelPass) pixelPass(out, f)

        if (f.vignette > 0f) {
            // darkness grows with the square of the distance, like LiveFilter's table
            val steps = 10
            val colors = IntArray(steps + 1) { i ->
                val d = i / steps.toFloat()
                Color.argb((255 * f.vignette * d * d).roundToInt(), 0, 0, 0)
            }
            val stops = FloatArray(steps + 1) { it / steps.toFloat() }
            val cx = w / 2f
            val cy = h / 2f
            val paint = Paint().apply {
                shader = RadialGradient(cx, cy, sqrt(cx * cx + cy * cy), colors, stops, Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        }

        if (f.grain > 0f) addGrain(out, f.grain * 255f)
        return out
    }

    private fun luma(p: Int): Int =
        (0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)).toInt()

    /** Tone curve, glow, outlines and the brightness tint, in bands so memory stays small. */
    private fun pixelPass(bitmap: Bitmap, f: PhotoFilter) {
        val w = bitmap.width
        val h = bitmap.height

        var glow: GlowMap? = null
        if (f.glow > 0f) {
            glow = GlowMap(w, h)
            val stride = max(2, w / REFERENCE_WIDTH * 2)
            val px = IntArray(w * BAND)
            var y0 = 0
            while (y0 < h) {
                val rows = min(BAND, h - y0)
                bitmap.getPixels(px, 0, w, 0, y0, w, rows)
                for (r in 0 until rows) glow.addRow(y0 + r, stride) { x -> luma(px[r * w + x]) }
                y0 += rows
            }
            glow.finish()
        }

        // the outline step is a little more than a preview pixel wide at the preview's size
        val c = max(1, (w.toFloat() / REFERENCE_WIDTH).roundToInt())
        val pad = if (f.outline > 0f) c else 0
        val px = IntArray(w * (BAND + 2 * pad))
        val ly = if (pad > 0) IntArray(px.size) else null
        val split = f.split

        var y0 = 0
        while (y0 < h) {
            val rows = min(BAND, h - y0)
            val top = max(0, y0 - pad)
            val bottom = min(h, y0 + rows + pad)
            bitmap.getPixels(px, 0, w, 0, top, w, bottom - top)
            if (ly != null) for (i in 0 until w * (bottom - top)) ly[i] = luma(px[i])

            for (r in 0 until rows) {
                val y = y0 + r
                val rowIdx = y - top
                val gRow = glow?.rowOf(y) ?: 0
                for (x in 0 until w) {
                    val p = px[rowIdx * w + x]
                    val rr = (p shr 16) and 0xFF
                    val gg = (p shr 8) and 0xFF
                    val bb = p and 0xFF
                    val yIn = 0.299f * rr + 0.587f * gg + 0.114f * bb
                    var cb = -0.168736f * rr - 0.331264f * gg + 0.5f * bb
                    var cr = 0.5f * rr - 0.418688f * gg - 0.081312f * bb

                    var edge = 0f
                    if (ly != null && x >= c && x < w - c && y >= c && y < h - c) {
                        val gx = abs(ly[rowIdx * w + x + c] - ly[rowIdx * w + x - c])
                        val gy = abs(ly[(rowIdx + c) * w + x] - ly[(rowIdx - c) * w + x])
                        edge = edgeStrength(gx + gy)
                    }
                    val bloom = glow?.bloomAt(gRow, x) ?: 0f
                    val yOut = shapeLuma(f, yIn, bloom, edge)
                    if (split != null) {
                        cb += splitCb(split, yOut)
                        cr += splitCr(split, yOut)
                    }
                    px[rowIdx * w + x] = (0xFF shl 24) or
                        (clamp(yOut + 1.402f * cr) shl 16) or
                        (clamp(yOut - 0.344136f * cb - 0.714136f * cr) shl 8) or
                        clamp(yOut + 1.772f * cb)
                }
            }
            bitmap.setPixels(px, (y0 - top) * w, w, 0, y0, w, rows)
            y0 += rows
        }
    }

    /** In bands, so a large photo doesn't need a second copy in memory. */
    private fun addGrain(bitmap: Bitmap, amp: Float) {
        val w = bitmap.width
        val h = bitmap.height
        val noise = ByteArray(1 shl 16).also { java.util.Random(11).nextBytes(it) }
        val cell = max(1, (w.toFloat() / REFERENCE_WIDTH).roundToInt())
        val cellsPerRow = w / cell + 1
        val px = IntArray(w * BAND)
        var y0 = 0
        while (y0 < h) {
            val rows = min(BAND, h - y0)
            bitmap.getPixels(px, 0, w, 0, y0, w, rows)
            for (r in 0 until rows) {
                val cy = (y0 + r) / cell
                for (x in 0 until w) {
                    val n = noise[(cy * cellsPerRow + x / cell) and 0xFFFF] * (amp / 128f)
                    val p = px[r * w + x]
                    val rr = clamp(((p shr 16) and 0xFF) + n)
                    val gg = clamp(((p shr 8) and 0xFF) + n)
                    val bb = clamp((p and 0xFF) + n)
                    px[r * w + x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                }
            }
            bitmap.setPixels(px, 0, w, 0, y0, w, rows)
            y0 += rows
        }
    }

    private fun clamp(v: Float): Int = if (v <= 0f) 0 else if (v >= 255f) 255 else (v + 0.5f).toInt()
}
