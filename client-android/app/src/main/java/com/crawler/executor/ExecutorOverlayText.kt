package com.crawler.executor

/** Presentation only: no I/O, inferred totals, credentials or lease renewal. */
internal object ExecutorOverlayText {
    enum class Tone { IDLE, RUNNING, WAITING, ERROR }
    data class Content(
        val bubble: String,
        val tone: Tone,
        val status: String,
        val task: String,
        val progress: String,
        val timing: String,
        val health: String,
        val quota: String,
        val recent: String,
        val recentError: Boolean,
        val counts: String,
        val error: String? = null,
    )

    fun build(state: ExecutorState.Ui, nowNanos: Long = System.nanoTime(), nowMillis: Long = System.currentTimeMillis()): Content {
        val run = state.taskRuntime
        val diagnostics = state.diagnostics
        val sameTarget = run == null || run.targetApp == diagnostics.targetApp
        val sampled = sameTarget && diagnostics.sampledNanos > 0 && ageSeconds(nowNanos, diagnostics.sampledNanos) <= 10
        val tone = when {
            state.status.startsWith("出错") || state.status.startsWith("无法启动") -> Tone.ERROR
            state.preparing || state.running && (!state.connected || listOf("等待", "冷却", "受限", "准备").any { state.status.contains(it) }) -> Tone.WAITING
            state.running -> Tone.RUNNING
            else -> Tone.IDLE
        }
        val stage = stage(run?.stage.orEmpty())
        val bubble = when {
            tone == Tone.ERROR -> "异常\n查看"
            state.status.contains("冷却") -> "冷却\n展开"
            tone == Tone.WAITING -> "等待\n展开"
            run != null -> "$stage\n${compact(run.records)}条"
            state.running -> "在线\n待领"
            else -> "待机\n展开"
        }
        val task = if (run == null) {
            listOf("当前没有执行中的任务", state.lastTaskResult.takeIf { it.isNotBlank() }?.let { "上次：${safe(it, 120)}" })
                .filterNotNull().joinToString("\n")
        } else {
            val level = if (run.level < 0) "级别未知" else if (run.level == 0) "跟任务" else "${run.level}级任务"
            val version = if (run.scriptVersion > 0) "v${run.scriptVersion}" else "版本待确认"
            "#${run.taskId} · 第 ${run.runCount} 轮 · $level\n${safe(run.name, 100)}\n业务 ${safe(run.bizCode, 64)} · $version"
        }
        val progress = if (run == null) "领取任务后显示本轮统计" else
            "滑动 ${run.scrolls} 次  ·  解析 ${run.records} 条\n" +
                "上传确认 ${run.confirmedUploads} 批  ·  已采复用 ${run.skippedUploads} 批\n" +
                "详情新增 ${run.detailsCreated} 个  ·  复用 ${run.detailsReused} 个"
        val timing = if (run == null) "阶段：${safe(state.status, 100)}" else {
            val idle = run.lastAdvancedNanos?.let { "${ageSeconds(nowNanos, it)}秒前" } ?: "尚无计数增长"
            val channel = when (run.statusChannel) {
                "connected" -> "已连接"
                "connecting" -> "正在连接"
                "reconnecting" -> "正在重连"
                "closed" -> "已结束"
                else -> "未接入"
            }
            val confirmation = run.leaseDeadlineNanos?.takeIf { run.statusChannel in setOf("connected", "reconnecting") }?.let {
                val seconds = ((it - nowNanos) / 1_000_000_000L).coerceAtLeast(0)
                " · 状态确认窗口 ${seconds}秒"
            }.orEmpty()
            "阶段：$stage  ·  已运行 ${duration(ageSeconds(nowNanos, run.startedNanos))}\n" +
                "最近有效进展：$idle\n进度通道$channel$confirmation"
        }
        val health = if (!sampled) "能力状态${if (!sameTarget) "等待当前目标刷新" else if (diagnostics.sampledNanos == 0L) "待采样" else "已过期，等待刷新"}" else {
            val root = when (diagnostics.rootStatus) {
                "ROOT_AVAILABLE" -> "已就绪"
                "ROOT_NOT_CHECKED", "" -> "待检查"
                else -> "未就绪"
            }
            val target = if (diagnostics.targetApp.isBlank()) "未指定目标" else ready(diagnostics.hookTargetReady)
            (diagnostics.targetApp.takeIf { it.isNotBlank() }?.let { "监测目标 ${safe(it, 100)}\n" }.orEmpty()) +
                "无障碍 ${ready(diagnostics.accessibilityReady)}  ·  ROOT $root\n" +
                "HOOK接收 ${ready(diagnostics.hookReceiverReady)}  ·  目标规则 $target\n" +
                "目标缓冲 ${diagnostics.buffered?.toString() ?: "—"} 条  ·  丢弃 ${diagnostics.dropped?.toString() ?: "—"} 条\n" +
                "云端日志待发 ${diagnostics.cloudLogPending?.toString() ?: "—"} 条  ·  文件日志${if (diagnostics.fileLogError == null) "可用" else "有异常"}"
        }
        val quota = if (!sampled) "请求用量待刷新" else when (diagnostics.quotaEnabled) {
            false -> "请求限流未启用"
            null -> "请求额度尚未取得"
            true -> {
                val used = diagnostics.used?.toString() ?: "—"
                val cap = diagnostics.dailyLimit?.let { if (it > 0) it.toString() else "未设日上限" } ?: "上限待确认"
                val cooldown = diagnostics.cooldownUntilMillis?.let { ((it - nowMillis + 999) / 1000).coerceAtLeast(0) } ?: 0
                val reason = reason(diagnostics.reason)
                "当前账号当日请求 $used / $cap\n" + when {
                    reason.isNotBlank() && diagnostics.reason != "COOLDOWN" -> reason
                    cooldown > 0 -> "请求冷却：还需 ${duration(cooldown)}"
                    reason.isNotBlank() -> reason
                    diagnostics.used == null || diagnostics.dailyLimit == null -> "请求计量状态待确认"
                    else -> "请求计量已同步"
                }
            }
        }
        val event = state.recentEvent
        val recent = if (event == null) "暂无运行记录" else {
            val seconds = ((nowMillis - event.atMillis) / 1000).coerceAtLeast(0)
            "${if (seconds == 0L) "刚刚" else if (seconds < 60) "${seconds}秒前" else "${duration(seconds)}前"} · ${safe(event.text, 220)}"
        }
        return Content(bubble, tone, if (state.running || state.preparing) "${safe(state.connectionStatus, 80)}\n${safe(state.status, 120)}" else safe(state.status, 120),
            task, progress, timing, health, quota, recent, event?.severity == "error", "本次启动  ·  成功 ${state.taskOk}  /  失败 ${state.taskFail}",
            state.recentError?.let { "最近异常 · ${((nowMillis - it.atMillis) / 1000).coerceAtLeast(0)}秒前\n${safe(it.text, 180)}" })
    }

