package com.crawler.executor

import org.json.JSONArray
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/** Per-run, bounded cloud diagnostics. The producer never performs or waits for network I/O. */
class AsyncTaskLog(
    private val taskLabel: String,
    private val active: () -> Boolean,
    private val sender: (List<String>, TaskCallGuard) -> Unit,
    private val report: (String) -> Unit = { ExecutorState.log(it) },
    private val flushIntervalMillis: Long = 1500,
    private val requestTimeoutMillis: Long = 2000,
    private val retryMillis: Long = 1500,
) {
    private val monitor = Object()
    private val pending = ArrayDeque<String>()
    private var accepting = true
    private var closing = false
    private var inFlight = 0
    private var dropped = 0L
    @Volatile private var stopped = false
    @Volatile private var finishDeadline = Long.MAX_VALUE
    @Volatile private var deliveredAll = false
    private val worker = Thread({ sendLoop() }, "task-log-$taskLabel").apply {
        isDaemon = true
        start()
    }

    fun add(line: String) {
        // Keep the existing per-event and wire budgets before taking the short queue lock.
        var remaining = if (line.length <= 32_000) line
            else line.take(1000) + "\n[WARN] 日志过长，保留开头和末尾\n" + line.takeLast(30_000)
        val lines = ArrayList<String>()
        while (remaining.isNotEmpty()) {
            var end = minOf(remaining.length, 2000)
            while (JSONArray().put(remaining.substring(0, end)).toString().length > 8000) end /= 2
            if (end < remaining.length && Character.isHighSurrogate(remaining[end - 1]) && Character.isLowSurrogate(remaining[end])) end--
            lines.add(remaining.substring(0, end))
            remaining = remaining.substring(end)
        }
        var lost = 0
        synchronized(monitor) {
            if (!accepting || stopped) return
            for (part in lines) {
                if (pending.size + inFlight >= MAX_LINES) {
                    if (pending.isNotEmpty()) pending.removeFirst() else continue
                    lost++
                }
                pending.addLast(part)
            }
            dropped += lost
            monitor.notifyAll()
        }
        if (lost > 0) diagnostic("任务 $taskLabel 云端日志缓冲已满，丢弃 $lost 条最早待发日志；文件日志保留")
    }

    /** No new events are accepted afterwards; completion is bounded even on a broken connection. */
    fun finish(timeoutMillis: Long = 1500): Boolean {
        val budget = timeoutMillis.coerceIn(0, 10_000)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget)
        synchronized(monitor) {
            accepting = false
            closing = true
            finishDeadline = minOf(finishDeadline, deadline)
            monitor.notifyAll()
        }
        if (Thread.currentThread() === worker) return false
        try {
            val remaining = deadline - System.nanoTime()
            if (remaining > 0) {
                val millis = TimeUnit.NANOSECONDS.toMillis(remaining)
                val nanos = (remaining - TimeUnit.MILLISECONDS.toNanos(millis)).toInt()
                worker.join(millis, nanos)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (worker.isAlive) {
            stopped = true
            synchronized(monitor) { monitor.notifyAll() }
            worker.interrupt()
            diagnostic("任务 $taskLabel 云端日志收尾超过 ${budget}ms，已停止等待并取消发送；文件日志保留")
            return false
        }
        return deliveredAll
    }

    fun pendingLines(): Int = synchronized(monitor) { pending.size + inFlight }
    fun isTerminated(): Boolean = !worker.isAlive

    private fun canSend(): Boolean = !stopped && (finishDeadline == Long.MAX_VALUE || System.nanoTime() - finishDeadline < 0) &&
        try { active() } catch (_: Exception) { false }

    private fun sendLoop() {
        var nextSendAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(flushIntervalMillis.coerceAtLeast(1))
        try {
            while (canSend()) {
                val batch = synchronized(monitor) {
                    while (canSend()) {
                        if (pending.isEmpty()) {
                            if (closing) return
                            monitor.wait(100)
                        } else {
                            val remaining = nextSendAt - System.nanoTime()
                            if (!closing && pending.size < 50 && remaining > 0) {
                                monitor.wait(minOf(100, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)))
                            } else break
                        }
                    }
                    if (!canSend()) return
                    val selected = ArrayList<String>()
                    for (line in pending) {
                        if (selected.size == 50 || JSONArray(selected + line).toString().length > 8000) break
                        selected.add(line)
                    }
                    check(selected.isNotEmpty()) { "日志行超过传输预算" }
                    repeat(selected.size) { pending.removeFirst() }
                    inFlight = selected.size
                    selected
                }
                val requestDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestTimeoutMillis.coerceAtLeast(1))
                val guard = TaskCallGuard({ canSend() }, requestDeadline, { minOf(requestDeadline, finishDeadline) })
                try {
                    guard.check()
                    sender(batch, guard)
                    synchronized(monitor) { inFlight = 0 }
                    nextSendAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(flushIntervalMillis.coerceAtLeast(1))
                } catch (failure: Exception) {
                    var lost = 0
                    synchronized(monitor) {
                        inFlight = 0
                        // Retain the failed batch; trim only queued events when new logs filled the queue.
                        while (pending.size + batch.size > MAX_LINES) { pending.removeFirst(); lost++ }
                        for (line in batch.asReversed()) pending.addFirst(line)
                        dropped += lost
                    }
                    if (!canSend()) break
                    diagnostic("任务 $taskLabel 的 ${batch.size} 条日志上报失败，已保留等待重试（${failure.javaClass.simpleName}）")
                    if (lost > 0) diagnostic("任务 $taskLabel 日志重试缓冲已满，丢弃 $lost 条待发日志；文件日志保留")
                    nextSendAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(retryMillis.coerceAtLeast(1))
                    // A full queue must not bypass failure backoff and repeatedly hit a failing endpoint.
                    synchronized(monitor) {
                        while (canSend() && nextSendAt - System.nanoTime() > 0) {
                            monitor.wait(minOf(100, TimeUnit.NANOSECONDS.toMillis(nextSendAt - System.nanoTime()).coerceAtLeast(1)))
                        }
                    }
                }
            }
        } catch (_: InterruptedException) {
            // finish cancels the guard as well; CloudClient actively disconnects the pending HTTP request.
        } catch (failure: Exception) {
            diagnostic("任务 $taskLabel 云端日志线程退出（${failure.javaClass.simpleName}）；文件日志保留")
        } finally {
            val lost = synchronized(monitor) {
                accepting = false
                val count = pending.size + inFlight
                deliveredAll = count == 0 && dropped == 0L
                pending.clear()
                inFlight = 0
                count
            }
            stopped = true
            if (lost > 0) diagnostic("任务 $taskLabel 结束时 $lost 条云端日志未送达；请导出APP文件日志追踪")
        }
    }

    private fun diagnostic(line: String) { try { report(line) } catch (_: Exception) { /* diagnostics cannot change a task result */ } }

    companion object { private const val MAX_LINES = 500 }
}
