package app.grapheneos.camera

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidxc.exifinterface.media.ExifInterface
import app.grapheneos.camera.photobooth.PhotoFrame
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/** The photobooth's photo frame: storing it and putting it on a photo. */
@RunWith(AndroidJUnit4::class)
class PhotoFrameTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext

    // its own files dir, so the frame that's set up on the device is left alone
    private val root = File(target.cacheDir, "photo-frame-test").apply { deleteRecursively() }
    private val context: Context = object : ContextWrapper(target) {
        override fun getFilesDir() = root
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun photoIsCroppedToTheFramesShape() {
        // the frame is taller than the photo: the sides go
        assertEquals(Rect(1000, 0, 3000, 3000), PhotoFrame.cropFor(4000, 3000, 1000, 1500))
        // the frame is wider than the photo: top and bottom go
        assertEquals(Rect(0, 375, 4000, 2625), PhotoFrame.cropFor(4000, 3000, 1920, 1080))
        assertEquals(Rect(0, 0, 4000, 3000), PhotoFrame.cropFor(4000, 3000, 400, 300))
    }

    @Test
    fun unusableImagesAreRefused() {
        val opaque = encode(solid(40, 40, Color.RED), Bitmap.CompressFormat.PNG)
        val jpeg = encode(solid(40, 40, Color.RED), Bitmap.CompressFormat.JPEG)
        assertThrows(IllegalArgumentException::class.java) { PhotoFrame.set(context, opaque, null) }
        assertThrows(IllegalArgumentException::class.java) { PhotoFrame.set(context, jpeg, null) }
        assertNull(PhotoFrame.current(context))
    }

    @Test
    fun removingKeepsTheRunningSessionsFrame() {
        PhotoFrame.set(context, ring(100, 150), null)
        val name = PhotoFrame.current(context)!!
        Thread.sleep(5) // names are timestamps
        PhotoFrame.remove(context, name)
        assertNull(PhotoFrame.current(context))
        assertNotNull(PhotoFrame.info(context, name))
    }

    @Test
    fun frameIsDrawnOnACroppedCopy() {
        PhotoFrame.set(context, ring(100, 150), null)
        val photo = File(target.cacheDir, "photo-frame-test.jpg")
        photo.writeBytes(encode(solid(800, 600, Color.BLUE), Bitmap.CompressFormat.JPEG))
        ExifInterface(photo.path).apply {
            setAttribute(ExifInterface.TAG_DATETIME, "2026:01:02 03:04:05")
            saveAttributes()
        }

        val framed = PhotoFrame.apply(
            context, Uri.fromFile(photo), PhotoFrame.current(context)!!, filter = null, displayName = "PhotoFrameTest.jpg"
        )
        try {
            val result = target.contentResolver.openInputStream(framed)!!.use {
                BitmapFactory.decodeStream(it)
            }
            val exif = target.contentResolver.openInputStream(framed)!!.use { ExifInterface(it) }
            assertEquals("2026:01:02 03:04:05", exif.getAttribute(ExifInterface.TAG_DATETIME))
            assertEquals(400, result.width)
            assertEquals(600, result.height)
            assertTrue("the frame's border", Color.red(result.getPixel(5, 5)) > 200)
            assertTrue("the photo inside it", Color.blue(result.getPixel(200, 300)) > 200)
        } finally {
            target.contentResolver.delete(framed, null, null)
            photo.delete()
        }
    }

    @Test
    fun cameraSizedImagesFitInMemory() {
        PhotoFrame.set(context, ring(3000, 4000), null)
        val photo = File(target.cacheDir, "photo-frame-test.jpg")
        photo.writeBytes(encode(solid(4080, 3072, Color.BLUE), Bitmap.CompressFormat.JPEG))

        val start = System.currentTimeMillis()
        val framed = PhotoFrame.apply(
            context, Uri.fromFile(photo), PhotoFrame.current(context)!!, filter = null, displayName = "PhotoFrameTest.jpg"
        )
        Log.i("PhotoFrameTest", "12 MP took ${System.currentTimeMillis() - start} ms")
        target.contentResolver.delete(framed, null, null)
        photo.delete()
    }

    private fun solid(width: Int, height: Int, color: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    /** A red border around a transparent middle. */
    private fun ring(width: Int, height: Int): ByteArray {
        val bitmap = solid(width, height, Color.RED)
        Canvas(bitmap).apply {
            clipRect(10, 10, width - 10, height - 10)
            drawColor(Color.TRANSPARENT, android.graphics.BlendMode.CLEAR)
        }
        return encode(bitmap, Bitmap.CompressFormat.PNG)
    }

    private fun encode(bitmap: Bitmap, format: Bitmap.CompressFormat) =
        ByteArrayOutputStream().also { bitmap.compress(format, 95, it) }.toByteArray()
}
