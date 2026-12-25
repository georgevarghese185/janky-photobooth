package app.grapheneos.camera.photobooth

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.grapheneos.camera.BuildConfig
import app.grapheneos.camera.R
import com.google.android.material.button.MaterialButton
import org.json.JSONArray

/**
 * The host's page on the camera phone itself. It's a dialog, not an activity, so the camera goes on
 * working for the guests behind it. Whoever holds the unlocked phone needs no password: Booth setup
 * could reset it anyway.
 */
object PhotoboothHost {
    private const val TAG = "PhotoboothHost"
    private const val COOKIE = "pb_admin"
    private const val BUTTON_TAG = "photobooth_host_button"
    private const val BACKGROUND = 0xFF151313.toInt()

    private var dialog: Dialog? = null

    /** A button on the camera screen, in builds made for a booth. */
    fun addButton(activity: ComponentActivity) {
        if (BuildConfig.DEFAULT_DRIVE_CLIENT_ID.isEmpty()) return
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        if (content.findViewWithTag<MaterialButton>(BUTTON_TAG) != null) return
        val density = activity.resources.displayMetrics.density
        val button = MaterialButton(activity).apply {
            tag = BUTTON_TAG
            setText(R.string.photobooth_host_button)
            backgroundTintList = ColorStateList.valueOf(0xFFF16345.toInt())
            setTextColor(Color.WHITE)
            setOnClickListener { open(activity) }
        }
        content.addView(
            button,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END
            ).apply {
                topMargin = (44 * density).toInt() // under the clock and the camera light
                marginEnd = (16 * density).toInt()
            }
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun open(activity: ComponentActivity) {
        if (activity.isFinishing || activity.isDestroyed || dialog?.isShowing == true) return
        Auth.init(activity.applicationContext)
        val port = PhotoboothService.currentPort
        if (port == null || !Auth.hasPassword()) {
            // says what's missing, or asks for the first password and comes back
            PhotoboothQrDialog.prepare(activity) { open(activity) }
            return
        }
        val origin = "https://127.0.0.1:$port"
        val (login, token) = Auth.issue(Role.ADMIN, "(This camera phone)")
        val attributes = "Path=/; HttpOnly; Secure; SameSite=Strict"
        val cookies = CookieManager.getInstance()

        // Android's picture picker, for uploading a photo frame
        var picked: ValueCallback<Array<Uri>>? = null
        val picker = activity.activityResultRegistry.register(
            "photobooth_host_picture", ActivityResultContracts.GetContent()
        ) { uri ->
            picked?.onReceiveValue(if (uri == null) null else arrayOf(uri))
            picked = null
        }

        val web = WebView(activity)
        val shown = Dialog(activity, android.R.style.Theme_Material_NoActionBar)
        web.apply {
            setBackgroundColor(BACKGROUND)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            webChromeClient = object : WebChromeClient() { // also shows confirm()
                override fun onShowFileChooser(
                    view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams,
                ): Boolean {
                    picked?.onReceiveValue(null) // WebView wants an answer to every request
                    picked = callback
                    return try {
                        picker.launch("image/*")
                        true
                    } catch (e: ActivityNotFoundException) {
                        Log.w(TAG, "No picture picker", e)
                        picked = null
                        false
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                /** Links that leave the booth, like the Drive folder, open in the browser. */
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (request.url.toString().startsWith("$origin/")) return false
                    if (request.url.scheme == "https") start(activity, Intent(Intent.ACTION_VIEW, request.url))
                    return true
                }

                /** Self-signed, so always called. Only this phone's own certificate will do. */
                @SuppressLint("WebViewClientOnReceivedSslError")
                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                    val own = error.url.startsWith("$origin/") &&
                        error.certificate.x509Certificate?.let(TlsCert::isOwn) == true
                    if (own) handler.proceed() else handler.cancel()
                }
            }
            addJavascriptInterface(Bridge(activity) { shown.dismiss() }, "BoothHost")
        }
        val root = FrameLayout(activity).apply {
            setBackgroundColor(BACKGROUND)
            addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        // clear of the status bar, the gesture bar and the keyboard
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val i = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(i.left, i.top, i.right, i.bottom)
            WindowInsetsCompat.CONSUMED
        }
        shown.setContentView(root)
        shown.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            @Suppress("DEPRECATION") // still needed before Android 11
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        shown.setOnDismissListener {
            Auth.revoke(token.id)
            cookies.setCookie(origin, "$COOKIE=; Max-Age=0; $attributes")
            picked = null
            picker.unregister()
            web.destroy()
            if (dialog === shown) dialog = null
        }
        dialog = shown
        shown.show()
        cookies.setCookie(origin, "$COOKIE=$login; $attributes") { if (shown.isShowing) web.loadUrl("$origin/admin") }
    }

    /** Closes it with the activity, which would leak it otherwise. */
    fun close() {
        dialog?.dismiss()
    }

    /** What the host's pages can ask for here. Called on the WebView's own thread. */
    private class Bridge(private val activity: Activity, private val onClose: () -> Unit) {
        @JavascriptInterface
        fun close() = activity.runOnUiThread(onClose)

        @JavascriptInterface
        fun standby() = activity.runOnUiThread {
            onClose()
            PhotoboothStandby.show(activity)
        }

        @JavascriptInterface
        fun shareText(text: String) =
            send(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text))

        /** The photos are on this phone already, so they're shared as they are. */
        @JavascriptInterface
        fun sharePhotos(ids: String) {
            val list = JSONArray(ids)
            val photos = (0 until list.length()).mapNotNull { SessionHistory.find(list.getString(it))?.uri }
            if (photos.isEmpty()) return
            val intent = if (photos.size == 1) {
                Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, photos[0])
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(photos))
            }
            intent.type = "image/jpeg"
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newRawUri(null, photos[0]).apply {
                photos.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            send(intent)
        }

        private fun send(intent: Intent) = activity.runOnUiThread { start(activity, Intent.createChooser(intent, null)) }
    }

    private fun start(activity: Activity, intent: Intent) {
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Nothing can open this", e)
        }
    }
}
