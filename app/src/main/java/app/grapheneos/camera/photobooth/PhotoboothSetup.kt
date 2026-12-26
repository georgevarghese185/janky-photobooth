package app.grapheneos.camera.photobooth

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import app.grapheneos.camera.BuildConfig
import app.grapheneos.camera.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.Executors

/**
 * The operator's checklist on the phone: Wi-Fi, Google Drive, tablet. It keeps itself up to date
 * while it's open. State is only touched on the main thread, except where noted.
 */
object PhotoboothSetup {
    private const val TAG = "PhotoboothSetup"
    private const val REFRESH_MS = 1000L
    private const val RECHECK_MS = 30_000L
    private const val TABLET_GONE_MS = 10_000L

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var openedItself = false
    private var dialog: AlertDialog? = null

    /** Null until Google has answered. A saved sign-in alone doesn't show that it still works. */
    private var driveWorks: Boolean? = null
    private var driveMessage: String? = null
    private var checking = false
    private var checkedAt = 0L

    @Volatile
    private var tabletSeenAt = 0L

    /** Called from the server's threads whenever a signed-in controller asks for the status. */
    fun tabletSeen() {
        tabletSeenAt = SystemClock.elapsedRealtime()
    }

    val tabletConnected: Boolean
        get() = tabletSeenAt.let { it != 0L && SystemClock.elapsedRealtime() - it < TABLET_GONE_MS }

    /** Once per app start, in builds made for a booth. */
    fun shouldOpenItself(activity: Activity): Boolean {
        if (openedItself || BuildConfig.DEFAULT_DRIVE_CLIENT_ID.isEmpty()) return false
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return false
        openedItself = true
        return true
    }

    fun show(activity: ComponentActivity) {
        if (activity.isFinishing || activity.isDestroyed || dialog?.isShowing == true) return
        Auth.init(activity.applicationContext)
        Drive.init(activity.applicationContext)
        driveWorks = null
        driveMessage = null
        checkedAt = 0L

        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val rows = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val wifi = Row(activity, rows, R.string.photobooth_setup_wifi)
        val drive = Row(activity, rows, R.string.photobooth_setup_drive)
        val tablet = Row(activity, rows, R.string.photobooth_setup_tablet)
        rows.addView(
            MaterialButton(activity).apply {
                setText(R.string.photobooth_setup_host)
                textSize = 17f
                minHeight = (60 * density).toInt()
                setOnClickListener {
                    dialog?.dismiss()
                    PhotoboothHost.open(activity)
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = pad / 2 }
        )
        rows.addView(TextView(activity).apply {
            text = activity.getString(R.string.photobooth_setup_version, BuildConfig.BOOTH_VERSION)
            textSize = 12f
        })

        var ready = false
        val shown = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.photobooth_setup_title)
            .setView(ScrollView(activity).apply { addView(rows) })
            .setPositiveButton(R.string.photobooth_setup_close) { _, _ -> if (ready) PhotoboothStandby.show(activity) }
            .show()
        dialog = shown

        val refresh = object : Runnable {
            override fun run() {
                if (activity.isDestroyed || !shown.isShowing) return
                ready = listOf(
                    showWifi(activity, wifi), showDrive(activity, drive), showTablet(activity, tablet)
                ).all { it }
                shown.setTitle(if (ready) R.string.photobooth_setup_ready else R.string.photobooth_setup_title)
                shown.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setText(if (ready) R.string.photobooth_setup_start else R.string.photobooth_setup_close)
                main.postDelayed(this, REFRESH_MS)
            }
        }
        shown.setOnDismissListener {
            main.removeCallbacks(refresh)
            if (dialog === shown) dialog = null
        }
        refresh.run()
    }

    private fun showWifi(activity: Activity, row: Row): Boolean {
        val ok = NetworkInfo.lanIpv4() != null
        if (ok) row.set(Mark.OK, activity.getString(R.string.photobooth_setup_wifi_ok))
        else row.set(
            Mark.TODO, activity.getString(R.string.photobooth_setup_wifi_missing), R.string.photobooth_setup_wifi_open
        ) { open(activity, Intent(Settings.ACTION_WIFI_SETTINGS)) }
        return ok
    }

