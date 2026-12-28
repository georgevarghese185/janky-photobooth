package app.grapheneos.camera.photobooth

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import androidxc.exifinterface.media.ExifInterface
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The optional frame the admin uploads: an image with transparency that goes on top of photos.
 * The frame is never cropped. The photo is center-cropped to the frame's shape, and the frame is
 * scaled to that crop.
 *
 * Each upload gets its own file name, so a session can keep the frame it started with.
 */
object PhotoFrame {
    private const val TAG = "PhotoFrame"
    const val MAX_UPLOAD_BYTES = 15L * 1024 * 1024
    private const val MAX_PIXELS = 24_000_000L
    private const val DIR = "photobooth/frames"
    private const val PREFIX = "frame-"
    private const val JPEG_QUALITY = 95
    private val ALBUM = Environment.DIRECTORY_PICTURES + "/Photobooth"
    val NAME_REGEX = Regex("frame-[0-9]{1,20}")

    class Info(val name: String, val width: Int, val height: Int) {
        fun toJson() = org.json.JSONObject().put("name", name).put("width", width).put("height", height)
    }

    private fun dir(context: Context) = File(context.filesDir, DIR)

    fun file(context: Context, name: String) = File(dir(context), name)

    /** The name of the uploaded frame, or null. */
    fun current(context: Context): String? = dir(context).list()
        ?.filter { NAME_REGEX.matches(it) }
        ?.maxByOrNull { it.removePrefix(PREFIX).toLong() }
        // an empty file marks that the frame was removed
        ?.takeIf { file(context, it).length() > 0 }

    fun info(context: Context, name: String): Info? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file(context, name).path, options)
        return if (options.outWidth > 0) Info(name, options.outWidth, options.outHeight) else null
    }

    /**
     * Stores a new frame. [inUse] is the frame of the running session, which is kept.
     * Throws IllegalArgumentException with a message for the admin if the image won't do.
     */
    @Synchronized
    fun set(context: Context, bytes: ByteArray, inUse: String?) {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        require(options.outMimeType == "image/png" || options.outMimeType == "image/webp") {
            "The frame must be a PNG or WebP image"
        }
        require(options.outWidth.toLong() * options.outHeight <= MAX_PIXELS) {
            "The frame is too large: ${MAX_PIXELS / 1_000_000} megapixels at most"
        }
        options.inJustDecodeBounds = false
        options.inSampleSize = 4 // enough to see whether anything is transparent
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)) {
            "That image can't be read"
        }
        val transparent = hasTransparency(bitmap)
        bitmap.recycle()
        require(transparent) { "The frame has no transparent area, so it would cover the whole photo" }
        write(context, bytes, inUse)
    }

    /** Sessions that already use the frame keep it. */
    @Synchronized
    fun remove(context: Context, inUse: String?) {
        if (current(context) != null) write(context, ByteArray(0), inUse)
    }

    private fun write(context: Context, bytes: ByteArray, inUse: String?) {
        val dir = dir(context).apply { mkdirs() }
        val name = PREFIX + System.currentTimeMillis()
        val temp = File(dir, "upload.tmp")
        temp.writeBytes(bytes)
        if (!temp.renameTo(File(dir, name))) throw IOException("Could not save the frame")
        dir.list()?.forEach { if (it != name && it != inUse) File(dir, it).delete() }
    }

    private fun hasTransparency(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            if (row.any { it ushr 24 < 255 }) return true
        }
        return false
    }

    /** The centered part of a [width] x [height] photo with the frame's shape. */
    fun cropFor(width: Int, height: Int, frameWidth: Int, frameHeight: Int): Rect {
        var w = width
        var h = height
        if (width.toLong() * frameHeight > height.toLong() * frameWidth) {
            w = max(1, (height.toDouble() * frameWidth / frameHeight).roundToInt())
        } else {
            h = max(1, (width.toDouble() * frameHeight / frameWidth).roundToInt())
        }
        val left = (width - w) / 2
        val top = (height - h) / 2
        return Rect(left, top, left + w, top + h)
    }

    /**
     * Saves an edited copy of [photo] to the phone's gallery: with [filter] applied and/or [frameName]
     * on top. The photo itself isn't changed.
     */
    fun apply(
        context: Context, photo: Uri, frameName: String?, filter: PhotoFilter?, displayName: String,
    ): Uri {
        val frameFile = frameName?.let { file(context, it) }
        val frameInfo = frameName?.let { info(context, it) ?: throw IOException("The frame is gone") }

        // ImageDecoder applies the EXIF orientation, so this is the photo as it's seen
        val started = SystemClock.elapsedRealtime()
        val source = ImageDecoder.createSource(context.contentResolver, photo)
        var result = ImageDecoder.decodeBitmap(source) { decoder, header, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
            if (frameInfo != null) {
                decoder.crop = cropFor(
                    header.size.width, header.size.height, frameInfo.width, frameInfo.height
                )
            }
        }
        val decoded = SystemClock.elapsedRealtime()
        val temp = File.createTempFile("framed", ".jpg", context.cacheDir)
        try {
            // under the frame
            if (filter != null && filter.rgb !== PhotoFilters.NONE.rgb) result = FilterRender.render(result, filter)
            if (filter?.prop != null) FaceProps.apply(result, filter.prop)
            if (frameFile != null) {
                val frame = ImageDecoder.decodeBitmap(ImageDecoder.createSource(frameFile)) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                Canvas(result).drawBitmap(
                    frame, null, Rect(0, 0, result.width, result.height), Paint(Paint.FILTER_BITMAP_FLAG)
                )
                frame.recycle()
            }
            val drawn = SystemClock.elapsedRealtime()
            temp.outputStream().use {
                if (!result.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it)) {
                    throw IOException("Could not encode the framed photo")
                }
            }
            copyExif(context, photo, temp)
            return publish(context, temp, displayName).also {
                Log.i(
                    TAG, "${filter?.id ?: "no filter"}: opened in ${decoded - started} ms, " +
                        "drawn in ${drawn - decoded} ms, saved in ${SystemClock.elapsedRealtime() - drawn} ms"
                )
            }
        } finally {
            result.recycle()
            temp.delete()
        }
    }

    /** Only what the original has, so "remove EXIF after capture" holds for the copy too. */
    private fun copyExif(context: Context, from: Uri, to: File) {
        val source = context.contentResolver.openInputStream(from)?.use { ExifInterface(it) } ?: return
        val target = ExifInterface(to.path)
        var any = false
        for (tag in EXIF_TAGS) {
            val value = source.getAttribute(tag) ?: continue
            target.setAttribute(tag, value)
            any = true
        }
        if (any) target.saveAttributes()
    }

    private val EXIF_TAGS = listOf(
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
    )

    private fun publish(context: Context, jpeg: File, displayName: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, ALBUM)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create the framed photo")
        try {
            resolver.openOutputStream(uri)!!.use { out -> jpeg.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }
}
