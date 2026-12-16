# Phase 1 Implementation: Rename + LAN server + QR

Step-by-step instructions for Phase 1 of [PLAN.md](../../PLAN.md). Read [CLAUDE.md](../../CLAUDE.md) and [PHOTOBOOTH.md](../../PHOTOBOOTH.md) first.

**Goal:** the phone runs a plain-HTTP server in a foreground service. The camera settings panel has a "Photobooth" row that shows the server URL as a QR code. The tablet scans it and gets a placeholder page that polls `/api/status`.

**Out of scope for Phase 1:** HTTPS, auth, camera streaming, capture. Don't add them yet.

## Decisions already made (don't revisit)
- **HTTP server:** NanoHTTPD `2.3.1` (`org.nanohttpd:nanohttpd`, package `fi.iki.elonen`).
- **Server lifecycle:** the server starts automatically whenever the plain `MainActivity` resumes. It stops through the notification's "Stop" action or when the app's task is removed from recents.
- **QR entry point:** a new row in the existing settings panel (`res/layout/settings.xml`), not a new icon on the camera screen.
- **Finding the IP:** enumerate `java.net.NetworkInterface`. Do **not** add `ACCESS_NETWORK_STATE`. The manifest removes it on purpose, so leave that `tools:node="remove"` line alone.
- **Port:** try the port saved in prefs. If there is none, or it's busy, bind port 0 and save the port the OS picks.
- **Variants:** the service and QR row exist only for the plain `MainActivity`, not for its subclasses (`SecureMainActivity`, `CaptureActivity`, `SecureCaptureActivity`, `VideoOnlyActivity`, `VideoCaptureActivity`). Check with `javaClass == MainActivity::class.java`.

