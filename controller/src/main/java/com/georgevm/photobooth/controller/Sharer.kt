package com.georgevm.photobooth.controller

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

/**
 * Lets the host's gallery use Android's share menu, which web pages can't open in an app like this.
 * The page calls begin(), then add() per photo, then send(). Copies only live in the cache until the
 * next time. Called on the WebView's own thread.
 */
class Sharer(private val activity: Activity) {
    private val folder = File(activity.cacheDir, "shared")
    private val namePattern = Regex("[A-Za-z0-9_-]{1,80}\\.jpg")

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
        if (!namePattern.matches(name)) return false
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
            .map { FileProvider.getUriForFile(activity, activity.packageName + ".files", it) }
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

    private fun open(intent: Intent) {
        activity.runOnUiThread {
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
