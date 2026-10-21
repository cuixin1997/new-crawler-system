package com.crawler.executor

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException
import java.util.concurrent.CountDownLatch

object TaskLoggingRegression {
    @JvmStatic fun main(args: Array<String>) {
        var now = 0L
        val logs = mutableListOf<String>()
        val progress = TaskRunProgress(600, logs::add) { now }
        progress.upload(false, false); progress.upload(true, false); progress.upload(false, true)
        repeat(20) { progress.detail(it % 2 == 0) }
        check(logs.size == 2)
        now = 12_000; progress.activity(); now = 15_000; progress.pulse()
        check(logs.last().contains("已运行 15s，剩余 585s"))
        check(logs.last().contains("已确认上传 1 批，复用已采 1 批"))
        check(logs.last().contains("新增详情 10 个，复用 10 个"))
        check(logs.last().contains("最近业务日志 3s 前"))
        check(progress.summary().contains("耗时 15s"))
        progress.upload(true, false, "same-record"); progress.upload(true, false, "same-record")
        check(progress.summary().contains("确认上传 2 批"))
        val future = CompletableFuture<String>()
        var pulses = 0
        check(TaskAwait.await(future, 1000, { pulses++; future.complete("done") }, 1) == "done")
        check(pulses == 1)
        val diagnosticFailure = CompletableFuture<String>()
        check(TaskAwait.await(diagnosticFailure, 1000, { diagnosticFailure.complete("still-success"); error("logging failed") }, 1) == "still-success")
        val blockedDiagnostic = CompletableFuture<String>()
        val tickStarted = CountDownLatch(1)
        val finisher = Thread { tickStarted.await(); blockedDiagnostic.complete("unblocked-result") }
        finisher.start()
        val slowLogStart = System.nanoTime()
        check(TaskAwait.await(blockedDiagnostic, 1000, { tickStarted.countDown(); Thread.sleep(3000) }, 1) == "unblocked-result")
        check((System.nanoTime() - slowLogStart) / 1_000_000 < 1000)
        finisher.join()
        val started = System.nanoTime()
        try { TaskAwait.await(CompletableFuture<String>(), 40, { pulses++ }, 2); error("deadline extended") }
        catch (_: TimeoutException) { check((System.nanoTime() - started) / 1_000_000 < 2000) }
        val cancelled = CompletableFuture<String>(); cancelled.cancel(false)
        try { TaskAwait.await(cancelled, 100, {}, 1); error("cancel swallowed") } catch (_: CancellationException) {}
        Thread.currentThread().interrupt()
        try { TaskAwait.await(CompletableFuture<String>(), 100, {}, 1); error("interrupt swallowed") }
        catch (_: InterruptedException) { Thread.interrupted() }
        println("PASS: progress counts, activity timestamps, deadline, diagnostic failure, cancellation and interruption")
    }
}