    private fun ready(value: Boolean?) = when (value) { true -> "就绪"; false -> "未就绪"; null -> "未知" }
    private fun ageSeconds(now: Long, then: Long) = ((now - then) / 1_000_000_000L).coerceAtLeast(0)
    private fun compact(value: Long) = if (value >= 10_000) "${value / 10_000}万" else value.toString()
    private fun safe(text: String, limit: Int) = DailyLogStore.redact(text)
        .replace(Regex("(?:https?|xhsdiscover)://\\S+", RegexOption.IGNORE_CASE), "[链接已隐藏]")
        .replace(Regex("[\\r\\n\\t]+"), " ").let { if (it.length > limit) it.take(limit - 1) + "…" else it }
    private fun duration(seconds: Long): String = when {
        seconds >= 3600 -> "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
        else -> "%02d:%02d".format(seconds / 60, seconds % 60)
    }
    private fun stage(value: String) = when (value) {
        "search" -> "搜索"; "note" -> "笔记"; "user" -> "主页"; "parsing" -> "解析"
        "uploading" -> "上传"; "details" -> "派生"; "cooldown" -> "冷却"; "finishing" -> "收尾"
        else -> "准备"
    }
    private fun reason(value: String) = when (value) {
        "" -> ""; "COUNTER_NOT_READY" -> "等待请求计量可靠同步"; "DAILY_LIMIT" -> "当日请求额度已用完"
        "COOLDOWN" -> "请求冷却中"; "ACCOUNT_REQUIRED" -> "等待选择目标账号"; "ACCOUNT_DETECTING" -> "正在识别目标账号"
        "ACCOUNT_CHANGED" -> "目标账号已变化"; "ACCOUNT_SWITCHING" -> "目标账号资料不一致"
        "ACCOUNT_LOGGED_OUT" -> "目标账号已下线"; "ACCOUNT_UNAVAILABLE" -> "目标账号暂不可确认"
        else -> "请求暂受限制：${safe(value, 60)}"
    }
}
