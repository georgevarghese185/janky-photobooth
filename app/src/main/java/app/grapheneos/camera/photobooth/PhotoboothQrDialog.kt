package app.grapheneos.camera.photobooth

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.grapheneos.camera.R
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

object PhotoboothQrDialog {

    fun show(activity: Activity) = prepare(activity) { showCode(activity, it) }

    /** Runs [then] with the booth's address once it's ready. Else says what's missing, or asks for a password. */
    fun prepare(activity: Activity, then: (String) -> Unit) {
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
        Auth.init(activity.applicationContext)
        if (Auth.hasPassword()) then(url) else setPassword(activity) { then(url) }
    }

    private fun showCode(activity: Activity, url: String) {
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

        // enough of the fingerprint to compare with what the browser shows
        val fingerprint = runCatching { TlsCert.fingerprint().take(11) }.getOrNull()
        if (fingerprint != null) {
            layout.addView(TextView(activity).apply {
                text = activity.getString(R.string.photobooth_cert_fingerprint, fingerprint)
                textSize = 12f
                gravity = Gravity.CENTER
            })
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.photobooth_qr_title)
            .setView(layout)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.photobooth_reset_password) { _, _ -> confirmReset(activity) }
            .show()
    }

    private fun setPassword(activity: Activity, then: () -> Unit) {
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        fun field(hintId: Int) = EditText(activity).apply {
            setHint(hintId)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val password = field(R.string.photobooth_password_hint)
        val repeat = field(R.string.photobooth_password_repeat_hint)
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(TextView(activity).apply { setText(R.string.photobooth_set_password_message) })
            addView(password)
            addView(repeat)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.photobooth_set_password_title)
            .setView(layout)
            .setPositiveButton(R.string.photobooth_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        // replaces the default listener, so a bad entry keeps the dialog open
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pw = password.text.toString()
            when {
                pw.length < Auth.MIN_PASSWORD_LENGTH -> password.error = activity.getString(
                    R.string.photobooth_password_too_short, Auth.MIN_PASSWORD_LENGTH
                )
                pw != repeat.text.toString() ->
                    repeat.error = activity.getString(R.string.photobooth_password_mismatch)
                else -> {
                    Auth.setPassword(pw)
                    dialog.dismiss()
                    then()
                }
            }
        }
    }

    private fun confirmReset(activity: Activity) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.photobooth_reset_password)
            .setMessage(R.string.photobooth_reset_password_message)
            .setPositiveButton(R.string.photobooth_reset) { _, _ ->
                Auth.reset()
                show(activity)
            }
            .setNegativeButton(android.R.string.cancel, null)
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