## Files at a glance
| File | Change |
|---|---|
| `app/build.gradle.kts` | applicationId, app names, nanohttpd dependency |
| `gradle/libs.versions.toml` | nanohttpd version and library entry |
| `gradle/verification-metadata.xml` | regenerated (don't hand-edit) |
| `app/src/main/AndroidManifest.xml` | permissions and `<service>` |
| `app/src/main/res/values/strings.xml` | new strings |
| `app/src/main/res/drawable/ic_photobooth_notification.xml` | new: notification icon |
| `app/src/main/res/layout/settings.xml` | new "Photobooth" row |
| `app/src/main/assets/web/index.html` | new: placeholder page |
| `app/src/main/java/app/grapheneos/camera/photobooth/NetworkInfo.kt` | new |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothServer.kt` | new |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothService.kt` | new |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothQrDialog.kt` | new |
| `app/src/main/java/app/grapheneos/camera/ui/SettingsDialog.kt` | wire up the row |
| `app/src/main/java/app/grapheneos/camera/ui/activities/MainActivity.kt` | start the service, set the foreground flag, notification permission |
| `app/src/main/java/app/grapheneos/camera/App.kt` | keep the screen on while the server runs |

Keep edits to existing upstream files minimal. Put the new logic in the `photobooth` package.

---

## Step 1: Rename the app

In `app/build.gradle.kts`:
1. In `defaultConfig`, change `applicationId = "app.grapheneos.camera"` to `applicationId = "com.georgevm.janky_photobooth"`.
2. **Don't** change `namespace = "app.grapheneos.camera"`. Java/Kotlin packages stay as they are.
3. In the `release` build type, change `resValue("string", "app_name", "Camera")` to `resValue("string", "app_name", "Janky Photobooth")`.
4. In the `debug` build type, change `resValue("string", "app_name", "Camera d")` to `resValue("string", "app_name", "Janky Photobooth d")`.
5. Leave `applicationIdSuffix` (`.dev`, `.play`), signing configs and versions unchanged.

The app now installs alongside upstream GrapheneOS Camera instead of replacing it.

## Step 2: Add the NanoHTTPD dependency

In `gradle/libs.versions.toml`:
- under `[versions]`, add `nanohttpd = "2.3.1"`;
- under `[libraries]`, add `nanohttpd = { module = "org.nanohttpd:nanohttpd", version.ref = "nanohttpd" }`.

In `app/build.gradle.kts` `dependencies { }`, add `implementation(libs.nanohttpd)` after `implementation(libs.zxing.core)`.

Dependency verification is on, so regenerate the metadata from the repo root:
```powershell
.\gradlew.bat --write-verification-metadata sha256 build
```
Check that the `gradle/verification-metadata.xml` diff only adds `org.nanohttpd` entries. Commit it along with the code.

## Step 3: Manifest

In `app/src/main/AndroidManifest.xml`:

1. Add these with the other `<uses-permission>` lines:
   ```xml
   <uses-permission android:name="android.permission.INTERNET"/>
   <uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
   <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE"/>
   ```
   `WAKE_LOCK` and `POST_NOTIFICATIONS` are already declared. The Wi-Fi lock needs only `WAKE_LOCK`.

2. Update the comment above the `ACCESS_NETWORK_STATE` removal. Its last clause ("the app has no INTERNET permission to pair it with") is no longer true. Change it to say the app now has `INTERNET` for the LAN server, but finds its IP through `NetworkInterface`, so it still doesn't need `ACCESS_NETWORK_STATE`. Keep the `tools:node="remove"` line.

3. Inside `<application>`, after the last `<activity>`, add:
   ```xml
   <!-- Janky Photobooth: LAN HTTP server the tablet controller talks to -->
   <service
       android:name=".photobooth.PhotoboothService"
       android:exported="false"
       android:stopWithTask="true"
       android:foregroundServiceType="specialUse">
       <property
           android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
           android:value="Local-network HTTP server that lets a tablet on the same Wi-Fi control the camera as a photobooth"/>
   </service>
   ```
   Why `specialUse`: targetSdk 37 requires a type, `dataSync` is capped at 6 hours on Android 15+, and `connectedDevice` needs extra permissions.

## Step 4: Strings and notification icon

Append to `app/src/main/res/values/strings.xml`, before `</resources>`:
```xml
<!-- Janky Photobooth -->
<string name="photobooth">Photobooth</string>
<string name="photobooth_show_qr">Show tablet QR</string>
<string name="photobooth_qr_title">Scan with the tablet</string>
<string name="photobooth_no_network">Not connected to Wi-Fi. Connect the phone to the same Wi-Fi as the tablet.</string>
<string name="photobooth_server_not_running">The photobooth server isn\'t running yet. Try again in a moment.</string>
<string name="photobooth_notification_channel">Photobooth server</string>
<string name="photobooth_notification_title">Photobooth server running</string>
<string name="photobooth_notification_stop">Stop</string>
```

Create `app/src/main/res/drawable/ic_photobooth_notification.xml`, a monochrome camera glyph for the status bar:
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="24"
    android:viewportHeight="24">
    <path
        android:fillColor="#FFFFFFFF"
        android:pathData="M12,12m-3.2,0a3.2,3.2 0,1 1,6.4 0a3.2,3.2 0,1 1,-6.4 0"/>
    <path
        android:fillColor="#FFFFFFFF"
        android:pathData="M9,2L7.17,4H4c-1.1,0 -2,0.9 -2,2v12c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V6c0,-1.1 -0.9,-2 -2,-2h-3.17L15,2H9zM12,17c-2.76,0 -5,-2.24 -5,-5s2.24,-5 5,-5 5,2.24 5,5 -2.24,5 -5,5z"/>
</vector>
```

## Step 5: `NetworkInfo.kt`

Create `app/src/main/java/app/grapheneos/camera/photobooth/NetworkInfo.kt`. It picks the LAN IPv4 address that the tablet can reach.

```kotlin
package app.grapheneos.camera.photobooth

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkInfo {

    // Lower rank = preferred. Mobile-data and VPN interfaces are excluded: the tablet can't reach them.
    private fun rank(name: String): Int? = when {
        name.startsWith("wlan") -> 0
        name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> 1 // phone is the hotspot
        name.startsWith("eth") -> 2
        name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") ||
            name.startsWith("dummy") || name.startsWith("v4-") -> null
        else -> 3
    }

    /** The phone's LAN IPv4 address, or null if it has none. Call it fresh each time; the IP can change. */
    fun lanIpv4(): String? {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList() ?: return null
        } catch (e: Exception) {
            return null
        }
        return interfaces
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .mapNotNull { iface ->
                val r = rank(iface.name) ?: return@mapNotNull null
                val addr = iface.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    ?: return@mapNotNull null
                r to addr.hostAddress
            }
            .minByOrNull { it.first }
            ?.second
    }

    /** "http://<ip>:<port>/", or null when there is no LAN IP. */
    fun serverUrl(port: Int): String? = lanIpv4()?.let { "http://$it:$port/" }
}
```

## Step 6: `PhotoboothServer.kt`

Create `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothServer.kt`.

Requirements:
- Extends `fi.iki.elonen.NanoHTTPD`. Construct it with the port only, so it binds all interfaces.
- `serve()` runs on NanoHTTPD worker threads. Use only `applicationContext` and thread-safe calls; don't touch views or `CamConfig`.
- Routes, `GET` only (anything else returns `405`):
  - `/` and `/index.html` return the bytes of `assets/web/index.html`, as `text/html; charset=utf-8`.
  - `/api/status` returns JSON (fields below), as `application/json; charset=utf-8`, with header `Cache-Control: no-store`.
  - Anything else returns `404` with a `text/plain` "Not found".
- Serve assets by explicit route only, not by mapping arbitrary paths. That rules out path traversal.
- Wrap each handler in try/catch: on an exception, log it with `Log.e` and return `500`.

`/api/status` JSON (use `org.json.JSONObject`):
| field | value |
|---|---|
| `app` | `"Janky Photobooth"` |
| `version` | `BuildConfig.VERSION_NAME` (import `app.grapheneos.camera.BuildConfig`) |
| `uptimeSec` | seconds since this server instance started (`SystemClock.elapsedRealtime()` diff) |
| `ip` | `NetworkInfo.lanIpv4()` or `JSONObject.NULL` |
| `port` | `listeningPort` |
| `batteryPercent` | `BatteryManager.getIntProperty(BATTERY_PROPERTY_CAPACITY)` |
| `charging` | `BatteryManager.isCharging` |
| `cameraInForeground` | `PhotoboothService.cameraInForeground` |
| `serverTimeMs` | `System.currentTimeMillis()` |

Sketch:
```kotlin
package app.grapheneos.camera.photobooth

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import app.grapheneos.camera.BuildConfig
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject

class PhotoboothServer(private val context: Context, port: Int) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "PhotoboothServer"
        private const val MIME_HTML = "text/html; charset=utf-8"
        private const val MIME_JSON = "application/json; charset=utf-8"
    }

    private val startedAt = SystemClock.elapsedRealtime()

    override fun serve(session: IHTTPSession): Response {
        if (session.method != Method.GET) {
            return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "Method not allowed")
        }
        return try {
            when (session.uri) {
                "/", "/index.html" -> asset("web/index.html", MIME_HTML)
                "/api/status" -> status()
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error serving ${session.uri}", e)
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Internal error")
        }
    }

    private fun asset(path: String, mime: String): Response {
        val bytes = context.assets.open(path).use { it.readBytes() }
        return newFixedLengthResponse(Response.Status.OK, mime, bytes.inputStream(), bytes.size.toLong())
    }

    private fun status(): Response {
        val bm = context.getSystemService(BatteryManager::class.java)
        val json = JSONObject().apply {
            put("app", "Janky Photobooth")
            put("version", BuildConfig.VERSION_NAME)
            put("uptimeSec", (SystemClock.elapsedRealtime() - startedAt) / 1000)
            put("ip", NetworkInfo.lanIpv4() ?: JSONObject.NULL)
            put("port", listeningPort)
            put("batteryPercent", bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1)
            put("charging", bm?.isCharging ?: false)
            put("cameraInForeground", PhotoboothService.cameraInForeground)
            put("serverTimeMs", System.currentTimeMillis())
        }
        return newFixedLengthResponse(Response.Status.OK, MIME_JSON, json.toString()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }
}
```
Kotlin can call NanoHTTPD's static `newFixedLengthResponse` unqualified inside the subclass. If the compiler complains, qualify it as `NanoHTTPD.newFixedLengthResponse`.

## Step 7: `PhotoboothService.kt`

Create `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothService.kt`, a foreground service that owns the server and the locks.

Requirements:
- **Companion object:**
  - `@Volatile var currentPort: Int? = null`: set while the server is listening, null otherwise.
  - `val isRunning get() = currentPort != null`
  - `@Volatile var cameraInForeground = false`: written by `MainActivity`.
  - `fun start(context: Context)`: calls `ContextCompat.startForegroundService(context, Intent(context, PhotoboothService::class.java))`.
  - Constants: `ACTION_STOP`, `CHANNEL_ID = "photobooth_server"`, `NOTIFICATION_ID = 4201`, prefs name `"photobooth"`, key `"server_port"`.
- **`onStartCommand`:**
  1. If `intent?.action == ACTION_STOP`: call `stopSelf()` and return `START_NOT_STICKY`.
  2. Create the notification channel (idempotent), with `IMPORTANCE_LOW` and the name `R.string.photobooth_notification_channel`.
  3. Call `ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)` right away. Android requires this within a few seconds of `startForegroundService`. Do it before starting the server.
  4. If the server isn't running yet, call `startServer()` and `acquireLocks()`.
  5. Update the notification again, now that the port is known.
  6. Return `START_NOT_STICKY`. The activity restarts the service on resume, so a sticky restart without the activity isn't needed.
- **`startServer()`**, port logic:
  ```kotlin
  private fun startServer() {
      val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
      val saved = prefs.getInt(KEY_PORT, 0)
      if (saved != 0) {
          try {
              server = PhotoboothServer(applicationContext, saved).also { it.start() }
              currentPort = saved
              return
          } catch (e: IOException) {
              Log.w(TAG, "Saved port $saved unavailable, picking a new one", e)
          }
      }
      val s = PhotoboothServer(applicationContext, 0)
      s.start()                      // throws IOException only if no port at all can be bound
      server = s
      currentPort = s.listeningPort
      prefs.edit().putInt(KEY_PORT, s.listeningPort).apply()
  }
  ```
  A NanoHTTPD instance's port is fixed at construction, so a retry needs a new instance. If the second `start()` throws, log it, call `stopSelf()` and return.
- **Locks** (`acquireLocks()` / `releaseLocks()`):
  - `PowerManager.newWakeLock(PARTIAL_WAKE_LOCK, "JankyPhotobooth:server")`, `setReferenceCounted(false)`, `acquire()` with no timeout.
  - `applicationContext.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "JankyPhotobooth:wifi")`, `setReferenceCounted(false)`, `acquire()`. Use `applicationContext`, because `WifiManager` from a service context leaks on older APIs.
  - Release both if `isHeld`.
- **`buildNotification()`** (`NotificationCompat.Builder`):
  - small icon `R.drawable.ic_photobooth_notification`
  - title `R.string.photobooth_notification_title`
  - text: `NetworkInfo.serverUrl(port)`, or `R.string.photobooth_no_network` if that's null, or "Starting…" if the port isn't known yet
  - `setOngoing(true)`, `setOnlyAlertOnce(true)`, `setSilent(true)`
  - content intent: `PendingIntent.getActivity` to `MainActivity` with `FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT`
  - action "Stop" (`R.string.photobooth_notification_stop`): `PendingIntent.getService` with an intent whose action is `ACTION_STOP`, same flags
  - Post updates with `NotificationManagerCompat.notify` wrapped in a check that `POST_NOTIFICATIONS` is granted on API 33+, or just call `startForeground` again with the new notification. That's allowed and needs no permission check.
- **`onDestroy()`:** `server?.stop()`, `server = null`, `currentPort = null`, `releaseLocks()`, `super.onDestroy()`.
- **`onBind`:** return `null`.

Note: without `POST_NOTIFICATIONS` on Android 13+ the service still runs; the notification just doesn't show in the shade.

## Step 8: Placeholder web page

Create `app/src/main/assets/web/index.html` (the `assets` folder doesn't exist yet; create it). Keep it self-contained: inline CSS/JS, no external URLs, because the venue LAN might not have internet.

Behaviour:
- Dark full-screen page titled "Janky Photobooth".
- Every 2 s, `fetch('/api/status', {cache: 'no-store'})` and render the JSON fields in a simple table: version, IP:port, uptime, battery % (plus "charging"), whether the camera app is in the foreground, and the time of the last successful update.
- If a fetch fails, show a red "Phone unreachable, retrying…" banner and keep polling. Hide the banner on the next success.
- Large text so it's readable on a tablet at arm's length.

About 60 lines of HTML/CSS/JS is enough. No frameworks.

## Step 9: `PhotoboothQrDialog.kt`

Create `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothQrDialog.kt`:

```kotlin
object PhotoboothQrDialog {
    fun show(activity: Activity) { ... }
    private fun qrBitmap(text: String, size: Int): Bitmap { ... }
}
```

`show()`:
1. `val port = PhotoboothService.currentPort`. If it's null, show `R.string.photobooth_server_not_running` in a `MaterialAlertDialogBuilder` and return.
2. `val url = NetworkInfo.serverUrl(port)`. If it's null, show `R.string.photobooth_no_network` and return.
3. Build the content view in code: a vertical `LinearLayout` with an `ImageView` showing `qrBitmap(url, sizePx)`, where `sizePx` is about 70% of the screen's shorter side (`activity.resources.displayMetrics`), and a `TextView` below it with the URL, selectable (`setTextIsSelectable(true)`), centered, about 18sp.
4. `MaterialAlertDialogBuilder(activity).setTitle(R.string.photobooth_qr_title).setView(layout).setPositiveButton(android.R.string.ok, null).show()`.

`qrBitmap()`:
- `QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 2))`
- Fill an `IntArray(w * h)` with `Color.BLACK` where `matrix[x, y]` is set and `Color.WHITE` otherwise, then `Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)`.
- Black on white with a white quiet zone, so it scans even in the dark theme.

## Step 10: Settings panel row

In `app/src/main/res/layout/settings.xml`, inside `settings_scrollview_content`, insert a new row **between** the `timer_setting` `LinearLayout` and the `<!-- Extra padding for the bottom of the list -->` `View`. Copy the attributes from `timer_setting` so it looks the same:
```xml
<LinearLayout
    android:id="@+id/photobooth_setting"
    android:layout_width="match_parent"
    android:layout_height="@dimen/settings_dialog_menu_item_height"
    android:paddingVertical="@dimen/settings_dialog_menu_item_vertical"
    android:paddingHorizontal="@dimen/settings_dialog_menu_item_horizontal"
    android:layout_gravity="end"
    android:gravity="center_vertical"
    android:orientation="horizontal"
    android:background="?attr/selectableItemBackground"
    android:clickable="true"
    android:focusable="true">

    <TextView
        android:layout_height="wrap_content"
        android:layout_width="0dp"
        android:layout_weight="1"
        android:text="@string/photobooth"/>

    <TextView
        android:layout_height="wrap_content"
        android:layout_width="wrap_content"
        android:text="@string/photobooth_show_qr"/>
</LinearLayout>
```

In `app/src/main/java/app/grapheneos/camera/ui/SettingsDialog.kt`, inside `init { }`, right after the `moreSettingsButton.setOnClickListener { ... }` block, add:
```kotlin
// Janky Photobooth: show the LAN URL QR for the tablet (plain MainActivity only)
binding.photoboothSetting.visibility =
    if (mActivity.javaClass == MainActivity::class.java) View.VISIBLE else View.GONE
binding.photoboothSetting.setOnClickListener {
    dismiss()
    mActivity.requestNotificationPermissionIfNeeded()
    PhotoboothQrDialog.show(mActivity)
}
```
Add an import for `app.grapheneos.camera.photobooth.PhotoboothQrDialog`. `MainActivity` and `View` are already imported; check this and add them if not. `binding` is the existing view binding field used for `binding.moreSettings`.

Check that `showOnlyRelevantSettings()` (around line 496) doesn't reset this row's visibility. It shouldn't, because it only touches specific rows. Don't edit it.

## Step 11: `MainActivity.kt` hooks

All changes go in `app/src/main/java/app/grapheneos/camera/ui/activities/MainActivity.kt`. Mark each one with a `// Janky Photobooth` comment.

1. **Notification permission launcher**, a property next to the other properties near the top of the class. It has to be registered at construction time:
   ```kotlin
   // Janky Photobooth: lets the server's foreground notification show on Android 13+
   private val notificationPermissionLauncher =
       registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

   fun requestNotificationPermissionIfNeeded() {
       if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
           checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
           notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
       }
   }
   ```
   Add imports only if they're missing (`ActivityResultContracts`, `Manifest`, `Build`, `PackageManager`). It's called only from the settings row, so it doesn't interfere with the camera-permission flow on startup.

2. **`onResume()`** (around line 708): directly after `super.onResume()`, add:
   ```kotlin
   // Janky Photobooth: keep the LAN server up while the camera UI is in use
   if (javaClass == MainActivity::class.java) {
       PhotoboothService.cameraInForeground = true
       PhotoboothService.start(this)
   }
   ```
   Starting from `onResume` is allowed because the activity is in the foreground. Calling it again on each resume is harmless; the service ignores the repeat.

3. **`onPause()`** (around line 747): directly after `super.onPause()`, add:
   ```kotlin
   if (javaClass == MainActivity::class.java) PhotoboothService.cameraInForeground = false // Janky Photobooth
   ```

4. Add an import for `app.grapheneos.camera.photobooth.PhotoboothService`.

## Step 12: Keep the screen on (`App.kt`)

`App.kt` has a 5-minute `autoSleepTimer` whose `onFinish()` calls `activity?.enableAutoSleep()`, which clears `FLAG_KEEP_SCREEN_ON`. In photobooth use, the screen must stay on while the server runs.

Change `onFinish()` in `autoSleepTimer` to:
```kotlin
override fun onFinish() {
    // Janky Photobooth: an unattended booth must not sleep while the server is up
    if (PhotoboothService.isRunning) return
    activity?.enableAutoSleep()
}
```
Add an import for `app.grapheneos.camera.photobooth.PhotoboothService`. Don't change anything else in `App.kt`. On resume, `disableAutoSleep()` already sets `FLAG_KEEP_SCREEN_ON`.

## Step 13: Build and check

From the repo root:
```powershell
.\gradlew.bat assembleDebug
```
```powershell
.\gradlew.bat assembleRelease
```
The release build runs R8. If R8 reports missing classes from `fi.iki.elonen`, add the specific `-dontwarn` lines it suggests to `app/proguard-rules.pro`, with a comment explaining why. Don't add blanket `-keep` rules.

Then run the full CI build:
```powershell
.\gradlew.bat build
```

## Manual verification (on device)
1. Install the debug APK. The launcher shows "Janky Photobooth d", and upstream Camera, if installed, is untouched.
2. Open the app. A "Photobooth server running" notification appears; if it doesn't show, grant notifications from the settings row first.
3. Open settings (swipe down or tap the arrow), then tap **Photobooth → Show tablet QR**. A QR code and `http://<ip>:<port>/` are shown.
4. Scan it with the tablet on the same Wi-Fi. The page loads and the status updates every 2 s; `cameraInForeground` is true.
5. Press Home on the phone. Within 2 s the page shows `cameraInForeground: false`, and the server keeps answering.
6. Return to the app and leave it idle for more than 6 minutes. The screen stays on.
7. Tap **Stop** in the notification. The tablet shows the "unreachable" banner. Reopen the app: the server is back on the **same port**.
8. Swipe the app away from recents. The server stops (`stopWithTask`).
9. Open `SecureMainActivity` (double-press power on the lock screen) and open its settings. There's no Photobooth row and no server start from that activity.

## Done when
- All steps above are implemented and `.\gradlew.bat build` passes.
- The manual checks pass.
- PLAN.md Phase 1 is still accurate; update it if anything changed during implementation.
