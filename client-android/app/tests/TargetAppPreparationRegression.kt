package com.crawler.executor

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong

object TargetAppPreparationRegression {
    @JvmStatic fun main(args: Array<String>) {
        val context = android.content.Context()
        val clock = AtomicLong(0)
        var active = true
        var checks = 0
        fun verify(value: Boolean) { check(value); checks++ }
        fun reset() {
            RequestLimiter.reset(); AppCommands.calls = 0; AppCommands.onStep = null
            AppCommands.success = true; active = true; clock.set(0)
        }
        fun run(binding: String = "binding-A") = TargetAppPreparation.prepareWithin(context, "com.example.target", binding, {active}, 1, clock::get)
        fun denied(reason: String, block: () -> Unit) {
            try { block(); error("expected $reason") }
            catch (failure: RequestLimitException) { verify(failure.reason == reason) }
        }
        reset(); RequestLimiter.ready = true
        verify(run()); verify(AppCommands.calls == 0); verify(RequestLimiter.fullChecks == 1)
        reset()
        verify(run()); verify(AppCommands.calls == 1); verify(RequestLimiter.identityChecks >= 4)
        verify(RequestLimiter.fullChecks >= 2)
        reset(); AppCommands.success = false
        verify(!run()); verify(AppCommands.calls == 1 && RequestLimiter.fullChecks == 0)
        reset(); denied("ACCOUNT_REQUIRED") {run("")}; verify(AppCommands.calls == 0)
        reset(); RequestLimiter.currentBinding = "binding-B"
        denied("ACCOUNT_CHANGED") {run()}; verify(AppCommands.calls == 0)
        for (reason in listOf("ACCOUNT_UNAVAILABLE", "ACCOUNT_LOGGED_OUT", "DAILY_LIMIT", "COOLDOWN", "COUNTER_NOT_READY")) {
            reset(); RequestLimiter.denial = reason
            denied(reason) {run()}; verify(AppCommands.calls == 0)
        }
        reset(); AppCommands.onStep = {RequestLimiter.currentBinding = "binding-B"}
        denied("ACCOUNT_CHANGED") {run()}
        reset(); AppCommands.onStep = {active = false}
        try {run(); error("cancellation ignored")} catch (_: CancellationException) {checks++}
        reset(); AppCommands.onStep = {Thread.currentThread().interrupt()}
        try {run(); error("interruption ignored")} catch (_: CancellationException) {checks++}
        finally {Thread.interrupted()}
        reset(); AppCommands.onStep = {clock.set(2_000_000L)}
        verify(!run())
        reset(); AppCommands.onStep = {RequestLimiter.fullDenial = "DAILY_LIMIT"}
        denied("DAILY_LIMIT") {run()}
        reset(); AppCommands.onStep = {clock.set(2_000_000L);active = false}
        try {run(); error("deadline swallowed external cancellation")} catch (_: CancellationException) {checks++}
        println("PASS: $checks production target preparation checks: readiness, fixed binding, hard restrictions, native failure, cancellation, interruption and deadline")
    }
}
