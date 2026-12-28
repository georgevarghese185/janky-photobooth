package app.grapheneos.camera.photobooth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.grapheneos.camera.R
import app.grapheneos.camera.ui.activities.MainActivity
import java.io.IOException
import javax.net.ssl.SSLServerSocketFactory

class PhotoboothService : Service() {

    companion object {
        private const val TAG = "PhotoboothService"
        const val ACTION_STOP = "app.grapheneos.camera.photobooth.STOP"
        private const val CHANNEL_ID = "photobooth_server"
        private const val NOTIFICATION_ID = 4201
        private const val PREFS = "photobooth"
        private const val KEY_PORT = "server_port"

        /** Set while the server is listening, null otherwise. */
        @Volatile
        var currentPort: Int? = null

        val isRunning get() = currentPort != null

        /** Written by MainActivity. */
        @Volatile
        var cameraInForeground = false

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, PhotoboothService::class.java))
        }
    }

    private var server: PhotoboothServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var announcement: NsdManager.RegistrationListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // before the server starts, and before any capture can happen
        SessionHistory.init(applicationContext)
        Slideshow.init(applicationContext)
        Headline.init(applicationContext)
        Kiosk.init(applicationContext)
        PhotoboothSession.init(applicationContext)
        Auth.init(applicationContext)
        Drive.init(applicationContext)
        PhotoFilters.init(applicationContext)
        FaceFinder.init(applicationContext)
        PreviewMirror.init(applicationContext)
        CameraLook.init(applicationContext)
        UploadQueue.init(applicationContext) // needs both of the above
        PhotoboothSession.resume() // needs the queue
        Drive.startWatching() // needs the queue
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.photobooth_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        // Must happen within a few seconds of startForegroundService, so before starting the server
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        if (server == null) {
            startServer()
            if (server == null) return START_NOT_STICKY // startServer() already called stopSelf()
            acquireLocks()
        }
        announce()
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        return START_NOT_STICKY
    }

    private fun startServer() {
        val tls = try {
            TlsCert.serverSocketFactory()
        } catch (e: Exception) {
            // never fall back to plain HTTP
            Log.e(TAG, "Could not set up TLS", e)
            stopSelf()
            return
        }
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val saved = prefs.getInt(KEY_PORT, 0)
        if (saved != 0) {
            try {
                server = newServer(saved, tls).also { it.start() }
                currentPort = saved
                return
            } catch (e: IOException) {
                Log.w(TAG, "Saved port $saved unavailable, picking a new one", e)
            }
        }
        val s = newServer(0, tls)
        try {
            s.start() // throws IOException only if no port at all can be bound
        } catch (e: IOException) {
            Log.e(TAG, "Could not start the server", e)
            stopSelf()
            return
        }
        server = s
        currentPort = s.listeningPort
        prefs.edit().putInt(KEY_PORT, s.listeningPort).apply()
    }

    private fun newServer(port: Int, tls: SSLServerSocketFactory) =
        PhotoboothServer(applicationContext, port).apply {
            makeSecure(tls, arrayOf("TLSv1.3", "TLSv1.2"))
        }

    /** Lets the tablet app find the booth on the Wi-Fi. Tried again on every app resume until it works. */
    private fun announce() {
        val port = currentPort ?: return
        if (announcement != null) return
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                Log.w(TAG, "Could not announce the booth: $code")
                ContextCompat.getMainExecutor(this@PhotoboothService).execute { announcement = null }
            }
        }
        try {
            val info = NsdServiceInfo().apply {
                serviceName = "Photobooth"
                serviceType = "_photobooth._tcp"
                setPort(port)
                setAttribute("fp", TlsCert.fingerprint().replace(":", ""))
            }
            announcement = listener
            getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) { // the QR code still works
            Log.w(TAG, "Could not announce the booth", e)
            announcement = null
        }
    }

    private fun acquireLocks() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Photobooth:server")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
        // applicationContext: WifiManager from a service context leaks on older APIs
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Photobooth:wifi")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun buildNotification(): Notification {
        val port = currentPort
        val text = when {
            port == null -> "Starting…"
            else -> NetworkInfo.serverUrl(port) ?: getString(R.string.photobooth_no_network)
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, PhotoboothService::class.java).setAction(ACTION_STOP), flags
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_photobooth_notification)
            .setContentTitle(getString(R.string.photobooth_notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.photobooth_notification_stop), stop)
            .build()
    }

    override fun onDestroy() {
        announcement?.let { runCatching { getSystemService(NsdManager::class.java).unregisterService(it) } }
        announcement = null
        Drive.stopWatching()
        server?.stop()
        server = null
        currentPort = null
        releaseLocks()
        super.onDestroy()
    }
}
