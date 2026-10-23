package com.crawler.executor

/** Production cooldown cache with deterministic clocks and real candidate iteration; no Android or database. */
object TaskCooldownGateRegression {
    private var checks = 0
    private fun verify(value: Boolean, message: String) { check(value) { message }; checks++ }
    private class Clock(var wall: Long = 1_000, var elapsed: Long = 100) {
        fun tick(delta: Long) { wall += delta; elapsed += delta }
        fun gate() = TaskCooldownGate({ wall }, { elapsed })
    }

    @JvmStatic fun main(args: Array<String>) {
        val clock = Clock()
        val gate = clock.gate()
        var waitingLogs = 0
        if (gate.defer("app.a", "binding.a", 11_000)) waitingLogs++
        var runtimeReads = 0
        var claims = 0
        // Each page is a fresh discovery result; the same target pause spans all five pages.
        repeat(5) {
            val result = TaskCandidates.run(100, { it.toLong() + 1 }, { true }, {
                if (gate.blocked("app.a", "binding.a") != null) false
                else { runtimeReads++; claims++; true }
            }) { _, failure -> throw failure }
            verify(!result.didWork && result.failures == 0, "blocked page neither claims nor reports candidate errors")
        }
        repeat(500) { if (gate.defer("app.a", "binding.a", 11_000)) waitingLogs++ }
        verify(runtimeReads == 0 && claims == 0 && waitingLogs == 1, "500 paused candidates produce no metadata read/claim and one waiting notice")
        verify(gate.blocked("app.b", "binding.b") == null, "one app's quota cannot pause another app")
        var otherClaims = 0
        val mixed = TaskCandidates.run(20, { it.toLong() }, { true }, { id ->
            val app = if (id % 2L == 0L) "app.a" else "app.b"
            val binding = if (app == "app.a") "binding.a" else "binding.b"
            if (gate.blocked(app, binding) != null) false else { otherClaims++; true }
        }) { _, failure -> throw failure }
        verify(mixed.didWork && otherClaims == 10, "mixed discovery continues runnable app candidates while skipping the cooling app")
        verify(gate.blocked("app.a", "binding.a")?.remainingMillis == 10_000L, "fixed cutoff reports remaining duration")
        clock.tick(9_999)
        verify(gate.blocked("app.a", "binding.a")?.remainingMillis == 1L, "millisecond before cutoff remains blocked")
        verify(gate.drainResumed().isEmpty(), "no recovery notice appears before cutoff")
        clock.tick(1)
        verify(gate.blocked("app.a", "binding.a") == null, "cutoff releases the cached pause")
        verify(gate.drainResumed() == listOf(TaskCooldownGate.Resumed("app.a", "binding.a", 11_000)), "cutoff creates exactly one recovery notice")
        verify(gate.drainResumed().isEmpty() && gate.blocked("app.a", "binding.a") == null, "repeat observations do not repeat recovery logs")

        verify(gate.defer("app.a", "binding.a", 20_000), "a later real quota window starts a new waiting notice")
        verify(!gate.defer("app.a", "binding.a", 21_000), "changing an active cutoff updates state without per-candidate log spam")
        verify(gate.blocked("app.a", "binding.a")?.retryAtMillis == 21_000L, "new cutoff is available for display")
        verify(gate.blocked("app.a", "binding.b") == null && gate.drainResumed().isEmpty(), "changed binding discards old pause without claiming cooldown recovery")
        verify(gate.defer("app.a", "binding.b", 30_000), "new binding has its own cooldown entry")
        verify(gate.invalidate("app.a") && !gate.invalidate("app.a"), "invalidation reports an old wait exactly once")
        verify(gate.blocked("app.a", "binding.b") == null && gate.drainResumed().isEmpty(), "policy invalidation clears pause and recovery notices")
        verify(!gate.defer("app.a", "binding.b", clock.wall), "already elapsed observations cannot create fresh waits")
        gate.defer("app.a", "binding.a", 30_000); gate.defer("app.b", "binding.b", 40_000)
        gate.retainApps(setOf("app.b"))
        verify(gate.blocked("app.a", "binding.a") == null && gate.blocked("app.b", "binding.b") != null, "removed business target is pruned without affecting active targets")
        gate.clear()
        verify(gate.blocked("app.b", "binding.b") == null && gate.drainResumed().isEmpty(), "lifecycle reset leaves no cached waits")

        val forward = Clock(); val forwardGate = forward.gate()
        forwardGate.defer("app.a", "binding.a", 11_000)
        forward.wall = 100_000
        verify(forwardGate.blocked("app.a", "binding.a")?.remainingMillis == 10_000L, "wall clock forward jump cannot release before monotonic budget")
        forward.elapsed += 9_999
        verify(forwardGate.blocked("app.a", "binding.a")?.remainingMillis == 1L, "forward clock still respects last elapsed millisecond")
        forward.elapsed++
        verify(forwardGate.blocked("app.a", "binding.a") == null, "elapsed budget can release after forward wall jump")
        val rollback = Clock(); val rollbackGate = rollback.gate()
        rollbackGate.defer("app.a", "binding.a", 11_000)
        rollback.tick(5_000); rollback.wall = 0
        verify(rollbackGate.blocked("app.a", "binding.a")?.remainingMillis == 11_000L, "wall clock rollback conservatively preserves absolute cutoff")
        rollback.elapsed += 10_000
        verify(rollbackGate.blocked("app.a", "binding.a") != null, "elapsed passage alone does not override rolled-back absolute cutoff")
        rollback.wall = 11_000
        verify(rollbackGate.blocked("app.a", "binding.a") == null, "both elapsed and absolute cutoff release after rollback")
        val repeatClock = Clock(); val repeatGate = repeatClock.gate()
        repeatGate.defer("app.a", "binding.a", 11_000)
        repeatClock.tick(9_000)
        repeatGate.defer("app.a", "binding.a", 11_000)
        repeatClock.tick(1_000)
        verify(repeatGate.blocked("app.a", "binding.a") == null, "re-reading a fixed deadline never restarts a full wait")

        val drainClock = Clock(); val drainGate = drainClock.gate()
        drainGate.defer("app.a", "binding.a", 2_000); drainGate.defer("app.b", "binding.b", 3_000)
        drainClock.tick(1_000)
        verify(drainGate.drainResumed().single().app == "app.a", "expiry notices are emitted without a later candidate access")
        verify(drainGate.blocked("app.b", "binding.b") != null, "draining one expired app leaves the other pause intact")
        drainClock.tick(1_000)
        drainGate.blocked("app.b", "binding.b")
        drainGate.defer("app.b", "binding.b", 5_000)
        verify(drainGate.drainResumed().isEmpty(), "a new active wait supersedes an undelivered recovery notice")
        drainClock.tick(2_000)
        drainGate.blocked("app.b", "binding.b")
        drainGate.blocked("app.b", "binding.c")
        verify(drainGate.drainResumed().isEmpty(), "binding change discards an already queued recovery notice from the old account")

        val cancelClock = Clock(); val cancelGate = cancelClock.gate()
        cancelGate.defer("app.a", "binding.a", 20_000)
        var active = true; var inspected = 0
        TaskCandidates.run(500, { it.toLong() }, { active }, {
            verify(cancelGate.blocked("app.a", "binding.a") != null, "active candidate remains blocked")
            inspected++
            if (inspected == 3) active = false
            false
        }) { _, failure -> throw failure }
        verify(inspected == 3, "stopping discovery prevents any further paused candidate inspection")
        val stopped = TaskCandidates.run(500, { error("stopped discovery requested an ID") }, { false },
            { error("stopped discovery inspected quota") }) { _, failure -> throw failure }
        verify(!stopped.didWork && stopped.failures == 0, "already stopped discovery performs no reads")
        try {
            Thread.currentThread().interrupt()
            TaskCandidates.run(500, { error("interrupted discovery requested an ID") }, { true },
                { error("interrupted discovery inspected quota") }) { _, failure -> throw failure }
            verify(Thread.currentThread().isInterrupted, "interrupted discovery performs no reads and preserves interrupt status")
        } finally { Thread.interrupted() }
        val extreme = TaskCooldownGate({ Long.MIN_VALUE }, { Long.MIN_VALUE })
        extreme.defer("app.a", "binding.a", Long.MAX_VALUE)
        verify(extreme.blocked("app.a", "binding.a")?.remainingMillis == Long.MAX_VALUE, "extreme clocks saturate instead of overflowing into early release")
        println("PASS: $checks cooldown discovery checks: 500 skipped candidates, target/binding isolation, recovery, clocks and stopped discovery")
    }
}