    private fun showDrive(activity: Activity, row: Row): Boolean {
        val state = Drive.toJson()
        when (state.getString("state")) {
            "pending" -> {
                driveWorks = null
                driveMessage = null
                checkedAt = 0L
                val code = state.getString("userCode")
                val url = state.getString("verificationUrl")
                row.set(
                    Mark.BUSY, activity.getString(R.string.photobooth_setup_drive_code, code),
                    R.string.photobooth_setup_drive_open
                ) {
                    activity.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("Google code", code))
                    open(activity, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            }
            "connected" -> {
                if (!checking && (checkedAt == 0L || SystemClock.elapsedRealtime() - checkedAt > RECHECK_MS)) checkDrive()
                val email = if (state.isNull("email")) "" else state.getString("email")
                when (driveWorks) {
                    null -> row.set(Mark.BUSY, activity.getString(R.string.photobooth_setup_drive_checking))
                    true -> row.set(Mark.OK, activity.getString(R.string.photobooth_setup_drive_ok, email))
                    false -> row.set(
                        Mark.TODO, driveMessage.orEmpty(), R.string.photobooth_setup_retry
                    ) {
                        driveWorks = null
                        checkedAt = 0L
                    }
                }
            }
            else -> {
                driveWorks = null
                checkedAt = 0L
                val problem = driveMessage ?: if (state.isNull("error")) null else state.getString("error")
                row.set(
                    if (checking) Mark.BUSY else Mark.TODO,
                    problem ?: activity.getString(R.string.photobooth_setup_drive_missing),
                    R.string.photobooth_setup_drive_connect,
                ) { connectDrive() }
            }
        }
        return driveWorks == true
    }

    private fun showTablet(activity: Activity, row: Row): Boolean {
        val ok = tabletConnected
        val text = when {
            ok -> R.string.photobooth_setup_tablet_ok
            Auth.hasPassword() -> R.string.photobooth_setup_tablet_missing
            else -> R.string.photobooth_setup_tablet_password
        }
        val action = if (Auth.hasPassword()) R.string.photobooth_setup_tablet_qr else R.string.photobooth_set_password_title
        row.set(if (ok) Mark.OK else Mark.TODO, activity.getString(text), action) { PhotoboothQrDialog.show(activity) }
        return ok
    }

    /** With no arguments it uses the saved client, or the one this build came with. */
    private fun connectDrive() = onWorker { Drive.connect("", "") }

    private fun checkDrive() = onWorker { Drive.finishSetup() }

    /** Runs one Drive call. Its error, if any, ends up in [driveMessage]. */
    private fun onWorker(call: () -> Unit) {
        if (checking) return
        checking = true
        worker.execute {
            val problem = try {
                call()
                null
            } catch (e: DriveException) {
                e.message ?: "Google Drive failed"
            } catch (e: Exception) {
                Log.e(TAG, "Drive call failed", e)
                "Google Drive failed, try again"
            }
            main.post {
                checking = false
                checkedAt = SystemClock.elapsedRealtime()
                driveMessage = problem
                driveWorks = problem == null
            }
        }
    }

    private fun open(activity: Activity, intent: Intent) {
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Nothing can open this", e)
        }
    }

    private enum class Mark(val text: String, val color: Int) {
        OK("✓", 0xFF1FAE97.toInt()), TODO("!", 0xFFF16345.toInt()), BUSY("…", 0xFF9A8F8C.toInt())
    }

    private class Row(activity: Activity, parent: ViewGroup, titleId: Int) {
        private val density = activity.resources.displayMetrics.density
        private val mark = TextView(activity).apply {
            textSize = 26f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams((40 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        private val detail = TextView(activity).apply {
            textSize = 15f
            setTextIsSelectable(false)
        }
        private val button = MaterialButton(activity)

        init {
            val column = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(activity).apply {
                    setText(titleId)
                    textSize = 18f
                })
                addView(detail)
                addView(
                    button,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                )
            }
            parent.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (10 * density).toInt(), 0, (10 * density).toInt())
                addView(mark)
                addView(column)
            })
        }

        fun set(state: Mark, text: String, actionId: Int? = null, action: () -> Unit = {}) {
            mark.text = state.text
            mark.setTextColor(state.color)
            if (detail.text.toString() != text) detail.text = text
            button.visibility = if (actionId == null || state == Mark.OK) View.GONE else View.VISIBLE
            if (actionId != null) button.setText(actionId)
            button.setOnClickListener { action() }
        }
    }
}
