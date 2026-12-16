package app.grapheneos.camera.photobooth

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.grapheneos.camera.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

object PhotoboothQrDialog {

    fun show(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 37 &&
            activity.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
        ) {
            message(activity, R.string.photobooth_no_local_network_permission)
            return
        }
        val port = PhotoboothService.currentPort
        if (port == null) {
            message(activity, R.string.photobooth_server_not_running)
            return
        }
        val url = NetworkInfo.serverUrl(port)
        if (url == null) {
            message(activity, R.string.photobooth_no_network)
            return
        }
        val dm = activity.resources.displayMetrics
        val sizePx = (minOf(dm.widthPixels, dm.heightPixels) * 0.7f).toInt()
        val pad = (16 * dm.density).toInt()

        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, 0)
        }
        layout.addView(ImageView(activity).apply {
            setImageBitmap(qrBitmap(url, sizePx))
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
        })
        layout.addView(TextView(activity).apply {
            text = url
            textSize = 18f
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.photobooth_qr_title)
            .setView(layout)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun message(activity: Activity, resId: Int) {
        MaterialAlertDialogBuilder(activity)
            .setMessage(resId)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(
            text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 2)
        )
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                pixels[y * w + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
