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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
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
 * Steps, in order: [rgb] colour matrix, [soft] focus, [tone] curve on brightness, [glow],
 * [outline], [split] tint by brightness, [lights], [vignette], [grain].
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
    /** Soft focus: how much of the fine detail is smoothed away, 0..1. */
    val soft: Float = 0f,
    /** Coloured lights shining into the picture. */
    val lights: List<Light> = emptyList(),
    /** How dark the outlines drawn along edges are, 0..1. */
    val outline: Float = 0f,
    /** How much the corners are darkened, 0..1. */
    val vignette: Float = 0f,
    /** Grain amplitude as a fraction of full brightness, 0..1. */
    val grain: Float = 0f,
    /** Done to every face, on top of [rgb]. The other steps don't go with it. See FaceProps.kt. */
    val prop: Prop? = null,
    /** The picker's heading for it. Empty is above them all. */
    val group: String = "",
) {
    /** True if the saved photo needs the per-pixel pass after the colour matrix. */
    val needsPixelPass get() = tone != null || split != null || glow > 0f || outline > 0f || soft > 0f || lights.isNotEmpty()

    /** Needs the small blurred copy of the brightness. */
    val needsBlur get() = glow > 0f || soft > 0f
}

/**
 * A light at ([x], [y]), as fractions of the picture, that fades out [reach] times the longer side
 * away. [r], [g] and [b] are its colour at full strength, 0..255.
 */
class Light(val x: Float, val y: Float, val reach: Float, val r: Float, val g: Float, val b: Float)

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
        glow: Float = 0f, soft: Float = 0f, vignette: Float = 0f, grain: Float = 0f,
        lights: List<Light> = emptyList(),
    ) = PhotoFilter(
        id, name, FloatArray(12) { m[it].toFloat() }, tone, split, glow, soft, lights,
        vignette = vignette, grain = grain, group = if (id == "none") "" else LIGHTING,
    )

    private const val PRETTY = "Pretty"
    private const val LIGHTING = "Lighting"
    private const val FUNNY = "Funny"

    val NONE = look("none", "Original", identity())

    /** Flattering light for the pretty ones: a little brighter and rosier. */
    private val rosy = FloatArray(12).also { out ->
        chain(contrast(0.97), tint(1.08, 1.035, 1.045)).forEachIndexed { i, v -> out[i] = v.toFloat() }
    }

    private fun pretty(id: String, name: String, prop: Prop) = PhotoFilter(id, name, rosy, prop = prop, group = PRETTY)
    private fun funny(id: String, name: String, prop: Prop) = PhotoFilter(id, name, NONE.rgb, prop = prop, group = FUNNY)

    val all: List<PhotoFilter> = listOf(
        NONE,
        pretty("flowers", "Flower crown", Prop.FLOWERS),
        pretty("rings", "Ring bling", Prop.RINGS),
        pretty("veil", "Veil", Prop.VEIL),
        pretty("tiara", "Tiara", Prop.TIARA),
        pretty("butterflies", "Butterflies", Prop.BUTTERFLIES),
        pretty("hearts", "Hearts", Prop.HEARTS),
        pretty("heartglasses", "Heart glasses", Prop.HEART_GLASSES),
        look(
            "dreamy", "Dreamy", chain(saturation(0.92), tint(1.03, 1.0, 1.02)),
            tone = tone(contrast = -0.05, gamma = 0.88, lift = 0.05), split = floatArrayOf(5f, 5f, 0f, 4f),
            glow = 0.75f, soft = 0.28f,
            lights = listOf(Light(0.1f, 0f, 0.95f, 120f, 78f, 104f), Light(0.95f, 0.1f, 0.8f, 70f, 58f, 110f)),
        ),
        look(
            "golden", "Golden hour", chain(saturation(0.96), tint(1.05, 1.0, 0.9)),
            tone = tone(contrast = 0.12, gamma = 0.94), split = floatArrayOf(-2f, 4f, -8f, 4f),
            glow = 0.4f, soft = 0.12f,
            lights = listOf(Light(1f, 0.02f, 0.95f, 215f, 128f, 48f), Light(0.85f, 0f, 0.35f, 130f, 104f, 60f)),
        ),
        look(
            "candle", "Candlelight", chain(saturation(0.9), tint(1.0, 0.89, 0.76)),
            tone = tone(contrast = 0.15), split = floatArrayOf(-4f, 4f, -7f, 5f),
            glow = 0.45f, soft = 0.15f, vignette = 0.6f,
            lights = listOf(Light(0.5f, 1.05f, 0.75f, 140f, 74f, 26f)),
        ),
        look(
            "rosy", "Rosy", chain(saturation(0.94), tint(1.05, 0.99, 1.02)),
            tone = tone(contrast = -0.05, gamma = 0.9, lift = 0.03), split = floatArrayOf(2f, 7f, 0f, 5f),
            glow = 0.3f, soft = 0.22f,
            lights = listOf(Light(0f, 0.35f, 0.7f, 100f, 40f, 64f), Light(1f, 0.35f, 0.7f, 100f, 40f, 64f)),
        ),
        look(
            "party", "Party lights", chain(saturation(1.1), tint(0.74, 0.7, 0.8)),
            tone = tone(contrast = 0.25), glow = 0.4f, vignette = 0.25f,
            lights = listOf(Light(0f, 0.25f, 0.78f, 225f, 24f, 130f), Light(1f, 0.25f, 0.78f, 40f, 70f, 245f)),
        ),
        look(
            "bright", "Bright", chain(saturation(1.12), tint(1.02, 1.0, 0.99)),
            tone = tone(contrast = 0.12, gamma = 0.76), glow = 0.12f,
        ),
        look(
            "film", "Film", chain(saturation(0.85), tint(1.04, 1.0, 0.92)),
            tone = tone(contrast = 0.2, lift = 0.05, crush = 0.03),
            split = floatArrayOf(6f, -4f, -5f, 6f), vignette = 0.35f, grain = 0.06f,
        ),
        look(
            "bw", "Glam B&W", chain(saturation(0.0), contrast(1.05)),
            tone = tone(contrast = 0.4, gamma = 0.86), glow = 0.35f, soft = 0.25f,
        ),
        funny("hat", "Party hat", Prop.PARTY_HAT),
        funny("disguise", "Disguise", Prop.DISGUISE),
        funny("bigmouth", "Big mouth", Prop.BIG_MOUTH),
        funny("bugeyes", "Bug eyes", Prop.BUG_EYES),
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
        if (enabled) all.forEach { list.put(JSONObject().put("id", it.id).put("name", it.name).put("group", it.group)) }
    }
}

