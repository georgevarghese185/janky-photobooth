package app.grapheneos.camera.photobooth

import android.app.Activity
import android.app.Dialog
import android.content.IntentFilter
import android.content.Intent
import android.graphics.Color
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.grapheneos.camera.R
import kotlin.random.Random

/**
 * Booth mode: a dark, dim screen over the camera while it works for the tablet. It keeps the phone
 * cooler, saves the battery, and stray touches change nothing. Hold the screen to leave it.
 */
object PhotoboothStandby {
    private const val DIM = 0.01f
    private const val UPDATE_MS = 10_000L
    private const val LOW_BATTERY = 25

    private val main = Handler(Looper.getMainLooper())
    private var dialog: Dialog? = null

    fun show(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed || dialog?.isShowing == true) return
        val text = TextView(activity).apply {
            gravity = Gravity.CENTER
            textSize = 17f
        }
        val shown = Dialog(activity, android.R.style.Theme_Material_NoActionBar)
        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            addView(text, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            setOnLongClickListener {
                shown.dismiss()
                true
            }
        }
        shown.setContentView(root)
        shown.setCancelable(false) // Back must not end it by accident
        // the volume keys would take a photo
        shown.setOnKeyListener { _, code, _ ->
            code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_BACK
        }
        shown.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            attributes = attributes.apply { screenBrightness = DIM }
            WindowCompat.getInsetsController(this, decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        val update = object : Runnable {
            override fun run() {
                if (!shown.isShowing) return
                val battery = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
                val warn = level in 0..LOW_BATTERY && !plugged
                text.text = activity.getString(
                    if (warn) R.string.photobooth_standby_low else R.string.photobooth_standby, level
                )
                text.setTextColor(if (warn) 0xFFF16345.toInt() else 0xFF8A8482.toInt())
                // moves about, so nothing burns into the screen
                text.translationX = (Random.nextFloat() - 0.5f) * root.width * 0.2f
                text.translationY = (Random.nextFloat() - 0.5f) * root.height * 0.5f
                main.postDelayed(this, UPDATE_MS)
            }
        }
        shown.setOnDismissListener {
            main.removeCallbacks(update)
            if (dialog === shown) dialog = null
        }
        dialog = shown
        shown.show()
        root.post(update)
    }

    fun close() {
        dialog?.dismiss()
    }
}
