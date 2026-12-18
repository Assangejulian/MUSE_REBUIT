package com.muse.app

import android.os.Build
import android.provider.Settings
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.view.*
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import com.muse.design.CatppuccinPalette
import com.muse.design.paletteFor
import com.muse.design.themeMode
import com.muse.design.R as DesignR
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** A single fitted window. Only the visible ball or its control panel intercepts touch. */
class CotOverlay(private val service: Context) {
    private val windows = service.getSystemService(WindowManager::class.java)
    private val position = service.getSharedPreferences("muse_overlay", Context.MODE_PRIVATE)
    private var panel: Monitor? = null
    private var hiddenCount = 0
    private fun dp(value: Int) = (service.resources.displayMetrics.density * value).roundToInt()

    private data class Progress(
        val label: String = "Muse",
        val thoughtText: String = "",
        val step: Int = 0,
        val paused: Boolean = false,
        val startedAtMillis: Long = SystemClock.elapsedRealtime(),
    )

    private var progress = Progress()
    private var theme = "claude"
    private var onPause: (() -> Unit)? = null
    private var onStop: (() -> Unit)? = null

    fun canDraw() = Settings.canDrawOverlays(service)

    // All window changes and callbacks belong to the current run on the main thread.
    fun begin(theme: String, expanded: Boolean, pause: () -> Unit, stop: () -> Unit): Boolean {
        hide()
        onPause = pause
        onStop = stop
        progress = Progress(label = "正在准备")
        return display(theme, expanded)
    }

    fun end() {
        hide()
        onPause = null
        onStop = null
        progress = Progress()
    }

    fun update(label: String, step: Int, thinking: String) {
        progress = progress.copy(label = label, step = step, thoughtText = thinking.takeLast(3000))
        panel?.update(progress)
    }

    fun setPaused(paused: Boolean) {
        progress = progress.copy(paused = paused)
        panel?.update(progress)
    }

    fun collapse(theme: String) = display(theme, false)
    fun show(theme: String) = display(theme, true)

    fun reposition() {
        val open = panel?.expanded ?: return
        hide()
        display(theme, open)
    }

    private fun display(key: String, open: Boolean): Boolean {
        if (!canDraw()) {
            hide()
            return false
        }
        if (key != theme) hide()
        theme = key
        if (panel == null) {
            val night = service.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val monitor = Monitor(paletteFor(themeMode(theme), night == Configuration.UI_MODE_NIGHT_YES))
            if (hiddenCount > 0) monitor.root.visibility = View.INVISIBLE
            if (runCatching { windows.addView(monitor.root, monitor.params) }.isFailure) return false
            panel = monitor
        }
        panel?.update(progress)
        panel?.showCard(open)
        return panel != null
    }

    fun hide() {
        val old = panel ?: return
        panel = null
        old.root.removeCallbacks(old.clock)
        runCatching { windows.removeView(old.root) }
    }

