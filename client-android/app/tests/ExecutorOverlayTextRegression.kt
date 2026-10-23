package com.crawler.executor

/** Uses production state, diagnostics and formatting; no Android, live task, file I/O or server. */
object ExecutorOverlayTextRegression {
    private var checks = 0
    private val nowNanos = 100_000_000_000L
    private val nowMillis = 1_900_000_000_000L
    private fun verify(value: Boolean, message: String) { check(value) { message }; checks++ }
    private fun build(state: ExecutorState.Ui) = ExecutorOverlayText.build(state, nowNanos, nowMillis)
    private fun all(content: ExecutorOverlayText.Content) = listOf(content.bubble, content.status, content.task,
        content.progress, content.timing, content.health, content.quota, content.recent, content.counts, content.error.orEmpty()).joinToString("\n")
    private fun sample() = DeviceDiagnostics(sampledNanos = nowNanos - 1_000_000_000L,
        targetApp = "com.example.target", accessibilityReady = true, rootStatus = "ROOT_AVAILABLE",
        hookReceiverReady = true, hookTargetReady = true, buffered = 2, dropped = 0,
        quotaEnabled = true, used = 7, dailyLimit = 100, cloudLogPending = 3)
    private fun running() = ExecutorState.Ui(running = true, connected = true,
        connectionStatus = "已连接", status = "执行中", diagnostics = sample(),
        taskRuntime = TaskRuntimeSnapshot(taskId = 123, name = "笔记任务", bizCode = "sample", runCount = 4,
            level = 1, scriptVersion = 16, targetApp = "com.example.target", stage = "uploading",
            startedNanos = nowNanos - 65_000_000_000L, scrolls = 12, records = 34,
            confirmedUploads = 2, skippedUploads = 1, detailsCreated = 7, detailsReused = 3,
            lastAdvancedNanos = nowNanos - 3_000_000_000L, statusChannel = "connected",
            leaseDeadlineNanos = nowNanos + 59_000_000_000L))

