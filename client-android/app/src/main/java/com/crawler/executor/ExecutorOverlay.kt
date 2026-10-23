package com.crawler.executor

import android.content.Context
import android.content.ComponentCallbacks
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import kotlin.math.abs
import kotlin.math.roundToInt

/** A small, touch-bounded status window owned by TaskLoopService. */
class ExecutorOverlay(context: Context, private val onStop: () -> Unit) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val windows = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val slop = ViewConfiguration.get(app).scaledTouchSlop
    private var root: LinearLayout? = null
    private var bubble: TextView? = null
    private var panel: LinearLayout? = null
    private var heading: TextView? = null
    private var status: TextView? = null
    private var task: TextView? = null
    private var counts: TextView? = null
    private var progress: TextView? = null
    private var timing: TextView? = null
    private var health: TextView? = null
    private var quota: TextView? = null
    private var recent: TextView? = null
    private var errorNotice: TextView? = null
    private var bodyContent: LinearLayout? = null
    private var bodyScroller: ScrollView? = null
    private var layout: WindowManager.LayoutParams? = null
    private var expanded = false
    private var dockRight = true
    private var savedY = -1
    private var latest = ExecutorState.ui.value
    private var callbacksRegistered = false
    private var refreshPending = false
    private var appliedGeometry: List<Int>? = null
    private var lastSafe: Rect? = null
    private var touchDragging = false
    private val configurationCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) = scheduleBoundsRefresh()
        override fun onLowMemory() = Unit
    }

    /** Service lifecycle calls this on the main thread; failure never stops the executor. */
    fun show(): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ExecutorState.log("悬浮窗显示失败：请从主线程调用")
            return false
        }
        if (!Settings.canDrawOverlays(app)) {
            ExecutorState.log("悬浮窗未显示：尚未允许显示在其他应用上层")
            return false
        }
        if (root != null) return true
        val view = buildWindow()
        val safe = usableScreen()
        val width = desiredWidth(safe)
        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            // x/y are local to the system-inset parent frame, not the physical display.
            gravity = Gravity.TOP or Gravity.LEFT
            x = if (dockRight) safe.right - width else safe.left
            y = if (savedY >= 0) savedY else safe.top + dp(88)
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                setFitInsetsIgnoringVisibility(true)
            }
            title = "爬虫执行器状态"
        }
        root = view
        layout = params
        render(latest)
        return try {
            windows.addView(view, params)
            appliedGeometry = listOf(params.x, params.y, params.width, params.height)
            app.registerComponentCallbacks(configurationCallbacks)
            callbacksRegistered = true
            view.requestApplyInsets()
            scheduleBoundsRefresh()
            true
        } catch (error: RuntimeException) {
            clearViews()
            ExecutorState.log("悬浮窗显示失败：${error.javaClass.simpleName}")
            false
        }
    }

    fun update(state: ExecutorState.Ui) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            latest = state
            render(state)
        } else {
            main.post { latest = state; render(state) }
        }
    }

    fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { hide() }
            return
        }
        val view = root ?: return
        savedY = layout?.y ?: savedY
        try {
            windows.removeViewImmediate(view)
        } catch (_: RuntimeException) {
            // Permission revocation or WindowManager may already have removed it.
        } finally {
            clearViews()
        }
    }

    private fun buildWindow(): LinearLayout {
        val outer = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dp(8).toFloat()
            clipToOutline = true
            setOnApplyWindowInsetsListener { _, insets -> scheduleBoundsRefresh(); insets }
            addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) scheduleBoundsRefresh()
            }
        }
        bubble = label("待机\n展开", 12f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(3), dp(5), dp(3), dp(5))
            background = rounded(ConsoleColors.Primary.toArgb(), 18)
            contentDescription = "执行器状态，点按展开，拖动移动"
            setOnClickListener { setExpanded(true) }
            setOnTouchListener(DragTouchListener())
        }
        outer.addView(bubble, LinearLayout.LayoutParams(-1, dp(56)))
        panel = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 16).apply { setStroke(dp(1), ConsoleColors.Line.toArgb()) }
            visibility = if (expanded) View.VISIBLE else View.GONE
        }
        val header = LinearLayout(app).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
            background = rounded(ConsoleColors.PrimarySoft.toArgb(), 16)
            contentDescription = "执行器详情，拖动移动，点按收起"
            setOnClickListener { setExpanded(false) }
            setOnTouchListener(DragTouchListener())
        }
        heading = label("● 执行器详情", 14f, ConsoleColors.Primary.toArgb()).apply { typeface = Typeface.DEFAULT_BOLD }
        header.addView(heading, LinearLayout.LayoutParams(0, dp(48), 1f))
        header.addView(action("收起", ConsoleColors.PrimarySoft.toArgb(), ConsoleColors.Primary.toArgb()) { setExpanded(false) },
            LinearLayout.LayoutParams(dp(56), dp(48)))
        panel!!.addView(header, LinearLayout.LayoutParams(-1, dp(48)))
        bodyContent = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }
        fun text(value: String, size: Float = 12f, color: Int = ConsoleColors.Ink.toArgb()): TextView =
            label(value, size, color).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
                bodyContent!!.addView(this, LinearLayout.LayoutParams(-1, -2))
            }
        fun section(title: String) {
            val line = View(app).apply { setBackgroundColor(ConsoleColors.Line.toArgb()) }
            bodyContent!!.addView(line, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10); bottomMargin = dp(9) })
            text(title, 11f, ConsoleColors.Muted.toArgb()).apply {
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, 0, dp(5))
            }
        }
        status = text("未启动", 13f).apply { typeface = Typeface.DEFAULT_BOLD }
        section("当前任务")
        task = text("当前没有执行中的任务")
        section("本轮进度")
        timing = text("阶段待确认")
        progress = text("领取任务后显示本轮统计").apply {
            setPadding(dp(9), dp(8), dp(9), dp(8))
            background = rounded(ConsoleColors.Background.toArgb(), 9)
        }
        section("能力与请求限制")
        health = text("能力状态待采样", 11f)
        quota = text("请求用量待刷新", 12f).apply { setPadding(0, dp(7), 0, 0) }
        section("最近记录")
        errorNotice = text("", 11f, ConsoleColors.Error.toArgb()).apply {
            maxLines = 4; ellipsize = TextUtils.TruncateAt.END; visibility = View.GONE
            setPadding(0, 0, 0, dp(6))
        }
        recent = text("暂无运行记录", 11f, ConsoleColors.Muted.toArgb()).apply {
            maxLines = 4; ellipsize = TextUtils.TruncateAt.END
        }
        counts = text("本次启动 · 成功 0 / 失败 0", 11f, ConsoleColors.Muted.toArgb()).apply { setPadding(0, dp(10), 0, 0) }
        bodyScroller = ScrollView(app).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(bodyContent, FrameLayout.LayoutParams(-1, -2))
        }
        panel!!.addView(bodyScroller, LinearLayout.LayoutParams(-1, 0))
        val actions = LinearLayout(app).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        actions.addView(action("打开 APP", ConsoleColors.Primary.toArgb()) {
            try {
                app.startActivity(Intent(app, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                })
            } catch (error: RuntimeException) { ExecutorState.log("打开执行器失败：${error.javaClass.simpleName}") }
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        actions.addView(action("停止采集", ConsoleColors.ErrorSoft.toArgb(), ConsoleColors.Error.toArgb()) { onStop() },
            LinearLayout.LayoutParams(0, dp(48), 1f))
        panel!!.addView(actions, LinearLayout.LayoutParams(-1, dp(64)))
        outer.addView(panel, LinearLayout.LayoutParams(-1, -2))
        bubble!!.visibility = if (expanded) View.GONE else View.VISIBLE
        return outer
    }

    private fun render(state: ExecutorState.Ui) {
        val content = ExecutorOverlayText.build(state)
        val color = when (content.tone) {
            ExecutorOverlayText.Tone.ERROR -> ConsoleColors.Error.toArgb()
            ExecutorOverlayText.Tone.WAITING -> ConsoleColors.Warning.toArgb()
            ExecutorOverlayText.Tone.RUNNING -> ConsoleColors.Primary.toArgb()
            ExecutorOverlayText.Tone.IDLE -> ConsoleColors.Muted.toArgb()
        }
        bubble?.text = content.bubble
        bubble?.background = rounded(color, 18)
        bubble?.contentDescription = "执行器：${content.status}，点按展开，拖动移动"
        heading?.setTextColor(color)
        status?.text = content.status
        status?.setTextColor(color)
        task?.text = content.task
        timing?.text = content.timing
        progress?.text = content.progress
        health?.text = content.health
        quota?.text = content.quota
        recent?.text = "最近日志 · ${content.recent}"
        errorNotice?.text = content.error.orEmpty()
        errorNotice?.visibility = if (content.error == null) View.GONE else View.VISIBLE
        recent?.setTextColor(if (content.recentError) ConsoleColors.Error.toArgb() else ConsoleColors.Muted.toArgb())
        counts?.text = content.counts
        scheduleBoundsRefresh()
    }

    private fun setExpanded(value: Boolean) {
        expanded = value
        bubble?.visibility = if (value) View.GONE else View.VISIBLE
        panel?.visibility = if (value) View.VISIBLE else View.GONE
        val params = layout ?: return
        val safe = usableScreen()
        params.width = desiredWidth(safe)
        params.x = if (dockRight) safe.right - params.width else safe.left
        clampPosition(snapToSide = true)
    }

    private inner class DragTouchListener : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var initialX = 0
        private var initialY = 0
        private var dragged = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val params = layout ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDragging = true
                    downX = event.rawX
                    downY = event.rawY
                    initialX = params.x
                    initialY = params.y
                    dragged = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragged && (abs(dx) > slop || abs(dy) > slop)) dragged = true
                    if (dragged) {
                        params.x = initialX + dx.roundToInt()
                        params.y = initialY + dy.roundToInt()
                        clampPosition()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    touchDragging = false
                    if (dragged) {
                        val safe = usableScreen()
                        dockRight = params.x + params.width / 2 >= safe.centerX()
                        params.x = if (dockRight) safe.right - params.width else safe.left
                        clampPosition(snapToSide = true)
                    } else {
                        view.performClick()
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    touchDragging = false
                    dockRight = params.x + params.width / 2 >= usableScreen().centerX()
                    clampPosition(snapToSide = true)
                    return true
                }
            }
            return false
        }
    }

    private fun clampPosition(snapToSide: Boolean = false) {
        val view = root ?: return
        val params = layout ?: return
        val safe = usableScreen()
        if (expanded && safe.height() < dp(160)) {
            expanded = false
            panel?.visibility = View.GONE
            bubble?.visibility = View.VISIBLE
        }
        val width = desiredWidth(safe)
        if (expanded) bodyContent?.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val placement = ExecutorOverlayGeometry.fit(safe.left, safe.top, safe.right, safe.bottom,
            width, dp(if (expanded) 112 else 56), if (expanded) bodyContent?.measuredHeight ?: 0 else 0,
            params.x, params.y, dockRight, !touchDragging && (snapToSide || lastSafe != safe || params.width != width))
        if (expanded) bodyScroller?.layoutParams = LinearLayout.LayoutParams(-1, placement.bodyHeight)
        params.width = placement.width
        params.height = placement.height
        params.x = placement.x
        params.y = placement.y
        lastSafe = Rect(safe)
        savedY = params.y
        updateLayout()
    }

    private fun scheduleBoundsRefresh() {
        val view = root ?: return
        if (refreshPending) return
        refreshPending = true
        view.post {
            refreshPending = false
            if (root === view) clampPosition()
        }
    }

    private fun updateLayout() {
        val view = root ?: return
        val params = layout ?: return
        val geometry = listOf(params.x, params.y, params.width, params.height)
        if (geometry == appliedGeometry) return
        try {
            windows.updateViewLayout(view, params)
            appliedGeometry = geometry
        } catch (error: RuntimeException) {
            hide()
            ExecutorState.log("悬浮窗已关闭：${error.javaClass.simpleName}")
        }
    }

    private fun usableScreen(): Rect {
        val screen = if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windows.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            // WindowManager already shifts the parent past these insets. Only subtract
            // their size here; adding top/left again would apply the safe area twice.
            Rect(0, 0, (metrics.bounds.width() - insets.left - insets.right).coerceAtLeast(1),
                (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(1))
        } else {
            val size = Point()
            // Legacy Display.getSize supplies the app-usable display; WindowManager
            // continues to fit TYPE_PHONE/TYPE_APPLICATION_OVERLAY around system UI.
            @Suppress("DEPRECATION")
            windows.defaultDisplay.getSize(size)
            Rect(0, 0, size.x.coerceAtLeast(1), size.y.coerceAtLeast(1))
        }
        val marginX = dp(6).coerceAtMost((screen.width() - 1) / 2)
        val marginY = dp(6).coerceAtMost((screen.height() - 1) / 2)
        return Rect(marginX, marginY, screen.right - marginX, screen.bottom - marginY)
    }

    private fun desiredWidth(safe: Rect): Int =
        dp(if (expanded) 300 else 56).coerceAtMost(safe.width()).coerceAtLeast(1)

    private fun label(text: String, size: Float, color: Int): TextView = TextView(app).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun action(text: String, color: Int, foreground: Int = Color.WHITE, onClick: () -> Unit): TextView =
        label(text, 13f, foreground).apply {
            gravity = Gravity.CENTER
            background = rounded(color, 8)
            isClickable = true
            isFocusable = false
            contentDescription = text
            setOnClickListener { onClick() }
        }

    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun clearViews() {
        if (callbacksRegistered) {
            app.unregisterComponentCallbacks(configurationCallbacks)
            callbacksRegistered = false
        }
        refreshPending = false
        appliedGeometry = null
        root = null
        bubble = null
        panel = null
        heading = null
        status = null
        task = null
        counts = null
        progress = null
        timing = null
        health = null
        quota = null
        recent = null
        errorNotice = null
        bodyContent = null
        bodyScroller = null
        lastSafe = null
        touchDragging = false
        layout = null
    }

    private fun dp(value: Int): Int = (value * app.resources.displayMetrics.density).roundToInt()
}