// ---- steps shared by the preview and the photo ----

private const val EDGE_LOW = 20f
private const val EDGE_RANGE = 40f

/** Edge strength 0..1 from the brightness change across a pixel. */
private fun edgeStrength(gradient: Int): Float = ((gradient - EDGE_LOW) / EDGE_RANGE).coerceIn(0f, 1f)

/**
 * Brightness after soft focus, the tone curve, glow and outline. [bloom] is the blurred bright-pass
 * at this pixel (0..255), [smooth] how much brighter its surroundings are than itself, and [edge]
 * the edge strength (0..1).
 */
private fun shapeLuma(f: PhotoFilter, yIn: Float, bloom: Float, smooth: Float, edge: Float): Float {
    var y = yIn + f.soft * smooth
    y = if (y < 0f) 0f else if (y > 255f) 255f else y
    val t = f.tone
    if (t != null) y = (t[(y + 0.5f).toInt()].toInt() and 0xFF).toFloat()
    if (f.glow > 0f) y += f.glow * (255f - y) * bloom / 255f
    if (f.outline > 0f) y *= 1f - f.outline * edge
    return y
}

/** How much of a light's colour shows on brightness [y]. White has no room for it. */
private fun litChroma(y: Float) = 1f - y / 255f

/** Blue/red shift for a pixel of brightness [y], from [PhotoFilter.split]. */
private fun splitCb(s: FloatArray, y: Float) = s[0] + (s[2] - s[0]) * (y / 255f)
private fun splitCr(s: FloatArray, y: Float) = s[1] + (s[3] - s[1]) * (y / 255f)

/** A picture's worth of slowly changing values, kept small and read back smoothly. */
private class SmoothMap(private val gw: Int, private val gh: Int, private val cell: Float) {
    val v = FloatArray(gw * gh)
    private val row = FloatArray(gw)

    fun scratch() = FloatArray(gw)

