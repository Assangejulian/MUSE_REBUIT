package com.muse.app

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.roundToInt

// Only a screen actually woken by this run can be put back to sleep.
// A user takeover is permanent for the remainder of the run.
internal class ScreenOwnership {
    private var owned = false
    private var takenOver = false

    fun acquired(startedDark: Boolean, restore: Boolean) {
        owned = startedDark && restore
    }

    fun userInput() {
        takenOver = true
    }

    fun mayRestore(state: DisplayState): Boolean = owned && !takenOver && state.ready && !state.secure
}

// A visible, cancellable indicator. Outside touches are only used as a yes/no
// signal. No coordinates, key events or screen content are collected.
internal class ScreenRestore private constructor(
    private val service: MuseAccessibilityService,
    private val ownership: ScreenOwnership,
) {
    private val windows = service.getSystemService(WindowManager::class.java)
    private val started = SystemClock.elapsedRealtime()
    private var indicator: FrameLayout? = null
    private fun dp(value: Int) = (service.resources.displayMetrics.density * value).roundToInt()

    private fun show() {
        val pill = object : FrameLayout(service) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    if (!service.dispatchingGesture || event.deviceId > 0) {
                        ownership.userInput()
                        post { cancel() }
                    }
                    return false
                }
                if (event.actionMasked == MotionEvent.ACTION_DOWN) ownership.userInput()
                return super.dispatchTouchEvent(event)
            }
        }.apply {
            contentDescription = service.getString(R.string.schedule_cancel_restore)
            addView(TextView(service).apply {
                setText(R.string.schedule_restore)
                setTextColor(0xfffff6ed.toInt())
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(10), dp(14), dp(10))
            })
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(0xf036312e.toInt())
            }
            setOnClickListener { cancel() }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(4)
            title = "Muse"
        }
        windows.addView(pill, params)
        indicator = pill
        service.screenRestore = this
    }

    fun cancel() {
        ownership.userInput()
        remove()
    }

    private fun remove() {
        if (service.screenRestore === this) service.screenRestore = null
        val pill = indicator ?: return
        indicator = null
        runCatching { windows.removeViewImmediate(pill) }
    }

    fun finish(completed: Boolean): Boolean {
        val monitored = indicator?.isShown == true && indicator?.isAttachedToWindow == true &&
            service.screenRestore === this && MuseAccessibilityService.instance === service
        remove()
        if (!completed || !monitored || SystemClock.elapsedRealtime() - started > 10 * 60_000L) return false
        if (Build.VERSION.SDK_INT >= 28 && ownership.mayRestore(service.displayState())) {
            return runCatching { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) }.getOrDefault(false)
        }
        return false
    }

    companion object {
        fun begin(request: WakeRequest, restore: Boolean): ScreenRestore? {
            if (Build.VERSION.SDK_INT < 28 || request.touched) return null
            val service = MuseAccessibilityService.instance ?: return null
            val ownership = ScreenOwnership().apply { acquired(request.startedDark, restore) }
            if (!ownership.mayRestore(service.displayState())) return null
            service.screenRestore?.cancel()
            return runCatching { ScreenRestore(service, ownership).apply { show() } }.getOrNull()
        }
    }
}
