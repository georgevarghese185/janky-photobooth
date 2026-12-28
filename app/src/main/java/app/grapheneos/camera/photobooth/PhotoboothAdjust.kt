package app.grapheneos.camera.photobooth

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import app.grapheneos.camera.BuildConfig
import app.grapheneos.camera.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * [CameraLook] on the camera phone: a panel over the bottom of the camera screen, so the picture stays
 * in view while it changes. The host page has the same settings.
 */
object PhotoboothAdjust {
    private const val BUTTON_TAG = "photobooth_adjust_button"
    private const val PANEL = 0xF0191615.toInt()
    private const val QUIET = 0xFF38302E.toInt()
    private const val CHOSEN = 0xFF4FA787.toInt()

    private val NAMES = mapOf(
        "auto" to R.string.photobooth_white_auto,
        "coolest" to R.string.photobooth_white_coolest,
        "cool" to R.string.photobooth_white_cool,
        "neutral" to R.string.photobooth_white_neutral,
        "warm" to R.string.photobooth_white_warm,
        "warmest" to R.string.photobooth_white_warmest,
    )

    private var dialog: Dialog? = null

    /** Under the Host button, in builds made for a booth. */
    fun addButton(activity: ComponentActivity) {
        if (BuildConfig.DEFAULT_DRIVE_CLIENT_ID.isEmpty()) return
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        if (content.findViewWithTag<MaterialButton>(BUTTON_TAG) != null) return
        val density = activity.resources.displayMetrics.density
        val button = MaterialButton(activity).apply {
            tag = BUTTON_TAG
            setText(R.string.photobooth_adjust)
            backgroundTintList = ColorStateList.valueOf(PANEL)
            setTextColor(Color.WHITE)
            setOnClickListener { show(activity) }
        }
        content.addView(
            button,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END
            ).apply {
                topMargin = (100 * density).toInt()
                marginEnd = (16 * density).toInt()
            }
        )
    }

    /** MainActivity.onDestroy */
    fun close() {
        dialog?.dismiss()
    }

    private fun show(activity: ComponentActivity) {
        if (activity.isFinishing || activity.isDestroyed || dialog?.isShowing == true) return
        val look = CameraLook.toJson()
        if (!look.getBoolean("ready")) {
            Toast.makeText(activity, R.string.photobooth_adjust_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        val shown = Dialog(activity)
        shown.requestWindowFeature(Window.FEATURE_NO_TITLE)
        shown.setContentView(panel(activity, look) { shown.dismiss() })
        // the volume keys would change the volume
        shown.setOnKeyListener { _, code, _ ->
            code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
        }
        shown.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND) // it would hide what changes
            setGravity(Gravity.BOTTOM)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        shown.setOnDismissListener { dialog = null }
        dialog = shown
        shown.show()
    }

    private fun panel(activity: ComponentActivity, look: JSONObject, done: () -> Unit): View {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        fun text(label: Int, size: Float) = TextView(activity).apply {
            if (label != 0) setText(label)
            textSize = size
            setTextColor(Color.WHITE)
        }
        fun wide(height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
        fun share() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
            background = GradientDrawable().apply {
                setColor(PANEL)
                cornerRadius = 24 * density
            }
        }

        val darkest = look.getInt("min")
        val brightest = look.getInt("max")
        val step = look.getDouble("step")
        val amount = text(0, 15f)
        val bar = SeekBar(activity).apply {
            max = brightest - darkest
            contentDescription = activity.getString(R.string.photobooth_adjust_brightness)
        }
        if (brightest > darkest) {
            root.addView(LinearLayout(activity).apply {
                addView(text(R.string.photobooth_adjust_brightness, 16f), share())
                addView(amount)
            }, wide())
            root.addView(bar, wide(dp(48)))
        }

        val whites = look.getJSONArray("whites")
        val buttons = LinkedHashMap<String, MaterialButton>()
        if (whites.length() > 1) {
            root.addView(text(R.string.photobooth_adjust_white, 16f), wide())
            val row = LinearLayout(activity)
            for (i in 0 until whites.length()) {
                val white = whites.getString(i)
                val button = MaterialButton(activity).apply {
                    setText(NAMES.getValue(white))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f) // six of them have to fit
                    setTextColor(Color.WHITE)
                    maxLines = 1
                    letterSpacing = 0f
                    minWidth = 0
                    minimumWidth = 0
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = dp(12)
                    setPadding(0, 0, 0, 0)
                }
                buttons[white] = button
                row.addView(button, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    if (i > 0) marginStart = dp(4)
                })
            }
            root.addView(row, wide().apply { topMargin = dp(8) })
        }

        val hold = MaterialSwitch(activity).apply {
            setText(R.string.photobooth_adjust_hold)
            textSize = 16f
            setTextColor(Color.WHITE)
        }
        if (look.getBoolean("canLock")) root.addView(hold, wide(dp(56)).apply { topMargin = dp(4) })

        var filling = false
        fun fill() {
            filling = true
            val now = CameraLook.toJson()
            val brightness = now.getInt("brightness")
            bar.progress = brightness - darkest
            val ev = brightness * step
            amount.text = if (abs(ev) < 0.05) activity.getString(R.string.photobooth_adjust_normal)
                else String.format(Locale.getDefault(), "%+.1f", ev)
            val white = now.getString("white")
            for ((id, button) in buttons) {
                button.backgroundTintList = ColorStateList.valueOf(if (id == white) CHOSEN else QUIET)
                button.isSelected = id == white
            }
            hold.isChecked = now.getBoolean("lock")
            hold.isEnabled = white == "auto" // the others don't drift
            hold.alpha = if (hold.isEnabled) 1f else 0.4f
            filling = false
        }
        fun change(change: JSONObject) {
            CameraLook.set(change)
            fill()
        }

        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) change(JSONObject().put("brightness", progress + darkest))
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
        for ((id, button) in buttons) button.setOnClickListener { change(JSONObject().put("white", id)) }
        hold.setOnCheckedChangeListener { _, on -> if (!filling) change(JSONObject().put("lock", on)) }

        fun action(label: Int, run: () -> Unit) = MaterialButton(activity).apply {
            setText(label)
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(QUIET)
            setOnClickListener { run() }
        }
        root.addView(LinearLayout(activity).apply {
            addView(action(R.string.photobooth_adjust_reset) {
                change(JSONObject().put("white", "auto").put("lock", false).put("brightness", 0))
            }, share())
            addView(action(R.string.photobooth_setup_close, done), share().apply { marginStart = dp(8) })
        }, wide().apply { topMargin = dp(4) })
        fill()
        return root
    }
}
