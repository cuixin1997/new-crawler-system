package com.crawler.executor

/** Explicit levels take precedence over words inside normal progress/budget messages. */
internal object ExecutorLogSeverity {
    private val level = Regex("\\[(INFO|PROGRESS|SUCCESS|WARN|ERROR|FATAL)\\]", RegexOption.IGNORE_CASE)
    private val budget = Regex("超时\\s*[:：=]?\\s*\\d+\\s*(?:s|秒)", RegexOption.IGNORE_CASE)
    fun isProblem(line: String): Boolean {
        val explicit = level.find(line)?.groupValues?.get(1)?.uppercase()
        if (explicit != null) return explicit in setOf("WARN", "ERROR", "FATAL")
        val text = if (line.contains("开始任务：") || line.contains("开始任务:")) budget.replace(line, "任务时限") else line
        return listOf("失败", "异常", "错误", "超时", "拒绝", "未就绪", "警告", "中断", " fail", "error", "exception", "warning", "failed")
            .any { text.contains(it, ignoreCase = true) }
    }
}
