package com.muse.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.muse.memory.ScheduleEntity
import com.muse.memory.ScheduleStrategy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal data class DisplayState(val interactive: Boolean, val locked: Boolean, val secure: Boolean) {
    val ready get() = interactive && !locked
}

internal fun Context.displayState(): DisplayState {
    val keyguard = getSystemService(KeyguardManager::class.java)
    val locked = keyguard.isDeviceLocked
    return DisplayState(
        interactive = getSystemService(PowerManager::class.java).isInteractive,
        locked = keyguard.isKeyguardLocked || locked,
        secure = keyguard.isDeviceSecure || keyguard.isKeyguardSecure || locked,
    )
}

internal enum class ScreenPlan { RUN, WAIT, WAKE, SKIP }

internal fun ScheduleEntity.screenPlan(state: DisplayState): ScreenPlan = when {
    strategy == ScheduleStrategy.REMIND || state.ready -> ScreenPlan.RUN
    strategy == ScheduleStrategy.UNLOCK || waitingForUnlock -> ScreenPlan.WAIT
    mode != "task" -> ScreenPlan.RUN
    state.secure -> ScreenPlan.WAIT
    wakeScreen -> ScreenPlan.WAKE
    else -> ScreenPlan.SKIP
}

// Only the service holding the task mutex may start this short-lived, private activity.
// Do not put a task prompt, model input or credentials in the launch intent.
internal class WakeRequest {
    val ready = CompletableDeferred<Boolean>()
    var activity: ScheduledWakeActivity? = null
    var startedDark = false
    var touched = false
    private val id = java.util.UUID.randomUUID().toString()

    suspend fun launch(context: Context, timeoutMillis: Long = 8_000): Boolean {
        val before = context.displayState()
        if (before.ready) return true
        if (before.secure || active != null) return false
        active = this
        try {
            val intent = Intent(context, ScheduledWakeActivity::class.java)
                .putExtra(EXTRA, id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            try {
                context.startActivity(intent)
            } catch (_: SecurityException) {
                return false
            } catch (_: android.content.ActivityNotFoundException) {
                return false
            }
            return withTimeoutOrNull(timeoutMillis) {
                if (!ready.await()) return@withTimeoutOrNull false
                // Wait for the window to leave and for the keyguard transition to finish.
                while (true) {
                    val state = context.displayState()
                    if (state.secure) return@withTimeoutOrNull false
                    if (state.ready && activity == null) break
                    delay(80)
                }
                true
            } ?: false
        } finally {
            active = null
            activity?.finishAndRemoveTask()
            activity = null
        }
    }

    companion object {
        private const val EXTRA = "wake_request"
        private var active: WakeRequest? = null
        fun forIntent(intent: Intent): WakeRequest? =
            active?.takeIf { it.id == intent.getStringExtra(EXTRA) && !it.ready.isCompleted }
    }
}

class ScheduledWakeActivity : Activity() {
    private var request: WakeRequest? = null
    private var attempted = false

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pending = WakeRequest.forIntent(intent)
        val state = displayState()
        if (pending == null || state.secure || state.ready || savedInstanceState != null) {
            pending?.ready?.complete(state.ready && !state.secure)
            finishAndRemoveTask()
            return
        }
        request = pending
        pending.activity = this
        pending.startedDark = !state.interactive
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        setContentView(TextView(this).apply {
            gravity = Gravity.CENTER
            setText(R.string.schedule_waking)
            textSize = 18f
            setTextColor(0xfff7f3ed.toInt())
            setBackgroundColor(0xff161513.toInt())
        })
    }

    override fun onPostResume() {
        super.onPostResume()
        window.decorView.post {
            if (attempted || isFinishing || isDestroyed || request == null) return@post
            attempted = true
            val state = displayState()
            when {
                state.secure -> complete(false)
                !state.locked -> complete(true)
                else -> {
                    val manager = getSystemService(KeyguardManager::class.java)
                    // Only a non-secure swipe screen can reach this call.
                    try {
                        manager.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                            override fun onDismissSucceeded() = complete(true)
                            override fun onDismissCancelled() = complete(false)
                            override fun onDismissError() = complete(false)
                        })
                    } catch (_: SecurityException) {
                        complete(false)
                    }
                }
            }
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        request?.touched = true
    }

    private fun complete(success: Boolean) {
        val pending = request ?: return
        if (pending.ready.isCompleted || isFinishing || isDestroyed) return
        // With no swipe screen, resume can precede the display power transition.
        if (success && !displayState().interactive) {
            window.decorView.postDelayed({ complete(true) }, 80)
            return
        }
        finishAndRemoveTask()
        pending.ready.complete(success)
    }

    override fun onDestroy() {
        request?.let {
            if (it.activity === this) it.activity = null
            it.ready.complete(false)
        }
        request = null
        super.onDestroy()
    }
}