    /** Suppress both the current window and any replacement during a gesture or capture. */
    internal suspend fun <T> whileHidden(settleMillis: Long, operation: suspend () -> T): T {
        var acquired = false
        try {
            val visible = withContext(Dispatchers.Main.immediate) {
                hiddenCount++
                acquired = true
                panel?.root?.visibility = View.INVISIBLE
                panel != null
            }
            if (visible) delay(settleMillis)
            return operation()
        } finally {
            if (acquired) withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (--hiddenCount == 0) panel?.root?.visibility = View.VISIBLE
            }
        }
    }

    private inner class Monitor(val colors: CatppuccinPalette) {
        private val bounds = if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windows.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            (metrics.bounds.width() - insets.left - insets.right) to
                (metrics.bounds.height() - insets.top - insets.bottom)
        } else service.resources.displayMetrics.run { widthPixels to heightPixels }
        private val width = bounds.first.coerceAtLeast(1)
        private val height = bounds.second.coerceAtLeast(1)
        private val size = minOf(dp(56), width, height)
        private val margin = minOf(dp(8), (width - size) / 2, (height - size) / 2)
        private var right = position.getBoolean("right", true)
        private var fraction = position.getFloat("height", 0.32f).coerceIn(0f, 1f)
        private val travel get() = height - size - 2 * margin
        private val ballY get() = margin + (travel * fraction).roundToInt()
        private val rtl = service.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        private fun edge(w: Int) = if (right != rtl) width - w - margin else margin
        val params = WindowManager.LayoutParams(
            size, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = edge(size)
            y = ballY
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        }

        val root = LinearLayout(service)
        private val orb = Orb(colors, ::moveBall, ::dockBall)
        private val card = LinearLayout(service)
        private val summary = label(15f, colors.text.toArgb())
        private val counter = label(13f, colors.subtext0.toArgb())
        private val stream = label(14f, colors.text.toArgb())
        private val scroll = ScrollView(service)
        private val details = LinearLayout(service)
        private var follow = true
        private var latest: Progress? = null
        private val pause = button(R.string.agent_overlay_pause, colors.lavender.toArgb()) { onPause?.invoke() }
        private val expand = button(R.string.agent_overlay_expand, colors.subtext0.toArgb()) {
            val show = details.visibility != View.VISIBLE
            details.visibility = if (show) View.VISIBLE else View.GONE
            expandLabel(show)
            if (show) updateStream()
            placeCard()
        }
        private fun expandLabel(show: Boolean) {
            expand.setText(if (show) R.string.agent_overlay_collapse else R.string.agent_overlay_expand)
        }

        val clock = object : Runnable {
            override fun run() {
                if (panel !== this@Monitor || card.visibility != View.VISIBLE) return
                updateCounter()
                root.postDelayed(this, 1_000)
            }
        }

        init {
            root.orientation = LinearLayout.VERTICAL
            root.addView(orb, size, size)
            root.addView(card, -1, -2)
            orb.setOnClickListener { showCard(true) }
            orb.setOnLongClickListener { if (onPause == null) hide() else onPause?.invoke(); true }
            card.visibility = View.GONE
            card.orientation = LinearLayout.VERTICAL
            card.setPadding(dp(10), dp(12), dp(10), dp(4))
            card.background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(this@Monitor.colors.base.toArgb())
                setStroke(dp(1), this@Monitor.colors.surface1.toArgb())
            }
            val status = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), 0, 0, 0)
                for (view in listOf(summary, counter)) {
                    view.maxLines = 1
                    view.ellipsize = TextUtils.TruncateAt.END
                    addView(view)
                }
            }
            val header = LinearLayout(service).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(status, LinearLayout.LayoutParams(0, -2, 1f))
                addView(button(R.string.agent_overlay_minimize, colors.subtext0.toArgb()) { showCard(false) }, dp(52), dp(48))
            }
            card.addView(header, -1, -2)
            val actions = LinearLayout(service).apply {
                val stop = button(R.string.agent_overlay_stop, colors.red.toArgb()) {
                    onStop?.invoke() ?: hide()
                }
                if (onStop == null) {
                    pause.visibility = View.GONE
                    expand.visibility = View.GONE
                    stop.setText(R.string.agent_overlay_close)
                }
                for (control in listOf(expand, pause, stop)) addView(control, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            card.addView(actions, -1, -2)
            details.orientation = LinearLayout.VERTICAL
            details.visibility = View.GONE
            scroll.addView(stream, -1, -2)
            scroll.setOnScrollChangeListener { view, _, _, _, _ -> follow = !view.canScrollVertically(1) }
            details.addView(scroll, -1, (height - dp(192)).coerceIn(dp(28), dp(136)))
            details.addView(button(R.string.agent_overlay_close, colors.lavender.toArgb()) {
                hide()
            }, -1, dp(48))
            card.addView(details, -1, -2)
        }

        private fun refreshWindow() {
            if (panel === this) runCatching { windows.updateViewLayout(root, params) }.onFailure { hide() }
        }

        private fun placeCard() {
            params.width = minOf(dp(328), width - 2 * margin)
            root.measure(
                View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height - 2 * margin, View.MeasureSpec.AT_MOST),
            )
            params.x = edge(params.width)
            params.y = (ballY + size / 2 - root.measuredHeight / 2)
                .coerceIn(margin, (height - root.measuredHeight - margin).coerceAtLeast(margin))
            refreshWindow()
        }

        val expanded get() = card.visibility == View.VISIBLE

        fun showCard(open: Boolean) {
            root.removeCallbacks(clock)
            orb.visibility = if (open) View.GONE else View.VISIBLE
            card.visibility = if (open) View.VISIBLE else View.GONE
            details.visibility = View.GONE
            expandLabel(false)
            if (open) {
                if (onStop != null) clock.run()
                placeCard()
            } else {
                params.width = size
                params.x = edge(size)
                params.y = ballY
                refreshWindow()
            }
        }

        private fun moveBall(dx: Float, dy: Float) {
            params.x = (edge(size) + (if (rtl) -dx else dx).roundToInt()).coerceIn(margin, width - size - margin)
            params.y = (ballY + dy.roundToInt()).coerceIn(margin, height - size - margin)
            refreshWindow()
        }

        private fun dockBall(save: Boolean) {
            if (save) {
                right = (params.x + size / 2 >= width / 2) != rtl
                fraction = (params.y - margin).toFloat() / travel.coerceAtLeast(1)
                position.edit().putBoolean("right", right).putFloat("height", fraction).apply()
            }
            params.x = edge(size)
            params.y = ballY
            refreshWindow()
        }

        fun update(state: Progress) {
            val previous = latest
            latest = state
            if (previous?.step != state.step || previous.paused != state.paused ||
                previous.label != state.label) {
                val text = if (state.paused) "已暂停" else state.label
                orb.show(text, state.paused)
                summary.text = text
                pause.setText(if (state.paused) R.string.agent_overlay_resume else R.string.agent_overlay_pause)
                if (card.visibility == View.VISIBLE) updateCounter()
            }
            if (details.visibility == View.VISIBLE) updateStream()
        }

        private fun updateStream() {
            val state = latest ?: return
            val value = state.thoughtText.ifBlank { state.label }
            if (stream.text != value) {
                stream.text = value
                if (follow) scroll.post { if (follow) scroll.scrollTo(0, stream.height) }
            }
        }

        private fun updateCounter() {
            val state = latest ?: return
            val seconds = (SystemClock.elapsedRealtime() - state.startedAtMillis).coerceAtLeast(0) / 1000
            counter.visibility = if (onStop == null) View.GONE else View.VISIBLE
            counter.text = service.getString(R.string.agent_overlay_status, state.step, seconds / 60, seconds % 60)
        }

        private fun label(size: Float, color: Int) = TextView(service).apply {
            textSize = size
            setTextColor(color)
            typeface = resources.getFont(DesignR.font.poppins_regular)
        }

        private fun button(label: Int, color: Int, action: () -> Unit) = Button(service).apply {
            setText(label)
            setTextColor(color)
            setPadding(0, 0, 0, 0)
            textSize = 14f
            typeface = resources.getFont(DesignR.font.poppins_semibold)
            background = null
            setOnClickListener { action() }
        }
    }

    /** A short pulse on meaningful changes, with no idle animation loop. */
    private inner class Orb(
        private val colors: CatppuccinPalette,
        private val move: (Float, Float) -> Unit,
        private val dock: (Boolean) -> Unit,
    ) : View(service) {
        private val slop = ViewConfiguration.get(service).scaledTouchSlop
        private var startX = 0f
        private var startY = 0f
        private var dragging = false
        private var longPressed = false
        private val hold = Runnable { longPressed = performLongClick() }

        override fun performClick(): Boolean = super.performClick()

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    dragging = false
                    longPressed = false
                    postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (abs(dx) > slop || abs(dy) > slop) dragging = true
                    if (dragging) {
                        removeCallbacks(hold)
                        move(dx, dy)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(hold)
                    val released = event.actionMasked == MotionEvent.ACTION_UP
                    if (dragging) dock(released) else if (released && !longPressed) performClick()
                }
            }
            return true
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(hold)
            super.onDetachedFromWindow()
        }

        private val mark = requireNotNull(ContextCompat.getDrawable(service, R.drawable.muse_mark)).mutate().apply {
            setTint(colors.lavender.toArgb())
        }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val halo = RadialGradient(28f, 28f, 28f,
            intArrayOf(colors.mauve.toArgb(), colors.mauve.copy(alpha = 0.48f).toArgb(), colors.mauve.copy(alpha = 0f).toArgb()),
            floatArrayOf(0f, 0.76f, 1f), Shader.TileMode.CLAMP)
        private var paused = false
        private var started = 0L

        fun show(summary: String, stopped: Boolean) {
            paused = stopped
            contentDescription = if (onStop == null) service.getString(R.string.agent_overlay_idle) else service.getString(R.string.agent_overlay_description, summary)
            started = if (paused || !android.animation.ValueAnimator.areAnimatorsEnabled()) 0L else SystemClock.uptimeMillis()
            invalidate()
        }

        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

        override fun onDraw(canvas: Canvas) {
            canvas.save()
            canvas.scale(width / 56f, height / 56f)
            val pulse = if (started == 0L) 0f else (1f - (SystemClock.uptimeMillis() - started) / 1150f).coerceIn(0f, 1f)
            paint.style = Paint.Style.FILL
            if (!paused) {
                paint.shader = halo
                paint.alpha = (125 + 130 * pulse).roundToInt()
                canvas.drawCircle(28f, 28f, 28f, paint)
                paint.shader = null
            }
            paint.color = colors.base.toArgb()
            canvas.drawCircle(28f, 28f, 22f, paint)
            paint.style = Paint.Style.STROKE
            paint.color = if (paused) colors.subtext0.toArgb() else colors.mauve.toArgb()
            paint.strokeWidth = 1.5f + pulse
            canvas.drawCircle(28f, 28f, 22f, paint)
            if (paused) {
                paint.style = Paint.Style.FILL
                canvas.drawRoundRect(21f, 19f, 26f, 37f, 2f, 2f, paint)
                canvas.drawRoundRect(30f, 19f, 35f, 37f, 2f, 2f, paint)
            } else {
                mark.setBounds(14, 14, 42, 42)
                mark.draw(canvas)
            }
            canvas.restore()
            if (pulse > 0f) postInvalidateOnAnimation()
        }
    }
}
