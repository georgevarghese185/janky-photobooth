package app.grapheneos.camera.photobooth

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlin.math.max

/** ContentResolver work for session photos. Runs on the calling (server) thread. */
object SessionPhotos {
    private const val THUMB_SIZE = 400
    private const val THUMB_QUALITY = 80

    private val thumbCache = object : LruCache<String, ByteArray>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }

    fun thumbnail(context: Context, photo: SessionPhoto): ByteArray {
        thumbCache[photo.id]?.let { return it }
        val bitmap = try {
            context.contentResolver.loadThumbnail(photo.uri, Size(THUMB_SIZE, THUMB_SIZE), null)
        } catch (e: IOException) {
            decodeScaled(context, photo.uri, THUMB_SIZE) // some SAF providers have no thumbnails
        }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, out)
        bitmap.recycle()
        return out.toByteArray().also { thumbCache.put(photo.id, it) }
    }

    /** The photo as a JPEG at most [size] pixels long. */
    fun scaled(context: Context, photo: SessionPhoto, size: Int): ByteArray {
        val bitmap = decodeScaled(context, photo.uri, size)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    private fun decodeScaled(context: Context, uri: Uri, size: Int): Bitmap {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val scale = size.toFloat() / max(w, h)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            if (scale < 1) {
                decoder.setTargetSize(max(1, (w * scale).toInt()), max(1, (h * scale).toInt()))
            }
        }
    }

    /** The stream and its length, which may be AssetFileDescriptor.UNKNOWN_LENGTH. */
    fun open(context: Context, photo: SessionPhoto): Pair<InputStream, Long> {
        val afd = context.contentResolver.openAssetFileDescriptor(photo.uri, "r")
            ?: throw FileNotFoundException(photo.id)
        // closing the stream closes the descriptor
        return afd.createInputStream() to afd.length
    }

    /** A SecurityException propagates and the session entry stays. */
    fun delete(context: Context, photo: SessionPhoto) {
        // the original first: it's the one that might be refused
        photo.originalUri?.let { deleteFile(context, it) }
        deleteFile(context, photo.uri)
        thumbCache.remove(photo.id)
        PhotoboothSession.remove(photo.id)
    }

    private fun deleteFile(context: Context, uri: Uri) {
        if (uri.authority == MediaStore.AUTHORITY) {
            // 0 rows means it's already gone, which is fine
            context.contentResolver.delete(uri, null, null)
        } else {
            try {
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            } catch (e: FileNotFoundException) {
                // already gone
            }
        }
    }
}
