package app.grapheneos.camera.photobooth

import android.content.Context
import android.content.SharedPreferences
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import app.grapheneos.camera.CameraMode
import app.grapheneos.camera.ui.activities.MainActivity
import org.json.JSONArray
import org.json.JSONObject

/**
 * The host's brightness and white balance. The camera itself applies them, so the preview and the
 * photos get the same. Everything on automatic leaves the camera as the app sets it up.
 */
@Suppress("DEPRECATION") // Camera2CameraControl: its replacement is new in CameraX 1.7
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
object CameraLook {
    private const val TAG = "CameraLook"
    private const val PREFS = "photobooth_settings"
    private const val KEY_WHITE = "whiteBalance"
    private const val KEY_LOCK = "whiteBalanceLock"
    private const val KEY_BRIGHTNESS = "brightness"
    private const val AUTO = "auto"
    private const val SETTLE_MS = 2500L // for automatic white balance, before it's held

    /** The camera's presets, by what they do to the picture: made for bluer light, they make it warmer. */
    private val WHITES = linkedMapOf(
        AUTO to CaptureRequest.CONTROL_AWB_MODE_AUTO,
        "coolest" to CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
        "cool" to CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
        "neutral" to CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
        "warm" to CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
        "warmest" to CaptureRequest.CONTROL_AWB_MODE_SHADE,
    )

    private val main = Handler(Looper.getMainLooper())
    private var prefs: SharedPreferences? = null

    @Volatile private var white = AUTO
    @Volatile private var lock = false
    @Volatile private var brightness = 0 // in the camera's own steps

    /** What the camera in use can do. Null while there's none. */
    private class Abilities(
        val camera: Camera, val whites: List<String>, val canLock: Boolean, val min: Int, val max: Int, val step: Double,
    )

    @Volatile private var abilities: Abilities? = null

    private val holdNow = Runnable { applyWhite(hold = true) }

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        white = p.getString(KEY_WHITE, null)?.takeIf { it in WHITES } ?: AUTO
        lock = p.getBoolean(KEY_LOCK, false)
        brightness = p.getInt(KEY_BRIGHTNESS, 0)
    }

    /** Called on the main thread whenever the app has set up a camera, which forgets these settings. */
    fun attach(activity: MainActivity, mode: CameraMode, camera: Camera?) {
        main.removeCallbacks(holdNow)
        abilities = null
        if (camera == null || mode != CameraMode.CAMERA || activity.javaClass != MainActivity::class.java) return
        try {
            val info = Camera2CameraInfo.from(camera.cameraInfo)
            val modes = info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
            val exposure = camera.cameraInfo.exposureState
            val range = exposure.exposureCompensationRange
            abilities = Abilities(
                camera,
                WHITES.filter { it.key == AUTO || it.value in modes }.keys.toList(),
                info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true,
                if (exposure.isExposureCompensationSupported) range.lower else 0,
                if (exposure.isExposureCompensationSupported) range.upper else 0,
                exposure.exposureCompensationStep.toDouble(),
            )
        } catch (e: RuntimeException) { // these settings are extras: the camera has to go on
            Log.w(TAG, "Can't adjust this camera", e)
            return
        }
        if (brightness != 0) applyBrightness()
        if (white != AUTO) applyWhite(hold = false)
        else if (lock) main.postDelayed(holdNow, SETTLE_MS)
    }

    /** From a server thread. Takes any of "white", "lock" and "brightness". */
    fun set(change: JSONObject) {
        if (change.has("white")) {
            white = change.getString("white").takeIf { it in WHITES } ?: throw IllegalArgumentException("Unknown white balance")
            lock = false // only automatic white balance drifts
        }
        if (change.has("lock")) lock = change.getBoolean("lock") && white == AUTO
        if (change.has("brightness")) {
            brightness = change.getInt("brightness")
            abilities?.let { brightness = brightness.coerceIn(it.min, it.max) }
        }
        prefs?.edit()?.putString(KEY_WHITE, white)?.putBoolean(KEY_LOCK, lock)?.putInt(KEY_BRIGHTNESS, brightness)?.apply()
        main.post {
            main.removeCallbacks(holdNow)
            if (change.has("brightness")) applyBrightness()
            if (change.has("white") || change.has("lock")) applyWhite(hold = lock)
        }
    }

    private fun applyBrightness() {
        val a = abilities ?: return
        if (a.min == a.max) return
        try {
            a.camera.cameraControl.setExposureCompensationIndex(brightness.coerceIn(a.min, a.max))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not set the brightness", e)
        }
    }

    private fun applyWhite(hold: Boolean) {
        val a = abilities ?: return
        try {
            val options = CaptureRequestOptions.Builder()
            if (white != AUTO && white in a.whites) {
                options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, WHITES.getValue(white))
            } else if (hold && a.canLock) {
                options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
            }
            // replaces what was set before, so nothing means automatic
            Camera2CameraControl.from(a.camera.cameraControl).setCaptureRequestOptions(options.build())
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not set the white balance", e)
        }
    }

    fun toJson(): JSONObject {
        val a = abilities
        return JSONObject()
            .put("ready", a != null)
            .put("white", white)
            .put("lock", lock)
            .put("brightness", brightness)
            .put("whites", JSONArray(a?.whites ?: listOf(AUTO)))
            .put("canLock", a?.canLock ?: false)
            .put("min", a?.min ?: 0)
            .put("max", a?.max ?: 0)
            .put("step", a?.step ?: 0.0)
    }
}
