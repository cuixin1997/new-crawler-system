package com.crawler.executor

import android.content.Context

/** All SQLite, rule inspection and queue sampling is done off the UI thread. No network or capture reads. */
internal class ExecutorDiagnosticsSampler(
    context: Context,
    target: () -> String,
    currentTask: () -> TaskRuntimeSnapshot?,
    pendingCloudLogs: () -> Int?,
    publish: (DeviceDiagnostics, TaskRuntimeSnapshot?) -> Unit,
) : AutoCloseable {
    private data class Readout(val diagnostics: DeviceDiagnostics, val sourceTask: TaskRuntimeSnapshot?)
    private val app = context.applicationContext
    private val worker = DiagnosticsPoller(read = {
        val sourceTask = currentTask()
        val targetApp = sourceTask?.targetApp ?: target()
        val quota = if (targetApp.isBlank()) null else runCatching { RequestLimiter.status(targetApp) }.getOrNull()
        Readout(DeviceDiagnostics(
            sampledNanos = System.nanoTime(),
            targetApp = targetApp,
            accessibilityReady = runCatching { AccessibilityBridge.ready(app).first }.getOrNull(),
            rootStatus = RootMode.current().code,
            hookReceiverReady = HookReceiver.started,
            hookTargetReady = if (targetApp.isBlank()) null else runCatching { HookRegistry.ready(targetApp) }.getOrNull(),
            buffered = if (targetApp.isBlank()) null else HookReceiver.bufferedCount(targetApp),
            dropped = if (targetApp.isBlank()) null else HookReceiver.droppedCount(targetApp),
            quotaEnabled = quota?.optBoolean("enabled"),
            used = quota?.takeIf { it.has("used") }?.optLong("used"),
            dailyLimit = quota?.takeIf { it.has("dailyLimit") }?.optLong("dailyLimit"),
            reason = quota?.optString("reason").orEmpty(),
            cooldownUntilMillis = quota?.takeIf { it.has("cooldownUntil") }?.optLong("cooldownUntil"),
            fileLogError = ExecutorFileLog.lastError?.take(160),
            cloudLogPending = pendingCloudLogs(),
        ), sourceTask)
    }, publish = { publish(it.diagnostics, it.sourceTask) })

    override fun close() = worker.close()
}