    /**
     * Fills [out] with the values along image row [y], one for every [step] pixels. Threads that share
     * this map each bring their own [row], from [scratch].
     */
    fun line(y: Int, step: Int, count: Int, out: FloatArray, row: FloatArray = this.row) {
        val fy = ((y + step * 0.5f) / cell - 0.5f).coerceIn(0f, gh - 1f)
        val y0 = fy.toInt()
        val y1 = min(y0 + 1, gh - 1)
        val ty = fy - y0
        for (i in 0 until gw) row[i] = v[y0 * gw + i] + (v[y1 * gw + i] - v[y0 * gw + i]) * ty
        for (i in 0 until count) {
            val fx = ((i + 0.5f) * step / cell - 0.5f).coerceIn(0f, gw - 1f)
            val x0 = fx.toInt()
            val a = row[x0]
            out[i] = a + (row[min(x0 + 1, gw - 1)] - a) * (fx - x0)
        }
    }
}

/** The [lights] added up, as brightness and blue/red. */
private class LightMap(val w: Int, val h: Int, val lights: List<Light>) {
    private val cell = max(w, h) / 80f
    private val gw = ceil(w / cell).toInt()
    private val gh = ceil(h / cell).toInt()
    val luma = SmoothMap(gw, gh, cell)
    val cb = SmoothMap(gw, gh, cell)
    val cr = SmoothMap(gw, gh, cell)

    init {
        for (gy in 0 until gh) for (gx in 0 until gw) {
            var r = 0f; var g = 0f; var b = 0f
            for (l in lights) {
                val d = hypot((gx + 0.5f) * cell - l.x * w, (gy + 0.5f) * cell - l.y * h) / (l.reach * max(w, h))
                if (d >= 1f) continue
                val k = (1f - d) * (1f - d) * (1f + 2f * d) // even near the light, gone at its reach
                r += l.r * k; g += l.g * k; b += l.b * k
            }
            val i = gy * gw + gx
            luma.v[i] = 0.299f * r + 0.587f * g + 0.114f * b
            cb.v[i] = -0.168736f * r - 0.331264f * g + 0.5f * b
            cr.v[i] = 0.5f * r - 0.418688f * g - 0.081312f * b
        }
    }
}

/**
 * Small blurred copies of the image's brightness, for the glow and the soft focus. The blur is a
 * fixed share of the image width, so the preview and the photo look alike.
 */
private class GlowMap(val w: Int, val h: Int) {
    private val cell = max(1, (w / 320f).roundToInt())
    private val sw = (w + cell - 1) / cell
    private val sh = (h + cell - 1) / cell
    private val sum = FloatArray(sw * sh)
    private val cnt = IntArray(sw * sh)
    private val tmp = FloatArray(sw * sh)
    private val colMap = IntArray(w) { min(it / cell, sw - 1) }
    private val rowMap = IntArray(h) { min(it / cell, sh - 1) * sw }

    /** The brightness, slightly blurred. */
    val near = SmoothMap(sw, sh, cell.toFloat())

