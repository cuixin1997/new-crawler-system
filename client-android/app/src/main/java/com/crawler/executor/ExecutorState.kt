package com.crawler.executor

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow

/** 运行状态单例：前台服务写入，Compose UI 订阅展示 */
object ExecutorState {

    data class Ui(
        val running: Boolean = false,
        val preparing: Boolean = false,
        val connected: Boolean = false,
        val connectionStatus: String = "未连接平台",
        val rootResult: RootAccessibility.Result? = null,
        val watchdogStatus: String = "ROOT 守护未启用",
        val status: String = "未启动",
        val currentTask: String = "",
        val taskOk: Int = 0,
        val taskFail: Int = 0,
        val logs: List<String> = emptyList(),
    )

    val ui = MutableStateFlow(Ui())
    private val logLines = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    @Synchronized
    fun update(transform: (Ui) -> Ui) {
        ui.value = transform(ui.value)
    }

    fun log(line: String) {
        val stamped = "${timeFmt.format(Date())} $line"
        val snapshot: List<String>
        synchronized(logLines) {
            logLines.addLast(stamped)
            while (logLines.size > 300) logLines.removeFirst()
            snapshot = logLines.toList()
        }
        update { it.copy(logs = snapshot) }
    }
}
