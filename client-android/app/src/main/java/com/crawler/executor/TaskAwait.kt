package com.crawler.executor

import java.util.concurrent.Future
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Progress never extends the original execution deadline or changes a task result. */
internal object TaskAwait {
    fun <T> await(future: Future<T>, timeoutMillis: Long, onProgress: () -> Unit, pollMillis: Long = 15_000): T {
        val active = AtomicBoolean(true)
        val monitor = Executors.newSingleThreadScheduledExecutor { work ->
            Thread(work, "task-log-progress").apply { isDaemon = true }
        }
        val interval = pollMillis.coerceAtLeast(1)
        monitor.scheduleWithFixedDelay({
            if (active.get() && !future.isDone) {
                try { onProgress() } catch (_: Exception) { /* diagnostics cannot fail a script */ }
            }
        }, interval, interval, TimeUnit.MILLISECONDS)
        try {
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } finally {
            active.set(false)
            monitor.shutdownNow()
        }
    }
}