    /** Only the lighter areas, spread out wide. */
    val bloom = SmoothMap(sw, sh, cell.toFloat())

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
        val a = near.v
        for (i in a.indices) a[i] = if (cnt[i] > 0) sum[i] / cnt[i] else 0f
        blur(a, 1)
        val b = bloom.v
        for (i in b.indices) b[i] = ((a[i] - 95f) * (255f / 160f)).coerceIn(0f, 255f)
        // three box blurs are close to a round one
        repeat(3) { blur(b, 6) }
    }

    /** A box blur of [r] cells each way, in place. A running sum makes [r] cost nothing. */
    private fun blur(a: FloatArray, r: Int) {
        val k = 1f / (2 * r + 1)
        for (y in 0 until sh) {
            val o = y * sw
            var s = 0f
            for (i in -r..r) s += a[o + i.coerceIn(0, sw - 1)]
            for (x in 0 until sw) {
                tmp[o + x] = s * k
                s += a[o + min(x + r + 1, sw - 1)] - a[o + max(x - r, 0)]
            }
        }
        for (x in 0 until sw) {
            var s = 0f
            for (i in -r..r) s += tmp[i.coerceIn(0, sh - 1) * sw + x]
            for (y in 0 until sh) {
                a[y * sw + x] = s * k
                s += tmp[min(y + r + 1, sh - 1) * sw + x] - tmp[max(y - r, 0) * sw + x]
            }
        }
    }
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
    private var lightMap: LightMap? = null
    private var edge = ByteArray(0)

    // one image row of each map, a value for every two pixels
    private var nearLine = FloatArray(0)
    private var bloomLine = FloatArray(0)
    private var lightY = FloatArray(0)
    private var lightCb = FloatArray(0)
    private var lightCr = FloatArray(0)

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
        if (f.needsBlur) {
            glow = glowMap?.takeIf { it.w == w && it.h == h } ?: GlowMap(w, h).also { glowMap = it }
            glow.reset()
            for (y in 0 until h step 2) glow.addRow(y, 2) { x -> nv21[y * w + x].toInt() and 0xFF }
            glow.finish()
        }
        val lit = if (f.lights.isEmpty()) null else
            lightMap?.takeIf { it.w == w && it.h == h && it.lights === f.lights }
                ?: LightMap(w, h, f.lights).also { lightMap = it }
        val half = w / 2
        if (nearLine.size != half) {
            nearLine = FloatArray(half); bloomLine = FloatArray(half)
            lightY = FloatArray(half); lightCb = FloatArray(half); lightCr = FloatArray(half)
        }
        val useEdge = f.outline > 0f
        if (useEdge) computeEdges(nv21, w, h)

        val q00 = q[0]; val q01 = q[1]; val q02 = q[2]; val o0 = q[3]
        val q10 = q[4]; val q11 = q[5]; val q12 = q[6]; val o1 = q[7]
        val q20 = q[8]; val q21 = q[9]; val q22 = q[10]; val o2 = q[11]
        val ySize = w * h

        var by = 0
        while (by + 1 < h) {
            if (glow != null) {
                glow.near.line(by, 2, half, nearLine)
                glow.bloom.line(by, 2, half, bloomLine)
            }
            if (lit != null) {
                lit.luma.line(by, 2, half, lightY)
                lit.cb.line(by, 2, half, lightCb)
                lit.cr.line(by, 2, half, lightCr)
            }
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
                val block = bx shr 1
                var b = 0f; var near = 0f; var d0 = 0f; var d1 = 0f; var d2 = 0f; var d3 = 0f
                if (glow != null) {
                    b = bloomLine[block]; near = nearLine[block]
                    d0 = near - y00; d1 = near - y01; d2 = near - y10; d3 = near - y11
                }
                var e0 = 0f; var e1 = 0f; var e2 = 0f; var e3 = 0f
                if (useEdge) {
                    e0 = (edge[i0].toInt() and 0xFF) / 255f; e1 = (edge[i0 + 1].toInt() and 0xFF) / 255f
                    e2 = (edge[i1].toInt() and 0xFF) / 255f; e3 = (edge[i1 + 1].toInt() and 0xFF) / 255f
                }
                var s0 = shapeLuma(f, q00 * y00 + yBase, b, d0, e0)
                var s1 = shapeLuma(f, q00 * y01 + yBase, b, d1, e1)
                var s2 = shapeLuma(f, q00 * y10 + yBase, b, d2, e2)
                var s3 = shapeLuma(f, q00 * y11 + yBase, b, d3, e3)
                val shaped = (s0 + s1 + s2 + s3) * 0.25f
                if (lit != null) {
                    val l = lightY[block] / 255f
                    s0 += l * (255f - s0); s1 += l * (255f - s1); s2 += l * (255f - s2); s3 += l * (255f - s3)
                }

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
                    newCb += splitCb(split, shaped)
                    newCr += splitCr(split, shaped)
                }
                if (lit != null) {
                    val room = litChroma(shaped)
                    newCb += lightCb[block] * room
                    newCr += lightCr[block] * room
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
    private const val BAND = 64

    private val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
    private val pool = Executors.newFixedThreadPool(cores) { Thread(it, "photo-filter").apply { isDaemon = true } }

    /**
     * Calls [work] for every band of rows, as (first row, number of rows), on all cores. [worker] runs
     * once per thread and returns the work, so that each thread has buffers of its own.
     */
    private fun inBands(h: Int, threads: Int = cores, worker: () -> (Int, Int) -> Unit) {
        val next = AtomicInteger()
        val run = Runnable {
            val work = worker()
            while (true) {
                val y0 = next.getAndAdd(BAND)
                if (y0 >= h) break
                work(y0, min(BAND, h - y0))
            }
        }
        if (threads == 1) return run.run()
        // waits for all of them, and passes on what went wrong
        List(threads) { pool.submit(run) }.map { runCatching { it.get() } }.forEach { it.getOrThrow() }
    }

    /** Draws [src] on [out] with the colours changed by [m]. See [PhotoFilter.rgb]. */
    fun recolor(src: Bitmap, m: FloatArray, out: Bitmap) {
        val matrix = ColorMatrix(
            floatArrayOf(
                m[0], m[1], m[2], 0f, m[3],
                m[4], m[5], m[6], 0f, m[7],
                m[8], m[9], m[10], 0f, m[11],
                0f, 0f, 0f, 1f, 0f,
            )
        )
        Canvas(out).drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(matrix)
        })
    }

    /** Returns a new bitmap and recycles [src]. */
    fun render(src: Bitmap, f: PhotoFilter): Bitmap {
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        recolor(src, f.rgb, out)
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
            Canvas(out).drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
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

        val glow = if (f.needsBlur) GlowMap(w, h) else null
        if (glow != null) {
            val stride = max(2, w / REFERENCE_WIDTH * 2)
            val px = IntArray(w)
            for (y in 0 until h step stride) {
                bitmap.getPixels(px, 0, w, 0, y, w, 1)
                glow.addRow(y, stride) { x -> luma(px[x]) }
            }
            glow.finish()
        }

        // the outline step is a little more than a preview pixel wide at the preview's size
        val c = max(1, (w.toFloat() / REFERENCE_WIDTH).roundToInt())
        val pad = if (f.outline > 0f) c else 0
        val split = f.split
        val lit = if (f.lights.isEmpty()) null else LightMap(w, h, f.lights)
        // outlines look at the rows next to a band, so those can't be changing meanwhile
        inBands(h, if (pad > 0) 1 else cores) {
            val px = IntArray(w * (BAND + 2 * pad))
            val ly = if (pad > 0) IntArray(px.size) else null
            val glowRow = glow?.near?.scratch()
            val litRow = lit?.luma?.scratch()
            val nearLine = FloatArray(w)
            val bloomLine = FloatArray(w)
            val lightY = FloatArray(w)
            val lightCb = FloatArray(w)
            val lightCr = FloatArray(w)

            return@inBands { y0, rows ->
                val top = max(0, y0 - pad)
                val bottom = min(h, y0 + rows + pad)
                bitmap.getPixels(px, 0, w, 0, top, w, bottom - top)
                if (ly != null) for (i in 0 until w * (bottom - top)) ly[i] = luma(px[i])

                for (r in 0 until rows) {
                    val y = y0 + r
                    val rowIdx = y - top
                    if (glow != null) {
                        glow.near.line(y, 1, w, nearLine, glowRow!!)
                        glow.bloom.line(y, 1, w, bloomLine, glowRow!!)
                    }
                    if (lit != null) {
                        lit.luma.line(y, 1, w, lightY, litRow!!)
                        lit.cb.line(y, 1, w, lightCb, litRow!!)
                        lit.cr.line(y, 1, w, lightCr, litRow!!)
                    }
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
                        val smooth = if (glow != null) nearLine[x] - yIn else 0f
                        var yOut = shapeLuma(f, yIn, bloomLine[x], smooth, edge)
                        if (split != null) {
                            cb += splitCb(split, yOut)
                            cr += splitCr(split, yOut)
                        }
                        if (lit != null) {
                            val room = litChroma(yOut)
                            cb += lightCb[x] * room
                            cr += lightCr[x] * room
                            yOut += lightY[x] / 255f * (255f - yOut)
                        }
                        px[rowIdx * w + x] = (0xFF shl 24) or
                            (clamp(yOut + 1.402f * cr) shl 16) or
                            (clamp(yOut - 0.344136f * cb - 0.714136f * cr) shl 8) or
                            clamp(yOut + 1.772f * cb)
                    }
                }
                bitmap.setPixels(px, (y0 - top) * w, w, 0, y0, w, rows)
            }
        }
    }

    /** In bands, so a large photo doesn't need a second copy in memory. */
    private fun addGrain(bitmap: Bitmap, amp: Float) {
        val w = bitmap.width
        val h = bitmap.height
        val noise = ByteArray(1 shl 16).also { java.util.Random(11).nextBytes(it) }
        val cell = max(1, (w.toFloat() / REFERENCE_WIDTH).roundToInt())
        val cellsPerRow = w / cell + 1
        inBands(h) {
            val px = IntArray(w * BAND)
            return@inBands { y0, rows ->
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
            }
        }
    }

    private fun clamp(v: Float): Int = if (v <= 0f) 0 else if (v >= 255f) 255 else (v + 0.5f).toInt()
}
