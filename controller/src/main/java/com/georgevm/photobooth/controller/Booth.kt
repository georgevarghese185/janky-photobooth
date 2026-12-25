package com.georgevm.photobooth.controller

import android.annotation.SuppressLint
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

private const val TAG = "Booth"

data class Address(val host: String, val port: Int) {
    val url get() = "https://$host:$port/"

    companion object {
        /** "192.168.1.20:12345", also with https:// in front. Null if it isn't one. */
        fun parse(text: String): Address? {
            val m = Regex("(?:https://)?(\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{1,5})/?").matchEntire(text.trim()) ?: return null
            val port = m.groupValues[2].toInt()
            return if (port in 1..65535) Address(m.groupValues[1], port) else null
        }
    }
}

object Certificates {
    /** SHA-256 as colon-separated hex, the way the phone shows it. */
    fun fingerprint(certificate: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString(":") { "%02X".format(it.toInt() and 0xff) }

    /**
     * The fingerprint of whatever answers at [address], or null. Blocks. The handshake proves that
     * it holds that certificate's key. Whether it's the right booth is for the caller to decide:
     * nothing is sent here.
     */
    fun at(address: Address): String? {
        var seen: String? = null
        @SuppressLint("CustomX509TrustManager")
        val recorder = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                seen = fingerprint(chain[0])
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return try {
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(recorder), null) }
            (context.socketFactory.createSocket() as SSLSocket).use {
                it.connect(InetSocketAddress(address.host, address.port), TIMEOUT_MS)
                it.soTimeout = TIMEOUT_MS
                it.startHandshake()
            }
            seen
        } catch (e: Exception) {
            null
        }
    }

    private const val TIMEOUT_MS = 3000
}

/** Listens for booths announcing themselves on the Wi-Fi. Use on the main thread. */
class Finder(context: Context, private val onFound: (Address) -> Unit) {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var listener: NsdManager.DiscoveryListener? = null

    // only one can be looked up at a time
    private val waiting = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    fun start() {
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                Log.w(TAG, "Could not search: $code")
                main.post { if (listener === this) listener = null }
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    if (listener !== this) return@post
                    waiting.addLast(info)
                    resolveNext()
                }
            }
        }
        try {
            nsd.discoverServices("_photobooth._tcp", NsdManager.PROTOCOL_DNS_SD, l)
            listener = l
        } catch (e: Exception) {
            Log.w(TAG, "Could not search", e)
        }
    }

    fun stop() {
        waiting.clear()
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
    }

    @Suppress("DEPRECATION") // the newer calls need Android 14
    private fun resolveNext() {
        if (resolving) return
        val info = waiting.removeFirstOrNull() ?: return
        resolving = true
        fun done(address: Address?) {
            main.post {
                resolving = false
                if (address != null && listener != null) onFound(address)
                resolveNext()
            }
        }
        try {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) = done(null)
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val hosts = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                    // the booth is reached by IPv4, which is also what its QR code uses
                    val host = hosts.filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress
                    done(host?.let { Address(it, info.port) })
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Could not look up the booth", e)
            done(null)
        }
    }
}
