package com.muse.app

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException

internal fun Context.screenReady(): Boolean {
    val keyguard = getSystemService(KeyguardManager::class.java)
    return getSystemService(PowerManager::class.java).isInteractive &&
        !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
}

internal class ScreenUnavailable : CancellationException("屏幕已关闭或锁定，已停止操作")

// Device actions continue in another app, outside Muse's activity window.
// A dim wake lock never wakes or unlocks a phone and yields to the power button.
internal class TaskScreen(private val context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val deadline = SystemClock.elapsedRealtime() + 10 * 60_000L
    private var lock: PowerManager.WakeLock? = null
    private var receiver: BroadcastReceiver? = null
    @Volatile var interrupted = false
        private set

    fun start(stop: () -> Unit) {
        val guard = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) {
                    interrupted = true
                    release()
                    stop()
                }
            }
        }
        ContextCompat.registerReceiver(context, guard, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver = guard
        hold()
    }

    fun checkReady() {
        if (interrupted || !context.screenReady()) {
            interrupted = true
            throw ScreenUnavailable()
        }
    }

    @Suppress("DEPRECATION")
    fun hold() {
        checkReady()
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0L || lock?.isHeld == true || !power.isWakeLockLevelSupported(PowerManager.SCREEN_DIM_WAKE_LOCK)) return
        try {
            lock = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "Muse:DeviceTask").apply {
                setReferenceCounted(false)
                acquire(remaining)
            }
        } catch (_: SecurityException) {
            // Screen state checks still apply if the device denies the wake lock.
        }
    }

    fun release() {
        lock?.let { if (it.isHeld) it.release() }
        lock = null
    }

    fun close() {
        release()
        receiver?.let { context.unregisterReceiver(it) }
        receiver = null
    }
}
