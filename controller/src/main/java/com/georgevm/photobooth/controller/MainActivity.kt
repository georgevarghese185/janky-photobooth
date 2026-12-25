package com.georgevm.photobooth.controller

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Finds the booth and shows its web app full screen.
 *
 * The booth's certificate is self-signed, so the operator compares its first digits with the phone
 * once. From then on only that certificate is accepted, wherever on the Wi-Fi it turns up. Nothing
 * is loaded from, or sent to, anything else.
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val network = Executors.newCachedThreadPool()
    private val finder by lazy { Finder(this) { probe(it) } }
    private val hostLock by lazy { HostLock(this, prefs, { address }) { web.loadUrl(it) } }
    private val tabletLock by lazy { TabletLock(this) }
    private val sharer by lazy { Sharer(this, hostLock, tabletLock) }
    private lateinit var prefs: SharedPreferences
    private lateinit var root: FrameLayout
    private lateinit var panel: LinearLayout
    private lateinit var web: WebView

    private var started = false

    /** The booth on screen, or the last one. */
    @Volatile // also read by the page's calls
    private var address: Address? = null
    private var connected = false

    /** The page at [address] loaded, so after a Wi-Fi blip it can carry on by itself. */
    private var loaded = false
    private var misses = 0

    /** Certificates the operator said no to, until the app is restarted. */
    private val refused = mutableSetOf<String>()
    private var asking = false

    private var paired: String?
        get() = prefs.getString("fingerprint", null)
        set(value) = prefs.edit().putString("fingerprint", value).apply()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = getSharedPreferences("booth", MODE_PRIVATE)
        address = prefs.getString("host", null)?.let { Address(it, prefs.getInt("port", 0)) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        root = FrameLayout(this)
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(getColor(R.color.surface))
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        setContentView(root)
        newWebView()
        root.addView(panel)
        // Android draws apps behind the keyboard, so make room for it here
        root.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(0, 0, 0, insets.getInsets(WindowInsets.Type.ime()).bottom)
            WindowInsets.CONSUMED
        }
        showSearching()
        network.execute { sharer.clear() }
        tabletLock.start()
        hostLock.park() // in case the app was closed with the gallery open
    }

    override fun onStart() {
        super.onStart()
        started = true
        web.onResume()
        connected = false
        search()
    }

    override fun onResume() {
        super.onResume()
        tabletLock.resumed()
    }

    override fun onPause() {
        tabletLock.paused()
        super.onPause()
    }

    override fun onStop() {
        started = false
        main.removeCallbacksAndMessages(null)
        finder.stop()
        web.onPause()
        CookieManager.getInstance().flush()
        super.onStop()
    }

    override fun onDestroy() {
        tabletLock.stop()
        network.shutdownNow()
        web.destroy()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (!focused) return
        window.setDecorFitsSystemWindows(false)
        window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    }

    /** Guests can't leave the booth with it. It only leads back from pages like the admin one. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack() && Uri.parse(web.url ?: "").path.orEmpty().trim('/').isNotEmpty()) web.goBack()
    }

    // ---- finding the booth ----

    private fun search() {
        main.removeCallbacksAndMessages(null)
        if (!started || connected) return
        finder.start()
        address?.let { probe(it) } // usually still where it was
        main.postDelayed({ search() }, SEARCH_EVERY_MS)
    }

    /** Asks what's at [candidate] for its certificate. */
    private fun probe(candidate: Address, onNothing: () -> Unit = {}) {
        network.execute {
            val fingerprint = Certificates.at(candidate)
            main.post {
                if (!started || connected) return@post
                if (fingerprint == null) onNothing() else found(candidate, fingerprint)
            }
        }
    }

    private fun found(candidate: Address, fingerprint: String) {
        val known = paired
        when {
            fingerprint == known -> open(candidate)
            asking || fingerprint in refused -> {}
            known == null -> askToPair(candidate, fingerprint)
            else -> showChanged(candidate, fingerprint)
        }
    }

    private fun open(found: Address) {
        connected = true
        asking = false
        misses = 0
        main.removeCallbacksAndMessages(null)
        finder.stop()
        val previous = address
        if (previous != null && previous.host != found.host) moveLogin(previous, found)
        address = found
        prefs.edit().putString("host", found.host).putInt("port", found.port).apply()
        if (!loaded || previous != found) {
            loaded = false
            web.loadUrl(found.url)
        } else {
            panel.visibility = View.GONE
        }
        main.postDelayed({ watch() }, WATCH_EVERY_MS)
    }

    /** The Wi-Fi gave the booth a new address. It's the same certificate, so keep its login. */
    private fun moveLogin(from: Address, to: Address) {
        val cookies = CookieManager.getInstance()
        cookies.getCookie(from.url)?.split(';')?.map { it.trim() }?.filter { '=' in it }?.forEach {
            cookies.setCookie(to.url, "$it; Max-Age=$YEAR_SEC; Path=/; HttpOnly; Secure; SameSite=Strict")
        }
        cookies.flush()
    }

    /** Notices when the booth is gone, which can mean that it has moved to another address. */
    private fun watch() {
        val current = address ?: return
        network.execute {
            val ok = Certificates.at(current) == paired
            main.post {
                if (!started || !connected) return@post
                misses = if (ok) 0 else misses + 1
                if (misses < MAX_MISSES) {
                    main.postDelayed({ watch() }, WATCH_EVERY_MS)
                } else { // the page stays up: it says that the phone is unreachable
                    connected = false
                    search()
                }
            }
        }
    }

    // ---- the web app ----

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWebView() {
        web = WebView(this).apply {
            setBackgroundColor(getColor(R.color.surface))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mediaPlaybackRequiresUserGesture = false
            overScrollMode = View.OVER_SCROLL_NEVER
            webChromeClient = WebChromeClient() // confirm() on the admin page
            webViewClient = BoothClient()
            // only the paired booth's pages are ever loaded, see BoothClient
            addJavascriptInterface(sharer, "BoothApp")
        }
        root.addView(web, 0, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun isBooth(url: String?): Boolean {
        val uri = Uri.parse(url ?: return false)
        val booth = address ?: return false
        return uri.scheme == "https" && uri.host == booth.host && uri.port == booth.port
    }

    private inner class BoothClient : WebViewClient() {
        private var failed = false

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = !isBooth(request.url.toString())

        /** Self-signed, so always called. The one place that decides what this app trusts. */
        @SuppressLint("WebViewClientOnReceivedSslError")
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val certificate = error.certificate.x509Certificate
            if (isBooth(error.url) && certificate != null && Certificates.fingerprint(certificate) == paired) {
                handler.proceed()
            } else {
                Log.w(TAG, "Refused an unknown certificate")
                handler.cancel()
            }
        }

        override fun onPageStarted(view: WebView, url: String, icon: Bitmap?) {
            failed = false
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            failed = true
            loaded = false
            connected = false
            main.removeCallbacksAndMessages(null)
            showSearching()
            main.postDelayed({ search() }, RETRY_MS)
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (failed || !isBooth(url)) return
            loaded = true
            panel.visibility = View.GONE
            // this app is always full screen
            view.evaluateJavascript("document.getElementById('fullscreen')?.setAttribute('hidden', '')", null)
        }

        /** Android can end the page's process, for example when memory runs out. */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            root.removeView(view)
            view.destroy()
            newWebView()
            loaded = false
            address?.takeIf { connected }?.let { web.loadUrl(it.url) }
            return true
        }
    }

    // ---- what shows while there's no booth ----

    private fun showSearching() {
        asking = false
        showPanel(getString(R.string.searching), getString(R.string.searching_help))
        panel.addView(ProgressBar(this), 0, LinearLayout.LayoutParams(dp(44), dp(44)).apply { bottomMargin = dp(24) })
        panel.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
        }, 0, LinearLayout.LayoutParams(dp(180), dp(180)))
        button(R.string.type_address, false) { typeAddress() }
    }

    private fun askToPair(candidate: Address, fingerprint: String) {
        asking = true
        showPanel(getString(R.string.pair_title), getString(R.string.pair_help))
        text(fingerprint.take(SHOWN_DIGITS), 44f, Color.WHITE)
        button(R.string.pair_yes, true) {
            // a new pairing starts without the old booth's login
            CookieManager.getInstance().removeAllCookies(null)
            hostLock.forget()
            paired = fingerprint
            address = null
            loaded = false
            showSearching()
            open(candidate)
        }
        button(R.string.pair_no, false) {
            refused += fingerprint
            showSearching()
        }
    }

    private fun showChanged(candidate: Address, fingerprint: String) {
        asking = true
        showPanel(getString(R.string.changed_title), getString(R.string.changed_help))
        button(R.string.changed_pair, true) { askToPair(candidate, fingerprint) }
        button(R.string.pair_no, false) {
            refused += fingerprint
            showSearching()
        }
    }

    private fun typeAddress() {
        val field = EditText(this).apply {
            setHint(R.string.address_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.address_title)
            .setView(field)
            .setPositiveButton(R.string.connect, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val typed = Address.parse(field.text.toString())
            if (typed == null) {
                field.error = getString(R.string.address_bad)
                return@setOnClickListener
            }
            dialog.dismiss()
            refused.clear()
            probe(typed) {
                AlertDialog.Builder(this).setMessage(R.string.address_none)
                    .setPositiveButton(android.R.string.ok, null).show()
            }
        }
    }

    private fun showPanel(title: String, help: String) {
        panel.removeAllViews()
        panel.visibility = View.VISIBLE
        text(title, 34f, Color.WHITE)
        text(help, 18f, 0xFFE0BFB8.toInt())
    }

    private fun text(value: String, size: Float, color: Int) = panel.addView(
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
            maxWidth = dp(560)
        },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(18) }
    )

    private fun button(label: Int, primary: Boolean, action: () -> Unit) = panel.addView(
        Button(this).apply {
            setText(label)
            isAllCaps = false
            textSize = 18f
            if (primary) {
                backgroundTintList = getColorStateList(R.color.coral)
                setTextColor(Color.WHITE)
            }
            setOnClickListener { action() }
        },
        LinearLayout.LayoutParams(dp(320), dp(64)).apply { topMargin = dp(8) }
    )

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val TAG = "Controller"
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val SEARCH_EVERY_MS = 5_000L
        const val WATCH_EVERY_MS = 8_000L
        const val RETRY_MS = 1_500L
        const val MAX_MISSES = 3
        const val YEAR_SEC = 365 * 24 * 60 * 60
        const val SHOWN_DIGITS = 11 // as many as the phone's QR screen shows
    }
}
