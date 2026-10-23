package com.crawler.executor

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Production state object with an in-memory file sink; no Android, phone or server. */
object ExecutorStateRegression {
    private var checks = 0
    private fun verify(value: Boolean, message: String) {
        check(value) { message }
        checks++
    }

    private fun messages(): List<String> = ExecutorState.ui.value.logs.map { it.substring(9) }

    @JvmStatic fun main(args: Array<String>) {
        ExecutorState.clearLogs()
        ExecutorFileLog.reset()
        ExecutorState.update { it.copy(status = "running-test", taskOk = 0, taskFail = 7) }
        repeat(450) { ExecutorState.log("retention-$it") }
        verify(messages() == (150 until 450).map { "retention-$it" }, "view must retain the latest 300 messages in order")
        verify(ExecutorFileLog.snapshot().size == 450, "view retention must not truncate the file sink")

        ExecutorState.clearLogs()
        verify(messages().isEmpty(), "clear must empty the current view")
        verify(ExecutorState.ui.value.status == "running-test" && ExecutorState.ui.value.taskFail == 7,
            "clear must preserve task and connection status")
        verify(ExecutorFileLog.snapshot().size == 451, "clear must preserve old file entries and append its audit marker")
        ExecutorState.logTask(123, 4, "task-line")
        verify(messages() == listOf("task-line"), "task identity belongs in the diagnostic file without changing the view message")
        verify(ExecutorFileLog.snapshot().last() == "[task=123 run=4] task-line", "file task identity must include task and run")

        val failure = IllegalStateException("outer-test", IllegalArgumentException("inner-test"))
        ExecutorState.error("short-error", failure)
        verify(messages().last() == "short-error", "exception stack must not replace the short view message")
        val diagnostic = ExecutorFileLog.snapshot().last()
        verify(diagnostic.contains("IllegalStateException: outer-test") && diagnostic.contains("Caused by: java.lang.IllegalArgumentException: inner-test") && diagnostic.contains("ExecutorStateRegression"),
            "file exception must retain the complete cause chain and stack")

        ExecutorState.clearLogs()
        ExecutorFileLog.reset()
        val start = CountDownLatch(1)
        val done = CountDownLatch(9)
        val failureHolder = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        repeat(8) { writer ->
            Thread({
                try {
                    start.await()
                    repeat(400) { ExecutorState.log("writer-$writer-$it") }
                } catch (error: Throwable) { failureHolder.compareAndSet(null, error) }
                finally { done.countDown() }
            }, "state-writer-$writer").start()
        }
        Thread({
            try { start.await(); repeat(500) { ExecutorState.update { it.copy(taskOk = it.taskOk + 1) } } }
            catch (error: Throwable) { failureHolder.compareAndSet(null, error) }
            finally { done.countDown() }
        }, "state-updater").start()
        start.countDown()
        verify(done.await(10, TimeUnit.SECONDS) && failureHolder.get() == null, "concurrent writers must finish without exceptions")
        val accepted = ExecutorFileLog.snapshot()
        verify(accepted.size == 3200 && accepted.toSet().size == 3200, "concurrent logging must preserve every file entry exactly once")
        verify(messages() == accepted.takeLast(300), "view must match the last 300 accepted file messages without stale snapshot overwrite")
        verify(ExecutorState.ui.value.logs.all { Regex("\\d{2}:\\d{2}:\\d{2} .+").matches(it) }, "concurrent timestamps must remain well formed")
        verify(ExecutorState.ui.value.taskOk == 500 && ExecutorState.ui.value.taskFail == 7,
            "concurrent logging must preserve independent state updates")

        ExecutorState.clearLogs()
        ExecutorFileLog.reset()
        val raceStart = CountDownLatch(1)
        val raceDone = CountDownLatch(7)
        repeat(6) { writer ->
            Thread({
                try { raceStart.await(); repeat(200) { ExecutorState.log("clear-race-$writer-$it") } }
                catch (error: Throwable) { failureHolder.compareAndSet(null, error) }
                finally { raceDone.countDown() }
            }, "clear-race-$writer").start()
        }
        Thread({
            try { raceStart.await(); repeat(200) { ExecutorState.clearLogs() } }
            catch (error: Throwable) { failureHolder.compareAndSet(null, error) }
            finally { raceDone.countDown() }
        }, "state-clearer").start()
        raceStart.countDown()
        verify(raceDone.await(10, TimeUnit.SECONDS) && failureHolder.get() == null, "clear/write races must finish without exceptions")
        val raced = ExecutorFileLog.snapshot()
        val lastClear = raced.indexOfLast { it.startsWith("[INFO] 用户清空了") }
        verify(raced.count { it.startsWith("clear-race-") } == 1200, "clearing the view must not lose concurrent file entries")
        verify(raced.count { it.startsWith("[INFO] 用户清空了") } == 200, "every clear must retain its file marker")
        verify(messages() == raced.drop(lastClear + 1).takeLast(300), "cleared messages must not reappear through a stale log snapshot")
        ExecutorState.log("after-clear-race")
        verify(messages().last() == "after-clear-race", "logging must continue normally after concurrent clears")
        println("Executor state regression: $checks checks passed; 3200 concurrent writes, 1200 clear-race writes and 200 clears")
    }
}
