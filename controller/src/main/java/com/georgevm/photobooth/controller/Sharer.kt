package com.georgevm.photobooth.controller

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import java.io.File
import java.io.IOException

/**
 * What the booth's pages can ask of this app: Android's share menu and the host's lock.
 *
 * The page calls begin(), then add() per photo, then send(). Copies only live in the cache until the
 * next time. Called on the WebView's own thread.
 */
class Sharer(
    private val activity: Activity,
    private val lock: HostLock,
    private val tablet: TabletLock,
) {
    private val folder = SharedPhotos.folder(activity)

    fun clear() {
        folder.deleteRecursively()
    }

    @JavascriptInterface
    fun begin() {
        clear()
        folder.mkdirs()
    }

    @JavascriptInterface
    fun add(name: String, base64: String): Boolean {
        if (!SharedPhotos.NAME.matches(name)) return false
        return try {
            File(folder, name).writeBytes(Base64.decode(base64, Base64.DEFAULT))
            true
        } catch (e: IOException) {
            Log.w(TAG, "Could not keep the photo", e)
            false
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    @JavascriptInterface
    fun send() {
        val photos = folder.listFiles().orEmpty().sorted()
            .map { SharedPhotos.uri(activity, it.name) }
        if (photos.isEmpty()) return
        val intent = if (photos.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, photos[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(photos))
        }
        intent.type = "image/jpeg"
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri(null, photos[0]).apply { photos.drop(1).forEach { addItem(ClipData.Item(it)) } }
        open(intent)
    }

    @JavascriptInterface
    fun shareText(text: String) = open(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text))

    @JavascriptInterface
    fun park() = lock.park()

    @JavascriptInterface
    fun setKiosk(on: Boolean) = activity.runOnUiThread { tablet.set(on) }

    @JavascriptInterface
    fun unlock() = activity.runOnUiThread { lock.unlock() }

    private fun open(intent: Intent) {
        activity.runOnUiThread {
            tablet.lift()
            try {
                activity.startActivity(Intent.createChooser(intent, activity.getString(R.string.share_title)))
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "Nothing to share with", e)
            }
        }
    }

    private companion object {
        const val TAG = "Sharer"
    }
}
