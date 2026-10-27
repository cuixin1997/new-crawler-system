package com.crawler.executor

import java.util.concurrent.CancellationException

/** Wait for a fresh identity without ever admitting an action under an unknown account. */
internal object IdentityRetry {
    fun transient(reason: String) = reason == "ACCOUNT_UNAVAILABLE" || reason == "ACCOUNT_DETECTING"

    fun <T> run(
        active: () -> Boolean,
        deadline: () -> Long,
        mayWait: () -> Boolean = { true },
        waiting: () -> Unit = {},
        terminal: (RequestLimitException) -> Unit = {},
        clock: () -> Long = System::nanoTime,
        sleep: (Long) -> Unit = Thread::sleep,
        waitMillis: Long = 8_000,
        check: () -> T,
    ): T {
        var retryDeadline: Long? = null
        while (true) {
            if (!active() || Thread.currentThread().isInterrupted || clock() >= deadline())
                throw CancellationException("账号重新识别等待已取消或超过操作时限")
            try {
                val result = check()
                if (!active() || Thread.currentThread().isInterrupted || clock() >= deadline())
                    throw CancellationException("账号校验完成时操作已取消或超过时限")
                return result
            }
            catch (failure: RequestLimitException) {
                if (!transient(failure.reason)) { terminal(failure); throw failure }
                // Android callbacks must return promptly; the background caller can retry.
                if (!mayWait()) throw failure
                val now = clock()
                if (retryDeadline == null) {
                    retryDeadline = now + waitMillis * 1_000_000L
                    waiting()
                }
                val remaining = minOf(retryDeadline, deadline()) - now
                if (remaining <= 0) { terminal(failure); throw failure }
                try { sleep(minOf(100L, (remaining / 1_000_000L).coerceAtLeast(1))) }
                catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CancellationException("账号重新识别等待已中断")
                }
            }
        }
    }
}
