package com.crawler.executor

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Private debug fixture: synthetic display state only; never starts collection or changes preferences. */
class OverlayPreviewActivity : Activity() {
    private var overlay: ExecutorOverlay? = null
    private val handler = Handler(Looper.getMainLooper())
    private var scenario = "running"
    private val started = System.nanoTime() - 184_000_000_000L
    private val refresh = object : Runnable {
        override fun run() { overlay?.update(sample()); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("close", false)) { finish(); return }
        applyPreviewIntent(intent)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(30, 100, 30, 24)
            setBackgroundColor(Color.rgb(246, 248, 251))
        }
        body.addView(TextView(this).apply {
            text = "悬浮窗布局验证\n演示数据，不执行采集\n点气泡展开；拖动标题移动；详情区上下滚动。"
            textSize = 18f
            setTextColor(Color.rgb(29, 41, 57))
        })
        for ((value, title) in listOf("running" to "演示：执行中", "cooldown" to "演示：请求冷却", "offline" to "演示：连接重试", "idle" to "演示：无任务")) {
            body.addView(Button(this).apply { text = title; setOnClickListener { scenario = value; this@OverlayPreviewActivity.overlay?.update(sample()) } })
        }
        body.addView(Button(this).apply { text = "结束预览"; setOnClickListener { finish() } })
        setContentView(body)
        overlay = ExecutorOverlay(this) { finish() }.also { it.update(sample()); it.show() }
        handler.post(refresh)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("close", false)) finish()
        else { applyPreviewIntent(intent); overlay?.update(sample()) }
    }

    private fun applyPreviewIntent(value: Intent) {
        value.getStringExtra("scenario")?.let { scenario = it }
        if (value.hasExtra("landscape")) requestedOrientation =
            if (value.getBooleanExtra("landscape", false)) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    private fun sample(): ExecutorState.Ui {
        val now = System.nanoTime()
        val wall = System.currentTimeMillis()
        val idle = scenario == "idle"
        val offline = scenario == "offline"
        val cooldown = scenario == "cooldown"
        return ExecutorState.Ui(
            running = !idle, connected = !offline && !idle,
            connectionStatus = if (offline) "平台正在重连" else "设备已登录在线",
            status = when { idle -> "已停止"; offline -> "等待平台连接恢复"; cooldown -> "请求冷却，休息后继续"; else -> "执行中" },
            currentTask = if (idle) "" else "#2048 笔记评论采集（演示）", taskOk = 12, taskFail = 1,
            taskRuntime = if (idle) null else TaskRuntimeSnapshot(2048, "笔记详情 · 客厅收纳示例（演示数据）", "A0002", 3, 1, 16,
                "com.xingin.xhs", if (cooldown) "cooldown" else "note", started, 24, 186, 9, 2, 7, 1,
                now - 12_000_000_000L, if (offline) "reconnecting" else "connected", now + 45_000_000_000L),
            diagnostics = DeviceDiagnostics(now, "com.xingin.xhs", true, "ROOT_AVAILABLE", true, true, 2, 0,
                true, 386, 1500, if (cooldown) "COOLDOWN" else "", if (cooldown) wall + 48_000 else 0, null, 2),
            recentEvent = RuntimeNotice(if (cooldown) "达到周期请求上限，等待后继续" else "评论响应解析完成；上传已获队列确认（演示）", wall - 7000),
            lastTaskResult = "#2047 成功 · 笔记详情（演示）",
        )
    }

    override fun onDestroy() { handler.removeCallbacks(refresh); overlay?.hide(); overlay = null; super.onDestroy() }
}
