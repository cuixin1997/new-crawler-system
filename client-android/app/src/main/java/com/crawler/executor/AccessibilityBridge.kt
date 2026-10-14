package com.crawler.executor

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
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
class UiBridge(private val context: Context) {

    private val svc: AccessibilityBridge
        get() = AccessibilityBridge.instance()
            ?: throw IllegalStateException("无障碍服务未连接（APP 状态页可跳转系统设置开启）")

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
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            if (findNodes({ containsText(it, text, true) }, 0) != null) return true
            Thread.sleep(300)
        }
        return false
    }

    /** 等文案消失（如加载框） */
    @JvmOverloads
    fun wait_gone_text(text: String, timeoutSeconds: Int = 10): Boolean {
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            if (findNodes({ containsText(it, text, true) }, 0) == null) return true
            Thread.sleep(300)
        }
        return false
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
        val latch = java.util.concurrent.CountDownLatch(1)
        var shot: AccessibilityService.ScreenshotResult? = null
        val executor = Executors.newSingleThreadExecutor()
        svc.takeScreenshot(0, executor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                shot = screenshot
                latch.countDown()
            }

            override fun onFailure(errorCode: Int) {
                latch.countDown()
            }
        })
        if (!latch.await(5, TimeUnit.SECONDS) || shot == null) {
            throw IllegalStateException("截屏超时/失败")
        }
        val bitmap = Bitmap.wrapHardwareBuffer(shot!!.hardwareBuffer, shot!!.colorSpace)
            ?: throw IllegalStateException("截屏数据转换失败")
        val file = File(context.filesDir, "shots").apply { mkdirs() }
            .resolve((if (name.isBlank()) "shot" else name.replace(Regex("[^A-Za-z0-9_\\-.]"), "_"))
                + "-" + System.currentTimeMillis() + ".png")
        // hardware bitmap 需先拷成软件位图才能压缩
        val soft = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        file.outputStream().use { soft.compress(Bitmap.CompressFormat.PNG, 100, it) }
        shot!!.hardwareBuffer.close()
        executor.shutdown()
        return file.absolutePath
    }

    // ---------------- 内部：查找与操作 ----------------

    private fun containsText(node: AccessibilityNodeInfo, text: String, contains: Boolean): Boolean {
        val t = node.text?.toString() ?: return false
        return if (contains) t.contains(text) else t == text
    }

    private fun findAll(matcher: (AccessibilityNodeInfo) -> Boolean): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || out.size >= 200 || depth > 25) return
            if (matcher(node)) out.add(node)
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(svc.rootInActiveWindow, 0)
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
        val scrollable = findAll { it.isScrollable }.firstOrNull()
        if (scrollable?.performAction(action) == true) return true
        // 没有可滚动容器：手势在屏幕中部滑
        val metrics = context.resources.displayMetrics
        val h = metrics.heightPixels
        val w = metrics.widthPixels
        val path = android.graphics.Path().apply {
            moveTo(w / 2f, if (down) h * 0.7f else h * 0.3f)
            lineTo(w / 2f, if (down) h * 0.3f else h * 0.7f)
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        return svc.dispatchGesture(gesture, null, null)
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

    override fun onDestroy() {
        if (INSTANCE === this) INSTANCE = null
        ExecutorState.log("无障碍服务已断开")
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var INSTANCE: AccessibilityBridge? = null

        fun instance(): AccessibilityBridge? = INSTANCE

        /** 服务已连接（进程内状态，运行前就绪检查用） */
        fun ready(context: Context): Pair<Boolean, String> {
            if (INSTANCE != null) return true to ""
            if (!enabledInSettings(context)) {
                return false to "请在系统设置中开启本 APP 的无障碍服务（APP 状态页有跳转入口）"
            }
            return false to "无障碍服务已在系统设置启用但尚未连接（重启一下 APP 或开关一次服务）"
        }

        /** 本 APP 的无障碍服务是否已在系统设置中启用（不依赖进程内状态） */
        fun enabledInSettings(context: Context): Boolean {
            val expected = ComponentName(context, AccessibilityBridge::class.java).flattenToString()
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            return enabled.split(':').any {
                it.equals(expected, ignoreCase = true)
            }
        }
    }
}
