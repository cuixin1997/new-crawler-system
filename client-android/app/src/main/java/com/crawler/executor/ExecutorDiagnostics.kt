package com.crawler.executor

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Local observations only: these values never authorize actions or renew a server lease. */
data class TaskRuntimeSnapshot(
    val taskId: Long,
    val name: String,
    val bizCode: String,
    val runCount: Long,
    val level: Int,
    val scriptVersion: Int,
    val targetApp: String,
    val stage: String = "preparing",
    val startedNanos: Long,
    val scrolls: Long = 0,
    val records: Long = 0,
    val confirmedUploads: Int = 0,
    val skippedUploads: Int = 0,
    val detailsCreated: Int = 0,
    val detailsReused: Int = 0,
    val lastAdvancedNanos: Long? = null,
    val statusChannel: String = "disabled",
    val leaseDeadlineNanos: Long? = null,
)

data class DeviceDiagnostics(
    val sampledNanos: Long = 0,
    val targetApp: String = "",
    val accessibilityReady: Boolean? = null,
    val rootStatus: String = "ROOT_NOT_CHECKED",
    val hookReceiverReady: Boolean? = null,
    val hookTargetReady: Boolean? = null,
    val buffered: Int? = null,
    val dropped: Long? = null,
    val quotaEnabled: Boolean? = null,
    val used: Long? = null,
    val dailyLimit: Long? = null,
    val reason: String = "",
    val cooldownUntilMillis: Long? = null,
    val fileLogError: String? = null,
    val cloudLogPending: Int? = null,
)

data class RuntimeNotice(val text: String, val atMillis: Long, val severity: String = "info")

internal data class TaskProgressSnapshot(
    val stage: String,
    val scrolls: Long,
    val records: Long,
    val confirmedUploads: Int,
    val skippedUploads: Int,
    val detailsCreated: Int,
    val detailsReused: Int,
    val lastAdvancedNanos: Long?,
)

/** Failures and slow reads stay on this daemon, never on the task or Android UI thread. */
internal class DiagnosticsPoller<T>(
    read: () -> T,
    publish: (T) -> Unit,
    intervalMillis: Long = 2000,
) : AutoCloseable {
    private val live = AtomicBoolean(true)
    private val executor = Executors.newSingleThreadScheduledExecutor { work ->
        Thread(work, "executor-diagnostics").apply { isDaemon = true }
    }
    private val polling = executor.scheduleWithFixedDelay({
        if (live.get()) try {
            val value = read()
            if (live.get()) publish(value)
        } catch (_: Exception) {
            // Keep the older sample so its age exposes a sampling failure; never fail collection.
        }
    }, 0, intervalMillis.coerceAtLeast(1), TimeUnit.MILLISECONDS)

    override fun close() {
        live.set(false)
        polling.cancel(true)
        executor.shutdownNow()
    }

    fun isTerminated(): Boolean = executor.isTerminated
}