    @JvmStatic fun main(args: Array<String>) {
        val idle = build(ExecutorState.Ui(currentTask = "legacy-previous-task", taskOk = 8, taskFail = 2,
            lastTaskResult = "#42 · 第2轮 · 失败"))
        verify(idle.bubble == "待机\n展开", "stopped executor has an idle bubble")
        verify(idle.task.contains("当前没有执行中的任务") && idle.task.contains("上次：#42"), "previous result is explicitly historical")
        verify(!all(idle).contains("legacy-previous-task") && idle.progress == "领取任务后显示本轮统计", "no runtime never reuses legacy task or previous counters")
        verify(idle.counts.contains("本次启动") && idle.counts.contains("成功 8") && idle.counts.contains("失败 2"), "overall counters clearly state their session scope")
        verify(idle.health.contains("待采样") && !idle.health.contains("就绪") && idle.quota.contains("待刷新"), "unsampled state cannot report healthy capabilities or quotas")

        val unsampled = build(ExecutorState.Ui(diagnostics = sample().copy(sampledNanos = 0)))
        verify(!unsampled.health.contains("就绪") && !unsampled.quota.contains("7 /"), "even populated fields need a valid sample timestamp")
        val stale = build(running().copy(diagnostics = sample().copy(sampledNanos = nowNanos - 11_000_000_000L)))
        verify(stale.health.contains("已过期") && !stale.health.contains("就绪"), "expired capability sample does not report ready")
        verify(stale.quota.contains("待刷新") && !stale.quota.contains("已同步"), "expired quota sample cannot authorize a healthy display")
        val unchecked = build(running().copy(diagnostics = sample().copy(rootStatus = "ROOT_NOT_CHECKED")))
        verify(unchecked.health.contains("ROOT 待检查") && !unchecked.health.contains("ROOT 已就绪"), "not-checked ROOT is neither ready nor a failed root grant")
        val unknown = build(running().copy(diagnostics = DeviceDiagnostics(sampledNanos = nowNanos, targetApp = "com.example.target")))
        verify(unknown.health.contains("无障碍 未知") && unknown.health.contains("HOOK接收 未知"), "missing capability fields remain unknown")
        verify(unknown.quota.contains("尚未取得"), "unknown quota is distinct from disabled limits")
        val otherTarget = build(running().copy(diagnostics = sample().copy(targetApp = "com.example.previous")))
        verify(otherTarget.health.contains("等待") && otherTarget.health.contains("刷新") && !otherTarget.health.contains("就绪") && !otherTarget.quota.contains("已同步"),
            "fresh sample for the previous target cannot describe the current task as healthy")
        val disabled = build(running().copy(diagnostics = sample().copy(quotaEnabled = false)))
        verify(disabled.quota == "请求限流未启用", "disabled policy is explicit")
        val unknownLimit = build(running().copy(diagnostics = sample().copy(dailyLimit = null, reason = "COUNTER_NOT_READY")))
        verify(!unknownLimit.quota.contains("未设日上限") && (unknownLimit.quota.contains("未知") || unknownLimit.quota.contains("待确认") || unknownLimit.quota.contains("—")),
            "unknown day limit must not claim an unlimited day")
        val unknownMeter = build(running().copy(diagnostics = sample().copy(used = null, dailyLimit = null)))
        verify(!unknownMeter.quota.contains("已同步"), "missing quota fields cannot imply a synchronized counter")
        val noDayCap = build(running().copy(diagnostics = sample().copy(dailyLimit = 0)))
        verify(noDayCap.quota.contains("未设日上限"), "an explicit zero limit means no day cap")
        val limited = build(running().copy(diagnostics = sample().copy(used = 100, reason = "DAILY_LIMIT")))
        verify(limited.quota.contains("当日请求额度已用完") && !limited.quota.contains("已同步"), "day cap exhaustion is explicit")
        val hardAndRest = build(running().copy(diagnostics = sample().copy(used = 100, reason = "DAILY_LIMIT", cooldownUntilMillis = nowMillis + 65_001)))
        verify(hardAndRest.quota.contains("当日请求额度已用完"), "cooldown countdown cannot hide an exhausted daily allowance")
        val rest = build(running().copy(status = "请求冷却，休息后继续", diagnostics = sample().copy(reason = "COOLDOWN", cooldownUntilMillis = nowMillis + 65_001)))
        verify(rest.quota.contains("01:06") && rest.tone == ExecutorOverlayText.Tone.WAITING && rest.bubble.startsWith("冷却"), "cooldown shows a rounded-up remaining duration and waiting state")
        val account = build(running().copy(diagnostics = sample().copy(reason = "ACCOUNT_LOGGED_OUT")))
        verify(account.quota.contains("账号已下线"), "account restriction is understandable without an internal code")

        val active = build(running())
        verify(active.task.contains("#123") && active.task.contains("第 4 轮") && active.task.contains("1级任务") && active.task.contains("sample · v16"), "current task identity and pinned script version remain separate fields")
        verify(active.progress.contains("滑动 12 次") && active.progress.contains("解析 34 条") && active.progress.contains("上传确认 2 批") && active.progress.contains("已采复用 1 批"), "actual per-run progress keeps its units")
        verify(active.progress.contains("详情新增 7 个") && active.progress.contains("复用 3 个"), "detail progress is not confused with records or upload batches")
        verify(active.timing.contains("阶段：上传") && active.timing.contains("已运行 01:05") && active.timing.contains("3秒前"), "stage, runtime and true-progress age use the appropriate clocks")
        verify(active.timing.contains("状态确认窗口 59秒") && !active.timing.contains("任务倒计时") && !active.timing.contains("任务剩余"), "status confirmation window is not a promised task-completion countdown")
        val pendingWelcome = running().let { it.copy(taskRuntime = it.taskRuntime!!.copy(statusChannel = "connecting", leaseDeadlineNanos = nowNanos + 600_000_000_000L)) }
        verify(!build(pendingWelcome).timing.contains("状态确认窗口") && build(pendingWelcome).timing.contains("正在连接"), "pre-welcome task timeout must not appear as the WS confirmation window")
        val closed = running().let { it.copy(taskRuntime = it.taskRuntime!!.copy(statusChannel = "closed")) }
        verify(!build(closed).timing.contains("状态确认窗口"), "closed channel cannot show a live acknowledgement window")
        val noAdvance = running().let { it.copy(taskRuntime = it.taskRuntime!!.copy(lastAdvancedNanos = null)) }
        verify(build(noAdvance).timing.contains("尚无计数增长"), "a newly claimed task does not fabricate past progress")
        val oldDeadline = running().let { it.copy(taskRuntime = it.taskRuntime!!.copy(leaseDeadlineNanos = nowNanos - 3_000_000_000L)) }
        verify(build(oldDeadline).timing.contains("状态确认窗口 0秒"), "expired deadline cannot become a negative countdown")
        val disconnected = build(running().copy(connected = false, connectionStatus = "等待重连"))
        verify(disconnected.tone == ExecutorOverlayText.Tone.WAITING, "a task does not look healthy while disconnected")
        verify(build(running().copy(status = "出错：本地异常")).tone == ExecutorOverlayText.Tone.ERROR, "explicit executor failure gets an error tone")
        verify(!all(active).contains('%') && !all(active).contains("完成率"), "no unknown total is converted into an invented percentage")

        // Exercise the production notice ingress as well as the formatter's second redaction boundary.
        ExecutorState.update { ExecutorState.Ui() }
        ExecutorState.logTask(123, 4, "[ERROR] token=fixture-token password=fixture-password https://example.invalid/login?key=fixture-link")
        val redacted = build(ExecutorState.ui.value)
        verify(redacted.recentError && !all(redacted).contains("fixture-token") && !all(redacted).contains("fixture-password"), "task error remains highlighted after credential redaction")
        verify(!redacted.recent.contains("https://") && !redacted.recent.contains("fixture-link"), "notice ingress hides complete links before overlay display")
        verify(redacted.error?.contains("最近异常") == true && !redacted.error.orEmpty().contains("fixture-link"), "persistent error card uses the same sanitized notice")
        ExecutorState.log("later progress record")
        val afterInfo = build(ExecutorState.ui.value)
        verify(afterInfo.recent.contains("later progress record") && !afterInfo.recentError, "later ordinary progress replaces only the latest-log row")
        verify(afterInfo.error == redacted.error, "later ordinary progress must not erase the last error card")
        val direct = build(running().copy(recentEvent = RuntimeNotice("Authorization: Bearer fixture-bearer", nowMillis - 2_000, "error")))
        verify(direct.recentError && direct.recent.contains("2秒前") && !direct.recent.contains("fixture-bearer"), "direct error notice has a second credential filter and useful age")
        val directPersistent = build(running().copy(recentError = RuntimeNotice(
            "persistent token=persistent-secret https://example.invalid/login?key=persistent-link", nowMillis - 7_000, "error")))
        verify(directPersistent.error?.contains("7秒前") == true && !all(directPersistent).contains("persistent-secret") &&
            !directPersistent.error.orEmpty().contains("https://") && !all(directPersistent).contains("persistent-link"),
            "persistent error rendering independently redacts credentials and complete links")
        ExecutorState.clearLogs()
        verify(build(ExecutorState.ui.value).recent == "暂无运行记录", "cleared display also clears the latest overlay notice")
        verify(build(ExecutorState.ui.value).error == null, "clearing the display also dismisses the persistent error card")
        println("PASS: $checks overlay text, stale/unknown health, quota, progress, timing and redaction checks")
    }
}
