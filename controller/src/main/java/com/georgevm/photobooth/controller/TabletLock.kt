package com.georgevm.photobooth.controller

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/**
 * Keeps the tablet on the booth: Android's app pinning, so guests can't leave, and the screen comes
 * back on if someone presses the power button. The host switches it on the host page. Main thread.
 */
class TabletLock(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())
    private var wanted = false
    private var front = false

    /** Asked for already. Someone who unpins by hand isn't asked again until it's switched anew. */
    private var asked = false

    private val pinned: Boolean
        get() = activity.getSystemService(ActivityManager::class.java).lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (wanted) main.postDelayed(::wake, WAKE_AFTER_MS)
        }
    }

    fun start() {
        // sent by the system only
        activity.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        activity.unregisterReceiver(screenOff)
    }

    fun set(on: Boolean) {
        if (on != wanted) asked = false
        wanted = on
        // over the lock screen, so the booth is there at once when the screen comes back
        activity.setShowWhenLocked(on)
        activity.setTurnScreenOn(on)
        apply()
    }

    fun resumed() {
        front = true
        apply()
    }

    fun paused() {
        front = false
    }

    /** Pinning also stops the share menu from opening apps, so it's lifted until the booth is back. */
    fun lift() {
        if (!pinned) return
        activity.stopLockTask()
        asked = false
    }

    private fun apply() {
        try {
            if (wanted && front && !asked && !pinned) {
                asked = true
                activity.startLockTask()
            } else if (!wanted && pinned) {
                activity.stopLockTask()
            }
        } catch (e: RuntimeException) { // turned off by the tablet's maker or an admin
            Log.w(TAG, "Could not change pinning", e)
        }
    }

    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION") // the only way to turn the screen on from here
    private fun wake() {
        if (!wanted) return
        try {
            activity.getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "BoothController:wake"
            ).acquire(WAKE_FOR_MS)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not wake the screen", e)
        }
    }

    private companion object {
        const val TAG = "TabletLock"
        const val WAKE_AFTER_MS = 700L
        const val WAKE_FOR_MS = 5_000L
    }
}
