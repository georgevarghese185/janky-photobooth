package com.georgevm.photobooth.controller

import android.app.Activity
import android.content.SharedPreferences
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.webkit.CookieManager

/**
 * Lets the host back into the gallery with the tablet's own fingerprint or screen lock. While the
 * gallery is closed its login isn't in the browser, where guests could use it, but kept here. The
 * phone ends that login after 12 hours, and then the booth password is asked for again.
 */
class HostLock(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val booth: () -> Address?,
    private val open: (String) -> Unit,
) {
    private val cookies get() = CookieManager.getInstance()

    /** Takes the login out of the browser, if there is one. Any thread. */
    fun park() {
        val url = booth()?.url ?: return
        val login = cookies.getCookie(url)?.split(';')?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$COOKIE=") && it.length > COOKIE.length + 1 } ?: return
        prefs.edit().putString(KEY, login).apply()
        cookies.setCookie(url, "$COOKIE=; Max-Age=0; $ATTRIBUTES")
        cookies.flush()
    }

    fun forget() = prefs.edit().remove(KEY).apply()

    /** Opens the gallery: after a fingerprint if there's a login to give back, else its password page. */
    fun unlock() {
        val url = booth()?.url ?: return
        val login = prefs.getString(KEY, null)
        val how = BIOMETRIC_WEAK or DEVICE_CREDENTIAL
        val canAsk = activity.getSystemService(BiometricManager::class.java)
            .canAuthenticate(how) == BiometricManager.BIOMETRIC_SUCCESS
        if (login == null || !canAsk) {
            open(url + GALLERY)
            return
        }
        BiometricPrompt.Builder(activity)
            .setTitle(activity.getString(R.string.unlock_title))
            .setAllowedAuthenticators(how)
            .build()
            .authenticate(CancellationSignal(), activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val now = booth()?.url ?: return // the booth may have moved meanwhile
                    cookies.setCookie(now, "$login; $ATTRIBUTES") { open(now + GALLERY) }
                }
            })
    }

    private companion object {
        const val KEY = "host_login"
        const val COOKIE = "pb_admin"
        const val ATTRIBUTES = "Path=/; HttpOnly; Secure; SameSite=Strict"
        const val GALLERY = "photos"
    }
}
