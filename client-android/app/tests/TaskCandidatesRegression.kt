package com.crawler.executor

import java.util.concurrent.CancellationException

object TaskCandidatesRegression {
    @JvmStatic fun main(args: Array<String>) {
        var checks = 0
        fun verify(ok: Boolean, message: String) { check(ok) { message }; checks++ }
        val visited = mutableListOf<Long>()
        val failed = mutableListOf<Long>()
        // A pending missing-script candidate reappears on the next short page.
        repeat(2) {
            val result = TaskCandidates.run(3, { it + 1L }, { true }, { id ->
                visited.add(id)
                if (id == 1L) error("business has no published script")
                id == 2L
            }, { id, _ -> failed.add(id) })
            verify(result.didWork && result.failures == 1, "healthy task still runs beside a broken task")
        }
        verify(visited == listOf(1L, 2L, 3L, 1L, 2L, 3L), "each retry checks the remaining businesses")
        verify(failed == listOf(1L, 1L), "failure retains the offending task identity")
        val noWork = TaskCandidates.run(1, { 1L }, { true }, { error("missing") }, { _, _ -> })
        verify(!noWork.didWork && noWork.failures == 1, "failure does not masquerade as completed work")
        for (failure in listOf(CancellationException("cancelled"), InterruptedException("stopped"))) {
            visited.clear()
            try {
                TaskCandidates.run(2, { it + 1L }, { true }, { id -> visited.add(id); throw failure },
                    { _, _ -> error("cancellation must not be converted to a local failure") })
                error("expected cancellation")
            } catch (actual: Exception) { verify(actual === failure, "original cancellation propagates") }
            verify(visited == listOf(1L), "cancelled batch never checks a later task")
        }
        visited.clear()
        val inactive = TaskCandidates.run(2, { it + 1L }, { false }, { visited.add(it); true }, { _, _ -> })
        verify(visited.isEmpty() && !inactive.didWork, "stopped executor does not run candidates")
        var active = true
        visited.clear()
        TaskCandidates.run(2, { it + 1L }, { active }, { visited.add(it); error("missing") }, { _, _ -> active = false })
        verify(visited == listOf(1L), "stop between candidates ends the batch")
        val sessionFailure = IllegalStateException("session-wide authorization failure")
        visited.clear()
        try {
            TaskCandidates.run(2, { it + 1L }, { true }, { visited.add(it); throw sessionFailure },
                { _, failure -> throw failure })
            error("global failure must propagate")
        } catch (actual: Exception) { verify(actual === sessionFailure, "session-wide error can abort the batch") }
        verify(visited == listOf(1L), "invalid session does not trigger requests for later tasks")
        println("PASS candidate isolation: $checks checks")
    }
}
