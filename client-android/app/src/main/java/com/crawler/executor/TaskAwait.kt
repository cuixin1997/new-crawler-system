package com.crawler.executor

import java.util.concurrent.Future
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeoutException

/** Diagnostics cannot extend execution; only the task's server-confirmed deadline can. */
internal object TaskAwait {
    fun <T> await(future: Future<T>, timeoutMillis: Long, onProgress: () -> Unit, pollMillis: Long = 15_000,
                  remainingMillis: (() -> Long)? = null): T {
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
            if (remainingMillis == null) return future.get(timeoutMillis, TimeUnit.MILLISECONDS)
            while (true) {
                // The Python worker expires its action context in finally before completing the future.
                // A completed result must not be mistaken for a newly expired waiting task.
                if (future.isDone) return future.get()
                val remaining = remainingMillis()
                if (remaining <= 0) throw TimeoutException("Task deadline expired")
                try { return future.get(minOf(remaining,1000), TimeUnit.MILLISECONDS) }
                catch (_: TimeoutException) { /* Re-read the authoritative deadline; no self renewal. */ }
            }
        } finally {
            active.set(false)
            monitor.shutdownNow()
        }
    }
}
