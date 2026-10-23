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
        val taskRuntime: TaskRuntimeSnapshot? = null,
        val diagnostics: DeviceDiagnostics = DeviceDiagnostics(),
        val recentEvent: RuntimeNotice? = null,
        val recentError: RuntimeNotice? = null,
        val lastTaskResult: String = "",
    )

    val ui = MutableStateFlow(Ui())
    private val logLines = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    @Synchronized
    fun update(transform: (Ui) -> Ui) {
        ui.value = transform(ui.value)
    }

    /** Delayed progress/WS callbacks from an older run cannot replace the next run's readout. */
    @Synchronized
    fun updateTaskRuntime(taskId: Long, runCount: Long, transform: (TaskRuntimeSnapshot) -> TaskRuntimeSnapshot) {
        val current = ui.value.taskRuntime ?: return
        if (current.taskId == taskId && current.runCount == runCount)
            ui.value = ui.value.copy(taskRuntime = transform(current))
    }

    fun log(line: String) = record(line, line)

    fun logTask(taskId: Long, runCount: Long, line: String) =
        record(line, "[task=$taskId run=$runCount] $line", when {
            line.startsWith("[ERROR]") -> "error"
            line.startsWith("[WARN]") -> "warning"
            else -> "info"
        })

    /** Keep the short UI message and the complete diagnostic exception in the daily file. */
    fun error(line: String, cause: Throwable) {
        record(line, "[ERROR] $line\n${cause.stackTraceToString()}", "error")
    }

    @Synchronized
    private fun record(line: String, fileLine: String, severity: String = "info") {
        ExecutorFileLog.append(fileLine)
        logLines.addLast("${timeFmt.format(Date())} $line")
        while (logLines.size > 300) logLines.removeFirst()
        val first = DailyLogStore.redact(line.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty())
            .replace(Regex("(?:https?|xhsdiscover)://\\S+", RegexOption.IGNORE_CASE), "[链接已隐藏]")
            .replace(Regex("[\\p{Cntrl}]"), " ")
        val jsonStart = first.indexOf('{')
        val summary = if (jsonStart >= 0) (first.take(jsonStart) + "[结构化内容已省略]").take(180) else first.take(180)
        val notice = RuntimeNotice(summary, System.currentTimeMillis(), severity)
        ui.value = ui.value.copy(logs = logLines.toList(), recentEvent = notice,
            recentError = if (severity == "error") notice else ui.value.recentError)
    }

    /** Clear only the view; diagnostic files and cloud task logs remain available. */
    @Synchronized
    fun clearLogs() {
        logLines.clear()
        ui.value = ui.value.copy(logs = emptyList(), recentEvent = null, recentError = null)
        ExecutorFileLog.append("[INFO] 用户清空了 APP 日志显示，文件日志继续保留")
    }
}
