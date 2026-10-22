package com.crawler.executor

import java.util.concurrent.CancellationException

/** A broken task must not prevent the remaining candidates from being inspected. */
internal object TaskCandidates {
    data class Result(val didWork: Boolean, val failures: Int)

    fun run(count: Int, idAt: (Int) -> Long, active: () -> Boolean,
            attempt: (Long) -> Boolean, onFailure: (Long, Exception) -> Unit): Result {
        var didWork = false
        var failures = 0
        for (index in 0 until count) {
            if (!active() || Thread.currentThread().isInterrupted) break
            val id = idAt(index)
            try {
                didWork = attempt(id) || didWork
            } catch (interrupted: InterruptedException) {
                throw interrupted
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // The caller can rethrow session-wide failures; never conceal cancellation.
                onFailure(id, failure)
                failures++
            }
        }
        return Result(didWork, failures)
    }
}
