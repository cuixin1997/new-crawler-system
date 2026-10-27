package com.crawler.executor

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 无障碍能力桥：脚本包声明 accessibility 且用户开启服务后，经 BaseTask.ui 使用。
 * 方法名用 snake_case——这是直接暴露给 Python 调用的门面。
 *
 * 示例：
 *   self.ui.wait_text("登录", 10)
 *   self.ui.click_text("登录")
 *   self.ui.set_text_by_id("com.xxx:id/phone", "13800000000")
 *   nodes = json.loads(self.ui.dump())
 *   path = self.ui.screenshot()
 */
class UiBridge @JvmOverloads constructor(
    private val context: Context,
    private val hookTarget: String? = null,
    private val active: () -> Boolean = { true },
    private val onLog: (String) -> Unit = { ExecutorState.log(it) },
    private val launchPreparation: AppCommands.LaunchPreparation? = null,
) {

    companion object {
        private const val XHS_PACKAGE = "com.xingin.xhs"
        private val PACKAGE_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")
        private val XHS_DEEP_LINK = Regex("xhsdiscover://(item|user)/[A-Za-z0-9_-]{1,128}")
        private const val MAX_VISITED = 2000
        private const val MAX_RESULTS = 400
        private val SCREENSHOT_LOCK = Any()
    }

    private val svc: AccessibilityBridge
        get() {
            checkActive()
            return AccessibilityBridge.instance()
            ?: throw IllegalStateException("无障碍服务未连接（APP 状态页可跳转系统设置开启）")
        }

    // ---------------- 页面入口 ----------------

    /** 启动已安装应用的桌面入口；仅接受包名，找不到可启动入口时返回 false。 */
    fun launch_app(package_name: String): Boolean {
        require(PACKAGE_NAME.matches(package_name)) { "无效的应用包名" }
        if (launchPreparation != null && package_name == hookTarget) {
            check(Looper.myLooper() != Looper.getMainLooper()) { "应用控制命令必须在后台线程调用" }
            // AppCommands owns the bounded preparation guard; do not wait for cooldown before its deadline exists.
            if (Thread.currentThread().isInterrupted)
                throw CancellationException("任务已停止或超时，停止应用准备")
            check(AccessibilityBridge.instance() != null) { "无障碍服务未连接（APP 状态页可跳转系统设置开启）" }
        } else {
            requireWorker()
            svc // Preserve the legacy UI capability's connected-accessibility requirement.
        }
        return applicationCommand("openApp", package_name) { it.openApp(package_name) }
    }

    /** 只允许小红书笔记/用户页的标准链接，并强制交给小红书处理。 */
    fun open_xhs_deeplink(url: String): Boolean {
        requireWorker()
        require(XHS_DEEP_LINK.matches(url)) {
            "仅支持 xhsdiscover://item/<id> 或 xhsdiscover://user/<id>"
        }
        svc
        return applicationCommand("openUrl", XHS_PACKAGE) { it.openUrl(XHS_PACKAGE, url) }
    }

    /** Keep the legacy Boolean API while retaining the native reason, without recording the URL. */
    private fun applicationCommand(operation: String, pkg: String, command: (AppCommands) -> String): Boolean {
        val started = System.nanoTime()
        fun elapsed() = (System.nanoTime() - started) / 1_000_000L
        fun diagnostic(line: String) { runCatching { onLog(line) } }
        diagnostic("应用命令 $operation $pkg：开始")
        var summary = ""
        try {
            val preparing = operation == "openApp" && pkg == hookTarget && launchPreparation != null
            val raw = command(AppCommands(context, { active() }, { summary = it }, hookTarget, launchPreparation))
            val result = JSONObject(raw)
            if (preparing) {
                // The native command already checked the complete policy before success. Re-entering the
                // unbounded supplier here could wait outside the command's deadline after a failure too.
                if (Thread.currentThread().isInterrupted)
                    throw CancellationException("任务已停止或超时，停止应用准备")
            } else checkActive()
            val prefix = summary.ifBlank { "应用命令 $operation $pkg：${result.optString("code")}" }
            diagnostic("$prefix；${result.optString("message").take(500)}；requestAccepted=${result.opt("requestAccepted")}" +
                "；foregroundConfirmed=${result.opt("foregroundConfirmed")}；hookReady=${result.opt("hookReady")}" +
                "；耗时 ${elapsed()}ms")
            return result.optBoolean("ok")
        } catch (failure: Exception) {
            diagnostic("应用命令 $operation $pkg 异常：${failure.javaClass.simpleName}；耗时 ${elapsed()}ms")
            throw failure
        }
    }

    /** 当前无障碍活动窗口的包名；窗口切换期间可能为空。 */
    fun foreground_package(): String {
        requireWorker()
        val root = svc.rootInActiveWindow ?: return ""
        return try { root.packageName?.toString().orEmpty() } finally { root.recycle() }
    }

    // ---------------- 点击 ----------------

    /** 按文案点击（contains=true 改为包含匹配；index=同文案第几个，0 起）。成功返回 true */
    @JvmOverloads
    fun click_text(text: String, contains: Boolean = false, index: Int = 0, jitter_px: Int = 3): Boolean =
        clickQuery(JSONObject().put(if (contains) "text_contains" else "text", text), index, jitter_px)

    /** 按资源 id 点击，如 "com.android.settings:id/title" */
    @JvmOverloads
    fun click_id(viewId: String, index: Int = 0, jitter_px: Int = 3): Boolean =
        clickQuery(JSONObject().put("id", viewId), index, jitter_px)

    /** 按内容描述点击 */
    @JvmOverloads
    fun click_desc(desc: String, contains: Boolean = false, index: Int = 0, jitter_px: Int = 3): Boolean =
        clickQuery(JSONObject().put(if (contains) "desc_contains" else "desc", desc), index, jitter_px)

    /** 按屏幕像素坐标轻触；越界返回 false，脚本线程等待手势完成 */
    @JvmOverloads
    fun tap(x: Int, y: Int, jitter_px: Int = 3): Boolean {
        requireWorker()
        val bounds = screenBounds()
        if (x !in bounds.left until bounds.right || y !in bounds.top until bounds.bottom) return false
        val point = randomPoint(x, y, jitter_px, bounds)
        return gesture(point, point, 80)
    }

    @JvmOverloads
    fun click_center(selectorJson: String, index: Int = 0, jitter_px: Int = 3): Boolean =
        clickQuery(UiCommandSupport.selector(selectorJson), index, jitter_px)

    @JvmOverloads
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, duration_ms: Int = 300, jitter_px: Int = 3): Boolean {
        requireWorker()
        validateDuration(duration_ms)
        val bounds = screenBounds()
        if (!bounds.valid()) return false
        return swipeGesture(randomPoint(x1, y1, jitter_px, bounds), randomPoint(x2, y2, jitter_px, bounds),
            duration_ms, jitter_px, bounds)
    }

    @JvmOverloads
    fun long_press(x: Int, y: Int, duration_ms: Int = 600, jitter_px: Int = 3): Boolean {
        requireWorker()
        validateDuration(duration_ms)
        val bounds = screenBounds()
        if (!bounds.valid()) return false
        val point = randomPoint(x, y, jitter_px, bounds)
        return gesture(point, point, duration_ms)
    }

    // ---------------- 输入 ----------------

    @JvmOverloads
    fun set_text_by_id(viewId: String, value: String, index: Int = 0): Boolean =
        setTextQuery(JSONObject().put("id", viewId), value, index)

    @JvmOverloads
    fun set_text_by_text(text: String, value: String, contains: Boolean = false, index: Int = 0): Boolean =
        setTextQuery(JSONObject().put(if (contains) "text_contains" else "text", text), value, index)

    @JvmOverloads
    fun set_text(selectorJson: String, value: String, index: Int = 0): Boolean =
        setTextQuery(UiCommandSupport.selector(selectorJson), value, index)

    /** Numeric bounds are returned here; dump() keeps its legacy bounds text too. */
    fun find_all(selectorJson: String): String {
        requireWorker()
        val query = UiCommandSupport.selector(selectorJson)
        val out = JSONArray()
        visitNodes { _, node ->
            if (UiCommandSupport.matches(query, node)) out.put(node)
            out.length() < MAX_RESULTS
        }
        checkActive()
        return out.toString()
    }

    /** JSON for the first matching node, or null when the bounded wait expires. */
    @JvmOverloads
    fun wait_for(selectorJson: String, timeout: Int = 10): String? {
        requireWorker()
        val query = UiCommandSupport.selector(selectorJson)
        val deadline = waitDeadline(timeout)
        while (true) {
            var found: JSONObject? = null
            visitNodes { _, node ->
                if (UiCommandSupport.matches(query, node)) found = node
                found == null
            }
            checkActive()
            if (found != null) return found.toString()
            if (SystemClock.elapsedRealtime() >= deadline) return null
            pause(deadline)
        }
    }

    // ---------------- 等待（轮询，300ms 间隔） ----------------

    /** 等文案出现 */
    @JvmOverloads
    fun wait_text(text: String, timeoutSeconds: Int = 10): Boolean {
        return wait_for(JSONObject().put("text_contains", text).toString(), timeoutSeconds) != null
    }

    /** 等文案消失（如加载框） */
    @JvmOverloads
    fun wait_gone_text(text: String, timeoutSeconds: Int = 10): Boolean {
        requireWorker()
        val deadline = waitDeadline(timeoutSeconds)
        val query = JSONObject().put("text_contains", text)
        while (true) {
            var found = false
            val knownWindow = visitNodes { _, node ->
                if (UiCommandSupport.matches(query, node)) found = true
                !found
            }
            checkActive()
            if (knownWindow && !found) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            pause(deadline)
        }
    }

    // ---------------- 滚动 / 全局键 ----------------

    /** 在可见纵向容器内触屏滑动；无法识别容器时使用屏幕中部。 */
    @JvmOverloads
    fun scroll_down(jitter_px: Int = 3): Boolean = scroll(true, jitter_px)

    @JvmOverloads
    fun scroll_up(jitter_px: Int = 3): Boolean = scroll(false, jitter_px)

    /** 全局返回键 */
    fun back() {
        requireWorker()
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    /** 回到桌面 */
    fun home() {
        requireWorker()
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }

    // ---------------- 侦查 ----------------

    /**
     * 导出当前窗口可见节点（JSON 数组串）：text/viewIdResourceName/contentDescription/
     * className/clickable/scrollable/bounds。限制 400 个节点防大页面拖垮。
     */
    fun dump(): String {
        requireWorker()
        val out = JSONArray()
        visitNodes { node, snapshot ->
            val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            snapshot.put("bounds_px", snapshot.getJSONObject("bounds"))
            snapshot.put("bounds", bounds.toShortString())
            out.put(snapshot)
            out.length() < MAX_RESULTS
        }
        checkActive()
        return out.toString()
    }

    /** Separate remote format; old cloud scripts keep their dump() contract. Handles never escape. */
    internal fun debugTree(maxNodes: Int = 400, maxDepth: Int = 25): JSONObject {
        requireWorker()
        require(maxNodes in 1..2000 && maxDepth in 0..25)
        val nodes = JSONArray()
        val reasons = linkedSetOf<String>()
        val screen = screenBounds()
        val root = svc.rootInActiveWindow ?: return JSONObject().put("status", "unavailable").put("error", "NO_ACTIVE_WINDOW")
        var visited = 0
        fun walk(node: AccessibilityNodeInfo, parent: String?, depth: Int, inheritedPassword: Boolean) {
            try {
                checkActive()
                if (depth > maxDepth) { reasons.add("maxDepth"); return }
                if (visited >= 2000 || nodes.length() >= maxNodes) { reasons.add("maxNodes"); return }
                visited++
                val id = "n${nodes.length()}"
                val password = inheritedPassword || node.isPassword
                val bounds = rawBounds(node)
                nodes.put(JSONObject().put("nodeId", id).put("parentId", parent ?: JSONObject.NULL).put("depth", depth)
                    .put("text", if (password) "" else node.text?.toString().orEmpty().take(256))
                    .put("description", if (password) "" else node.contentDescription?.toString().orEmpty().take(256))
                    .put("resourceId", node.viewIdResourceName.orEmpty()).put("className", node.className?.toString().orEmpty())
                    .put("packageName", node.packageName?.toString().orEmpty()).put("bounds_px", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
                    .put("clickable", node.isClickable).put("editable", node.isEditable).put("enabled", node.isEnabled)
                    .put("selected", node.isSelected).put("scrollable", node.isScrollable)
                    .put("visible", node.isVisibleToUser && bounds.intersect(screen).valid()).put("password", password))
                for (i in 0 until minOf(node.childCount, 2000)) {
                    if (nodes.length() >= maxNodes) { reasons.add("maxNodes"); break }
                    node.getChild(i)?.let { walk(it, id, depth + 1, password) }
                }
                if (node.childCount > 2000) reasons.add("maxVisited")
            } finally { node.recycle() }
        }
        walk(root, null, 0, false)
        return JSONObject().put("nodes", nodes).put("visitedCount", visited).put("returnedCount", nodes.length())
            .put("truncated", reasons.isNotEmpty()).put("reasons", JSONArray(reasons.toList()))
    }

    internal fun debugDisplay(): JSONObject {
        requireWorker()
        val screen = screenBounds()
        @Suppress("DEPRECATION")
        val display = (context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
        val root = svc.rootInActiveWindow
        try {
            return JSONObject().put("displayWidth", screen.right).put("displayHeight", screen.bottom)
                .put("rotation", display.rotation).put("displayId", display.displayId)
                .put("foregroundPackage", root?.packageName?.toString().orEmpty()).put("activeWindowId", root?.windowId ?: -1)
                .put("windowSequence", AccessibilityBridge.windowSequence())
        } finally { root?.recycle() }
    }

    /**
     * 截屏：PNG 落盘到应用私有目录，返回文件路径（Python 可再上传/解析）。
     * 需要 Android 11+（系统无障碍 takeScreenshot 能力）。
     */
    @JvmOverloads
    fun screenshot(name: String = ""): String {
        synchronized(SCREENSHOT_LOCK) {
        requireWorker()
        if (Build.VERSION.SDK_INT < 30) {
            throw IllegalStateException("截屏需要 Android 11+（当前 API ${Build.VERSION.SDK_INT}）")
        }
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (true) {
            try { return screenshotOnce(name, deadline) }
            catch (_: ScreenshotIntervalException) {
                checkActive()
                if (SystemClock.elapsedRealtime() >= deadline) throw IllegalStateException("截屏频率受限，5 秒内重试未成功")
                val retryAt = minOf(deadline, SystemClock.elapsedRealtime() + 350L)
                while (SystemClock.elapsedRealtime() < retryAt) pause(retryAt)
            }
        }
        }
    }

    private class ScreenshotIntervalException : RuntimeException()

    private fun screenshotOnce(name: String, deadline: Long): String {
        checkActive()
        if (SystemClock.elapsedRealtime() >= deadline) throw IllegalStateException("截屏超时")
        val latch = CountDownLatch(1)
        val lock = Any()
        var pending: AccessibilityService.ScreenshotResult? = null
        var accepting = true
        var failureCode: Int? = null
        var shot: AccessibilityService.ScreenshotResult? = null
        // 回调只交付结果，用直接执行器避免每次截图新建一个线程。
        try {
            svc.takeScreenshot(0, Executor { it.run() }, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    synchronized(lock) {
                        if (accepting && active()) {
                            pending = screenshot
                            latch.countDown()
                        } else {
                            screenshot.hardwareBuffer.close()
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    synchronized(lock) {
                        if (accepting) {
                            failureCode = errorCode
                            latch.countDown()
                        }
                    }
                }
            })
            while (!latch.await(50, TimeUnit.MILLISECONDS)) {
                checkActive()
                if (SystemClock.elapsedRealtime() >= deadline) throw IllegalStateException("截屏超时")
            }
            checkActive()
            shot = synchronized(lock) { pending.also { pending = null } }
            if (shot == null) {
                if (failureCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    throw ScreenshotIntervalException()
                }
                throw IllegalStateException("截屏失败（错误码 ${failureCode ?: "未知"}）")
            }
            val result = shot!!
            val bitmap = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                ?: throw IllegalStateException("截屏数据转换失败")
            try {
                // 硬件位图不能直接压缩，先拷成软件位图。
                val soft = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    ?: throw IllegalStateException("截屏位图复制失败")
                try {
                    val file = File(context.filesDir, "shots").apply { mkdirs() }
                        .resolve((if (name.isBlank()) "shot" else name.replace(Regex("[^A-Za-z0-9_\\-.]"), "_"))
                            + "-" + System.currentTimeMillis() + ".png")
                    try {
                        checkActive()
                        file.outputStream().use {
                            if (!soft.compress(Bitmap.CompressFormat.PNG, 100, it)) {
                                throw IllegalStateException("PNG 截图写入失败")
                            }
                        }
                        checkActive()
                    } catch (e: Exception) {
                        file.delete()
                        throw e
                    }
                    return file.absolutePath
                } finally {
                    soft.recycle()
                }
            } finally {
                bitmap.recycle()
            }
        } finally {
            synchronized(lock) {
                accepting = false
                pending?.hardwareBuffer?.close()
                pending = null
            }
            shot?.hardwareBuffer?.close()
        }
    }

    // ---------------- 内部：查找与操作 ----------------

    private fun checkActive() {
        if (!active() || Thread.currentThread().isInterrupted) {
            throw CancellationException("任务已停止或超时，不能继续使用无障碍能力")
        }
    }

    private fun requireWorker() {
        checkActive()
        check(Looper.myLooper() != Looper.getMainLooper()) { "无障碍命令必须在后台线程调用" }
    }

    private fun waitDeadline(timeout: Int): Long {
        require(timeout in 0..120) { "等待时间必须为 0 到 120 秒" }
        return SystemClock.elapsedRealtime() + timeout * 1000L
    }

    private fun pause(deadline: Long) {
        checkActive()
        try { Thread.sleep(minOf(100L, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L))) }
        catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("无障碍等待已中断")
        }
        checkActive()
    }

    private fun screenBounds(): UiCommandSupport.Bounds {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        val display = (context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        return UiCommandSupport.Bounds(0, 0, metrics.widthPixels, metrics.heightPixels)
    }

    private fun rawBounds(node: AccessibilityNodeInfo): UiCommandSupport.Bounds {
        val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
        return UiCommandSupport.Bounds(rect.left, rect.top, rect.right, rect.bottom)
    }

    /** Clip to every visible ancestor so a partially hidden list item cannot receive an off-item touch. */
    private fun visibleBounds(node: AccessibilityNodeInfo): UiCommandSupport.Bounds? {
        checkActive()
        if (!node.isVisibleToUser) return null
        var bounds = rawBounds(node).intersect(screenBounds())
        var parent = node.parent
        var depth = 0
        try {
            while (parent != null && depth++ < 25 && bounds.valid()) {
                checkActive()
                val current = parent
                if (!current.isVisibleToUser) return null
                val parentBounds = rawBounds(current)
                if (parentBounds.valid()) bounds = bounds.intersect(parentBounds)
                parent = current.parent
                current.recycle()
            }
        } finally { parent?.recycle() }
        return bounds.takeIf { it.valid() }
    }

    private fun snapshot(node: AccessibilityNodeInfo, screen: UiCommandSupport.Bounds): JSONObject {
        val bounds = rawBounds(node)
        return JSONObject().apply {
            put("text", node.text?.toString().orEmpty())
            put("id", node.viewIdResourceName.orEmpty())
            put("desc", node.contentDescription?.toString().orEmpty())
            put("class", node.className?.toString().orEmpty())
            put("class_name", node.className?.toString().orEmpty())
            put("package", node.packageName?.toString().orEmpty())
            put("editable", node.isEditable)
            put("enabled", node.isEnabled)
            put("selected", node.isSelected)
            put("clickable", node.isClickable)
            put("scrollable", node.isScrollable)
            put("focused", node.isFocused)
            put("checked", node.isChecked)
            put("visible", node.isVisibleToUser && bounds.intersect(screen).valid())
            put("bounds", JSONObject().put("left", bounds.left).put("top", bounds.top)
                .put("right", bounds.right).put("bottom", bounds.bottom))
        }
    }

    /** Own and recycle every fetched handle, including early exit, depth/visit limit, and cancellation. */
    private fun visitNodes(visitor: (AccessibilityNodeInfo, JSONObject) -> Boolean): Boolean {
        checkActive()
        val screen = screenBounds()
        val root = svc.rootInActiveWindow ?: return false
        var visited = 0
        var keepGoing = true
        var truncated = false
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            try {
                checkActive()
                if (!keepGoing) return
                if (visited >= MAX_VISITED || depth > 25) {
                    truncated = true
                    return
                }
                visited++
                keepGoing = visitor(node, snapshot(node, screen))
                for (i in 0 until minOf(node.childCount, MAX_VISITED)) {
                    if (!keepGoing) break
                    if (visited >= MAX_VISITED) {
                        truncated = true
                        break
                    }
                    node.getChild(i)?.let { walk(it, depth + 1) }
                }
            } finally { node.recycle() }
        }
        walk(root, 0)
        return !truncated
    }

    private fun withNode(query: JSONObject, index: Int, action: (AccessibilityNodeInfo) -> Boolean): Boolean {
        requireWorker()
        require(index in 0 until MAX_RESULTS) { "节点序号必须为 0 到 ${MAX_RESULTS - 1}" }
        var matches = 0
        var operated = false
        var result = false
        visitNodes { node, data ->
            if (UiCommandSupport.matches(query, data) && matches++ == index) {
                checkActive()
                result = action(node)
                operated = true
            }
            !operated
        }
        checkActive()
        return result
    }

    private fun randomPoint(x: Int, y: Int, jitter: Int, bounds: UiCommandSupport.Bounds): UiCommandSupport.Point =
        UiCommandSupport.point(x, y, jitter, bounds, ThreadLocalRandom.current())

    private fun clickQuery(query: JSONObject, index: Int, jitter: Int): Boolean {
        require(jitter in 0..64) { "随机像素半径必须为 0 到 64" }
        return withNode(query, index) { node ->
            val bounds = visibleBounds(node)
            if (!node.isEnabled || bounds == null) false
            else {
                val point = randomPoint(bounds.centerX(), bounds.centerY(), jitter, bounds)
                gesture(point, point, 80)
            }
        }
    }

    private fun setTextQuery(query: JSONObject, value: String, index: Int): Boolean {
        require(!query.has("editable") || query.getBoolean("editable")) { "set_text 仅支持 editable=true" }
        query.put("editable", true)
        return withNode(query, index) { node ->
            if (!node.isEditable || !node.isEnabled || visibleBounds(node) == null) false
            else {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                }
                checkActive()
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
        }
    }

    private fun scroll(down: Boolean, jitter: Int): Boolean {
        requireWorker()
        require(jitter in 0..64) { "随机像素半径必须为 0 到 64" }
        val screen = screenBounds()
        var best: UiCommandSupport.Bounds? = null
        var area = 0L
        visitNodes { node, _ ->
            if (node.isScrollable && node.isVisibleToUser && node.isEnabled) {
                val name = node.className?.toString().orEmpty()
                val recycler = name.endsWith("RecyclerView")
                val vertical = recycler || (name.endsWith("ScrollView") && !name.endsWith("HorizontalScrollView"))
                    || name.endsWith("ListView") || name.endsWith("GridView")
                if (vertical) {
                    val bounds = visibleBounds(node)
                    if (bounds != null) {
                        val width = bounds.right - bounds.left
                        val height = bounds.bottom - bounds.top
                        val candidate = width.toLong() * height
                        if (height >= (screen.bottom - screen.top) / 4 && (!recycler || height * 5L >= width * 4L)
                            && candidate > area) {
                            area = candidate
                            best = bounds
                        }
                    }
                }
            }
            true
        }
        val bounds = best ?: screen
        if (!bounds.valid()) return false
        val height = bounds.bottom - bounds.top
        val x = bounds.centerX()
        // Accessibility can report a comment list underneath a fixed bottom bar.
        // Keep the same 40% travel, but begin in the inner content instead of its lower edge.
        val upper = bounds.top + (height * 0.2).toInt()
        val lower = bounds.top + (height * 0.6).toInt()
        return swipeGesture(randomPoint(x, if (down) lower else upper, jitter, bounds),
            randomPoint(x, if (down) upper else lower, jitter, bounds), 300, jitter, bounds)
    }

    private fun swipeGesture(start: UiCommandSupport.Point, end: UiCommandSupport.Point, duration: Int,
        jitter: Int, bounds: UiCommandSupport.Bounds): Boolean {
        // A quadratic curve remains inside the convex rectangle when all three points are clipped.
        val control = if (jitter == 0) null else randomPoint(
            ((start.x.toLong() + end.x) / 2).toInt(), ((start.y.toLong() + end.y) / 2).toInt(), jitter, bounds)
        return gesture(start, end, duration, control)
    }

    private fun validateDuration(duration: Int) {
        require(duration in 1..10_000) { "手势时长必须为 1 到 10000 毫秒" }
    }

    private fun gesture(start: UiCommandSupport.Point, end: UiCommandSupport.Point, duration: Int,
        control: UiCommandSupport.Point? = null): Boolean {
        requireWorker()
        validateDuration(duration)
        val path = android.graphics.Path().apply {
            moveTo(start.x.toFloat(), start.y.toFloat())
            if (control != null) quadTo(control.x.toFloat(), control.y.toFloat(), end.x.toFloat(), end.y.toFloat())
            else if (start.x != end.x || start.y != end.y) lineTo(end.x.toFloat(), end.y.toFloat())
        }
        val description = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, duration.toLong()))
            .build()
        val done = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val accepting = AtomicBoolean(true)
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: android.accessibilityservice.GestureDescription?) {
                if (accepting.get()) completed.set(true)
                done.countDown()
            }
            override fun onCancelled(gestureDescription: android.accessibilityservice.GestureDescription?) {
                done.countDown()
            }
        }
        try {
            checkActive()
            if (!svc.dispatchGesture(description, callback, null)) return false
            val deadline = SystemClock.elapsedRealtime() + duration + 2_000L
            while (!done.await(50, TimeUnit.MILLISECONDS)) {
                checkActive()
                if (SystemClock.elapsedRealtime() >= deadline) return false
            }
            checkActive()
            return completed.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("触屏手势等待已中断")
        } finally {
            // A gesture already delivered to Android cannot be withdrawn; ignore any late callback.
            accepting.set(false)
            done.countDown()
        }
    }
}

