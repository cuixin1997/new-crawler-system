package com.crawler.executor

import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object ExecutorDiagnosticsRegression {
    private var checks = 0
    private fun verify(ok: Boolean, message: String) { check(ok) { message }; checks++ }
    private fun waitFor(message: String, test: () -> Boolean) {
        val end = System.nanoTime() + 2_000_000_000L
        while (!test() && System.nanoTime() < end) Thread.sleep(5)
        verify(test(), message)
    }

    @JvmStatic fun main(args: Array<String>) {
        var now = 1L
        val observed = mutableListOf<TaskProgressSnapshot>()
        val progress = TaskRunProgress(600, {}, observe = { observed.add(it) }, clock = { now })
        progress.phase("search"); progress.activity(); progress.pulse()
        verify(progress.snapshot().lastAdvancedNanos == null, "phase/log/diagnostic pulse must not count as progress")
        now = 10; progress.report("note", 2, 5)
        verify(progress.snapshot().scrolls == 2L && progress.snapshot().records == 5L, "structured script counters work without a lease")
        verify(progress.snapshot().lastAdvancedNanos == 10_000_000L, "real counter increase records monotonic observation time")
        now = 20; progress.report("parsing", 1, 3); progress.phase("cooldown"); progress.activity()
        verify(progress.snapshot().scrolls == 2L && progress.snapshot().records == 5L, "counter values never regress")
        verify(progress.snapshot().lastAdvancedNanos == 10_000_000L, "backward/same counters and cooldown do not advance time")
        now = 30; progress.upload(true, false, "one")
        now = 40; progress.upload(true, false, "one")
        verify(progress.snapshot().confirmedUploads == 1 && progress.snapshot().lastAdvancedNanos == 30_000_000L,
            "duplicate upload receipt does not fake a new batch or new progress")
        progress.upload(false, true, "two"); progress.detail(true); progress.detail(false)
        verify(progress.snapshot().skippedUploads == 1 && progress.snapshot().detailsCreated == 1 && progress.snapshot().detailsReused == 1,
            "confirmed/reused batches and created/reused details remain separate")
        val before = progress.snapshot()
        progress.report("invented", Long.MAX_VALUE, -1)
        verify(progress.snapshot() == before, "invalid observation cannot corrupt counters")
        val brokenObserver = TaskRunProgress(600, {}, observe = { error("synthetic observer failure") })
        brokenObserver.report("search", 1, 2); brokenObserver.upload(true, false, "ok"); brokenObserver.detail(true)
        verify(brokenObserver.snapshot().records == 2L && brokenObserver.snapshot().confirmedUploads == 1,
            "observer failures cannot alter task operations")

        val first = TaskRuntimeSnapshot(10, "first", "biz", 1, 0, 16, "com.example.target", startedNanos = 1)
        ExecutorState.update { it.copy(taskRuntime = first) }
        ExecutorState.updateTaskRuntime(10, 1) { it.copy(records = 7) }
        verify(ExecutorState.ui.value.taskRuntime?.records == 7L, "matching run receives structured data")
        val second = first.copy(taskId = 11, runCount = 2, name = "second", records = 0)
        ExecutorState.update { it.copy(taskRuntime = second) }
        ExecutorState.updateTaskRuntime(10, 1) { it.copy(records = 999, statusChannel = "connected") }
        verify(ExecutorState.ui.value.taskRuntime == second, "late counter/WS observer from an older run is ignored")
        ExecutorState.update { it.copy(taskRuntime = null) }
        ExecutorState.updateTaskRuntime(11, 2) { it.copy(records = 999) }
        verify(ExecutorState.ui.value.taskRuntime == null, "completion cannot be undone by a late observer")
        ExecutorState.log("准备 https://example.invalid/path?token=private-value password=secret-password")
        val notice = ExecutorState.ui.value.recentEvent!!
        verify(!notice.text.contains("private-value") && !notice.text.contains("secret-password") && !notice.text.contains("https://"),
            "notice is a short credential-redacted summary with URLs hidden")
        ExecutorState.logTask(11, 2, "[ERROR] fixture error")
        verify(ExecutorState.ui.value.recentEvent?.severity == "error", "known task error events retain explicit severity")
        val lastError = ExecutorState.ui.value.recentError
        ExecutorState.log("[PROGRESS] ordinary status pulse")
        verify(lastError != null && ExecutorState.ui.value.recentError == lastError,
            "normal progress and summary logs cannot overwrite the latest explicit error")
        ExecutorState.log("执行完成 — {\"private_payload\":\"must-not-show\"}")
        verify(!ExecutorState.ui.value.recentEvent!!.text.contains("must-not-show"), "structured result bodies do not enter notices")
        ExecutorState.clearLogs()
        verify(ExecutorState.ui.value.recentEvent == null && ExecutorState.ui.value.recentError == null,
            "clearing displayed logs also clears the recent-log and recent-error readouts")

        val caller = Thread.currentThread().name
        val calls = AtomicInteger(); val activeReads = AtomicInteger(); val maximum = AtomicInteger(); val publications = AtomicInteger()
        val poller = DiagnosticsPoller(read = {
            val active = activeReads.incrementAndGet(); maximum.updateAndGet { maxOf(it, active) }
            try {
                check(Thread.currentThread().name != caller)
                if (calls.incrementAndGet() == 1) error("synthetic read failure")
                DeviceDiagnostics(sampledNanos = System.nanoTime())
            } finally { activeReads.decrementAndGet() }
        }, publish = {
            if (publications.incrementAndGet() == 1) error("synthetic publish failure")
        }, intervalMillis = 5)
        waitFor("read/publish failures do not stop later samples") { publications.get() >= 3 }
        poller.close()
        waitFor("sampler worker terminates after close") { poller.isTerminated() }
        verify(maximum.get() == 1, "sampling never overlaps or runs on the caller")
        val afterClose = publications.get(); Thread.sleep(30)
        verify(publications.get() == afterClose, "closed sampler produces no further observations")

        val entered = CountDownLatch(1); val release = AtomicBoolean(false); val late = AtomicInteger()
        val slow = DiagnosticsPoller(read = {
            entered.countDown()
            while (!release.get()) try { Thread.sleep(5) } catch (_: InterruptedException) { }
            1
        }, publish = { late.incrementAndGet() }, intervalMillis = 5)
        verify(entered.await(1, TimeUnit.SECONDS), "slow read fixture started on the worker")
        val stoppingAt = System.nanoTime(); slow.close()
        verify(System.nanoTime() - stoppingAt < 100_000_000L, "closing a slow sampler never blocks UI/task shutdown")
        release.set(true)
        waitFor("cancelled read eventually releases its daemon") { slow.isTerminated() }
        verify(late.get() == 0, "a completed slow read after shutdown is not published")

        val sampled = CountDownLatch(1)
        var samplerResult: DeviceDiagnostics? = null
        var source: TaskRuntimeSnapshot? = null
        val sampler = ExecutorDiagnosticsSampler(Context(), { "com.example.other" }, { first }, { 4 }) { value, task ->
            samplerResult = value; source = task; sampled.countDown()
        }
        verify(sampled.await(1, TimeUnit.SECONDS), "production sampler publishes a local diagnostic snapshot")
        sampler.close()
        val d = samplerResult!!
        verify(d.targetApp == first.targetApp && source == first, "target and source run are captured together for stale-publication gating")
        verify(d.accessibilityReady == true && d.rootStatus == "ROOT_NOT_CHECKED" && d.hookReceiverReady == true && d.hookTargetReady == false,
            "receiver listening, target ready and root-not-checked remain distinct states")
        verify(d.used == 9L && d.dailyLimit == 100L && d.cloudLogPending == 4 && d.buffered == 3 && d.dropped == 2L,
            "quota, cloud queue and target-scoped capture counters stay separate")
        verify(!d.toString().contains("private-account") && !d.toString().contains("private-token"), "diagnostic DTO omits account identifiers and credentials")
        verify(SamplerProbe.threads.all { it != caller }, "production SQLite/rule sampling is kept off the UI/caller thread")
        println("PASS executor diagnostics: $checks progress, stale-run, notice and sampler lifecycle checks")
    }
}
