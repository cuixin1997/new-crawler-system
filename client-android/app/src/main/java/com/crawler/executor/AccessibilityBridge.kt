package com.crawler.executor

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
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
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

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
class UiBridge(private val context: Context, private val hookTarget: String? = null) {

    companion object {
        private const val XHS_PACKAGE = "com.xingin.xhs"
        private val PACKAGE_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")
        private val XHS_DEEP_LINK = Regex("xhsdiscover://(item|user)/[A-Za-z0-9_-]{1,128}")
    }

    private val svc: AccessibilityBridge
        get() = AccessibilityBridge.instance()
            ?: throw IllegalStateException("无障碍服务未连接（APP 状态页可跳转系统设置开启）")

    // ---------------- 页面入口 ----------------

    /** 启动已安装应用的桌面入口；仅接受包名，找不到可启动入口时返回 false。 */
    fun launch_app(package_name: String): Boolean {
        require(PACKAGE_NAME.matches(package_name)) { "无效的应用包名" }
        val intent = context.packageManager.getLaunchIntentForPackage(package_name) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            svc.startActivity(intent)
            if (hookTarget == package_name) HookBridge(hookTarget).await_ready(15)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** 只允许小红书笔记/用户页的标准链接，并强制交给小红书处理。 */
    fun open_xhs_deeplink(url: String): Boolean {
        require(XHS_DEEP_LINK.matches(url)) {
            "仅支持 xhsdiscover://item/<id> 或 xhsdiscover://user/<id>"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .setPackage(XHS_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            svc.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** 当前无障碍活动窗口的包名；窗口切换期间可能为空。 */
    fun foreground_package(): String = svc.rootInActiveWindow?.packageName?.toString().orEmpty()

    // ---------------- 点击 ----------------

    /** 按文案点击（contains=true 改为包含匹配；index=同文案第几个，0 起）。成功返回 true */
    @JvmOverloads
    fun click_text(text: String, contains: Boolean = false, index: Int = 0): Boolean =
        clickNode(findNodes({ containsText(it, text, contains) }, index))

    /** 按资源 id 点击，如 "com.android.settings:id/title" */
    @JvmOverloads
    fun click_id(viewId: String, index: Int = 0): Boolean =
        clickNode(findById(viewId, index))

    /** 按内容描述点击 */
    @JvmOverloads
    fun click_desc(desc: String, contains: Boolean = false, index: Int = 0): Boolean =
        clickNode(findNodes({ n ->
            val d = n.contentDescription?.toString()
            d != null && (if (contains) d.contains(desc) else d == desc)
        }, index))

    /** 按屏幕像素坐标轻触；越界返回 false，脚本线程等待手势完成 */
    fun tap(x: Int, y: Int): Boolean {
        val metrics = context.resources.displayMetrics
        if (x !in 0 until metrics.widthPixels || y !in 0 until metrics.heightPixels) return false
        val path = android.graphics.Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return dispatchAndWait(gesture)
    }

    // ---------------- 输入 ----------------

    @JvmOverloads
    fun set_text_by_id(viewId: String, value: String, index: Int = 0): Boolean =
        setText(findById(viewId, index), value)

    @JvmOverloads
    fun set_text_by_text(text: String, value: String, contains: Boolean = false, index: Int = 0): Boolean =
        setText(findNodes({ containsText(it, text, contains) }, index), value)

    // ---------------- 等待（轮询，300ms 间隔） ----------------

    /** 等文案出现 */
    @JvmOverloads
    fun wait_text(text: String, timeoutSeconds: Int = 10): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutSeconds.coerceAtLeast(0) * 1000L
        while (true) {
            if (findNodes({ containsText(it, text, true) }, 0) != null) return true
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            Thread.sleep(minOf(300L, remaining))
        }
    }

    /** 等文案消失（如加载框） */
    @JvmOverloads
    fun wait_gone_text(text: String, timeoutSeconds: Int = 10): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutSeconds.coerceAtLeast(0) * 1000L
        while (true) {
            // 窗口切换时 root 可能短暂为空，不能把“取不到窗口”当作文案已消失。
            val root = svc.rootInActiveWindow
            if (root != null && findAll({ containsText(it, text, true) }, root).isEmpty()) return true
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            Thread.sleep(minOf(300L, remaining))
        }
    }

    // ---------------- 滚动 / 全局键 ----------------

    /** 向下滚动一屏：优先滚动可滚动容器，无容器用手势滑屏 */
    fun scroll_down(): Boolean = scroll(true)

    fun scroll_up(): Boolean = scroll(false)

    /** 全局返回键 */
    fun back() {
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    /** 回到桌面 */
    fun home() {
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }

    // ---------------- 侦查 ----------------

    /**
     * 导出当前窗口可见节点（JSON 数组串）：text/viewIdResourceName/contentDescription/
     * className/clickable/scrollable/bounds。限制 400 个节点防大页面拖垮。
     */
    fun dump(): String {
        val out = JSONArray()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || out.length() >= 400 || depth > 25) return
            out.put(JSONObject().apply {
                put("text", node.text?.toString() ?: "")
                put("id", node.viewIdResourceName ?: "")
                put("desc", node.contentDescription?.toString() ?: "")
                put("class", node.className?.toString() ?: "")
                put("clickable", node.isClickable)
                put("scrollable", node.isScrollable)
                val r = android.graphics.Rect()
                node.getBoundsInScreen(r)
                put("bounds", r.toShortString())
            })
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(svc.rootInActiveWindow, 0)
        return out.toString()
    }

    /**
     * 截屏：PNG 落盘到应用私有目录，返回文件路径（Python 可再上传/解析）。
     * 需要 Android 11+（系统无障碍 takeScreenshot 能力）。
     */
    @JvmOverloads
    fun screenshot(name: String = ""): String {
        if (Build.VERSION.SDK_INT < 30) {
            throw IllegalStateException("截屏需要 Android 11+（当前 API ${Build.VERSION.SDK_INT}）")
        }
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
                        if (accepting) {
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
            if (!latch.await(5, TimeUnit.SECONDS)) throw IllegalStateException("截屏超时")
            shot = synchronized(lock) { pending.also { pending = null } }
                ?: throw IllegalStateException("截屏失败（错误码 ${failureCode ?: "未知"}）")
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
                        file.outputStream().use {
                            if (!soft.compress(Bitmap.CompressFormat.PNG, 100, it)) {
                                throw IllegalStateException("PNG 截图写入失败")
                            }
                        }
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

    private fun containsText(node: AccessibilityNodeInfo, text: String, contains: Boolean): Boolean {
        val t = node.text?.toString() ?: return false
        return if (contains) t.contains(text) else t == text
    }

    private fun findAll(
        matcher: (AccessibilityNodeInfo) -> Boolean,
        root: AccessibilityNodeInfo? = svc.rootInActiveWindow,
    ): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || out.size >= 200 || depth > 25) return
            if (matcher(node)) out.add(node)
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    private fun findNodes(matcher: (AccessibilityNodeInfo) -> Boolean, index: Int): AccessibilityNodeInfo? =
        findAll(matcher).getOrNull(index)

    private fun findById(viewId: String, index: Int): AccessibilityNodeInfo? =
        svc.rootInActiveWindow?.findAccessibilityNodeInfosByViewId(viewId)?.getOrNull(index)

    /** 点击节点本身；不可点则向上找最近的可点击祖先 */
    private fun clickNode(node: AccessibilityNodeInfo?): Boolean {
        var n = node ?: return false
        var hop = 0
        while (!n.isClickable && n.parent != null && hop++ < 6) n = n.parent ?: return false
        return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun setText(node: AccessibilityNodeInfo?, value: String): Boolean {
        val n = node ?: return false
        if (!n.isEditable) return false
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun scroll(down: Boolean): Boolean {
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val metrics = context.resources.displayMetrics
        val candidates = findAll({ it.isScrollable && it.isVisibleToUser }).mapNotNull { node ->
            val className = node.className?.toString().orEmpty()
            val recycler = className.endsWith("RecyclerView")
            val verticalWidget = recycler ||
                (className.endsWith("ScrollView") && !className.endsWith("HorizontalScrollView")) ||
                className.endsWith("ListView") || className.endsWith("GridView")
            if (!verticalWidget) return@mapNotNull null
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            if (!bounds.intersect(0, 0, metrics.widthPixels, metrics.heightPixels)) return@mapNotNull null
            // 横向卡片列表通常又宽又矮；优先占据大块屏幕的纵向列表。
            if (bounds.height() < metrics.heightPixels / 4 ||
                (recycler && bounds.height() * 5 < bounds.width() * 4)) return@mapNotNull null
            node to bounds.width().toLong() * bounds.height()
        }.sortedByDescending { it.second }
        for ((node, _) in candidates) {
            if (node.performAction(action)) return true
        }
        // 没有合适的纵向容器或节点滚动失败：在屏幕中部执行纵向手势。
        val h = metrics.heightPixels
        val w = metrics.widthPixels
        val path = android.graphics.Path().apply {
            moveTo(w / 2f, if (down) h * 0.7f else h * 0.3f)
            lineTo(w / 2f, if (down) h * 0.3f else h * 0.7f)
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        return dispatchAndWait(gesture)
    }

    private fun dispatchAndWait(gesture: android.accessibilityservice.GestureDescription): Boolean {
        val done = CountDownLatch(1)
        var completed = false
        val accepted = svc.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: android.accessibilityservice.GestureDescription?) {
                completed = true
                done.countDown()
            }

            override fun onCancelled(gestureDescription: android.accessibilityservice.GestureDescription?) {
                done.countDown()
            }
        }, null)
        if (!accepted) return false
        // 脚本在线程池执行；等待手势完成后再让后续查找读取新页面。
        if (Looper.myLooper() == Looper.getMainLooper()) return true
        return done.await(2, TimeUnit.SECONDS) && completed
    }
}

/** 无障碍服务本体：持有静态实例供 UiBridge 取用，配置见 res/xml/accessibility_config.xml */
class AccessibilityBridge : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        INSTANCE = this
        ExecutorState.log("无障碍服务已连接")
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) = Unit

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