/** 无障碍服务本体：持有静态实例供 UiBridge 取用，配置见 res/xml/accessibility_config.xml */
class AccessibilityBridge : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        INSTANCE = this
        ExecutorState.log("无障碍服务已连接")
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {
        if (event?.eventType in setOf(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                android.view.accessibility.AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)) sequence.incrementAndGet()
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        if (INSTANCE === this) {
            INSTANCE = null
            ExecutorState.log("无障碍服务已断开")
        }
    }

    companion object {
        @Volatile
        private var INSTANCE: AccessibilityBridge? = null

        fun instance(): AccessibilityBridge? = INSTANCE
        private val sequence = java.util.concurrent.atomic.AtomicLong()
        fun windowSequence(): Long = sequence.get()

        /** 服务已连接（进程内状态，运行前就绪检查用） */
        fun ready(context: Context): Pair<Boolean, String> {
            if (!enabledInSettings(context)) {
                return false to "请在系统设置中开启本 APP 的无障碍服务（APP 状态页有跳转入口）"
            }
            if (INSTANCE != null) return true to ""
            return false to "无障碍服务已在系统设置启用但尚未连接（重启一下 APP 或开关一次服务）"
        }

        /** 本 APP 的无障碍服务是否已在系统设置中启用（不依赖进程内状态） */
        fun enabledInSettings(context: Context): Boolean {
            val expected = ComponentName(context, AccessibilityBridge::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            return enabled.split(':').mapNotNull(ComponentName::unflattenFromString).any { it == expected }
        }
    }
}
