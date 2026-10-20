package com.crawler.executor

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class Config(
    val serverUrl: String = "http://localhost:8080",
    val username: String = "test-device",
    val autoStartOnOpen: Boolean = true,
    val autoStartOnBoot: Boolean = true,
    val autoRootAccessibility: Boolean = true,
) {
    companion object {
        var current = Config()
        fun load(prefs: SharedPreferences) = current
    }
}

object ExecutorState {
    data class Ui(
        val running: Boolean = false,
        val preparing: Boolean = false,
        val rootResult: RootAccessibility.Result? = null,
        val status: String = "未启动",
    )
    class State(@Volatile var value: Ui)
    val ui = State(Ui())
    @Synchronized fun update(change: (Ui) -> Ui) { ui.value = change(ui.value) }
    fun log(message: String) = Unit
}

object TaskLoopService {
    @Volatile var running = false
    val starts = AtomicInteger()
    val bootStarts = AtomicInteger()
    val stops = AtomicInteger()
    var rejectStart = false
    var lastPrepareAccessibility = false
    fun startAtBoot(context: Context) {
        bootStarts.incrementAndGet()
    }
    fun start(context: Context, prepareAccessibility: Boolean = true) {
        check(!rejectStart) { "System rejected the foreground service" }
        starts.incrementAndGet()
        lastPrepareAccessibility = prepareAccessibility
        running = true
        ExecutorState.update { it.copy(running = true, status = "执行中") }
    }
    fun stop(context: Context) {
        stops.incrementAndGet()
        running = false
        ExecutorState.update { it.copy(running = false, status = "已停止") }
    }
}

object RootAccessibility {
    data class Result(val connected: Boolean, val message: String)
    val calls = AtomicInteger()
    val entered = CountDownLatch(1)
    var result = Result(true, "无障碍已连接")
    var release: CountDownLatch? = null
    var ignoreInterrupt = false
    var throwFailure = false
    fun enable(context: Context): Result {
        calls.incrementAndGet()
        entered.countDown()
        release?.let { barrier ->
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (true) {
                try {
                    check(barrier.await(100, TimeUnit.MILLISECONDS) || System.nanoTime() < deadline) {
                        "Test failed to release the ROOT operation"
                    }
                    if (barrier.count == 0L) break
                } catch (e: InterruptedException) {
                    if (!ignoreInterrupt) throw e
                }
            }
        }
        check(!throwFailure) { "ROOT process failed" }
        return result
    }
}
