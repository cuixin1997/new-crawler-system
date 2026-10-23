package com.crawler.executor

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object AsyncTaskLogRegression {
    private var checks = 0
    @Synchronized private fun verify(value: Boolean, description: String) { check(value) { description }; checks++ }
    private fun await(description: String, timeoutMillis: Long = 3000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!condition() && System.nanoTime() - deadline < 0) Thread.sleep(5)
        verify(condition(), description)
    }
    @JvmStatic fun main(args: Array<String>) {
        val calls = Collections.synchronizedList(mutableListOf<List<String>>())
        val normal = AsyncTaskLog("budget", { true }, { lines, _ ->
            verify(lines.size <= 50, "batch row budget")
            verify(lines.all { it.length <= 2000 }, "single row budget")
            verify(JSONArray(lines).toString().length <= 8000, "encoded JSON field budget")
            calls.add(lines.toList())
        }, {}, flushIntervalMillis = 10)
        val unicode = "line 中文 😀\n".repeat(1000)
        val controls = "\u0000".repeat(2000)
        normal.add(unicode); normal.add(controls)
        verify(normal.finish(2000), "normal finish drains all accepted rows")
        verify(calls.flatten().joinToString("") == unicode + controls, "split is lossless and preserves Unicode order")
        verify(normal.isTerminated(), "normal sender terminates")
        val completedCalls = calls.size
        normal.add("late event must stay local")
        verify(calls.size == completedCalls && normal.pendingLines() == 0, "late events rejected after finish")

        val longRows = Collections.synchronizedList(mutableListOf<String>())
        val long = AsyncTaskLog("long", { true }, { lines, _ -> longRows.addAll(lines) }, {}, flushIntervalMillis = 10)
        val original = "a".repeat(40_000) + "end"
        long.add(original)
        verify(long.finish(2000), "long event drains")
        val clipped = longRows.joinToString("")
        verify(clipped.startsWith("a".repeat(1000)) && clipped.endsWith("end") && clipped.contains("保留开头和末尾"), "long event has explicit clipping marker and retains tail")

        val entered = CountDownLatch(1)
        val release = AtomicBoolean(false)
        val diagnostics = Collections.synchronizedList(mutableListOf<String>())
        val blocked = AsyncTaskLog("blocked", { true }, { _, guard ->
            entered.countDown()
            while (!release.get()) { guard.check(); Thread.sleep(5) }
        }, { diagnostics.add(it) }, flushIntervalMillis = 1)
        blocked.add("first")
        verify(entered.await(2, TimeUnit.SECONDS), "background sender started")
        val caller = Thread.currentThread().name
        val start = System.nanoTime()
        repeat(1000) { blocked.add("queued-$it") }
        verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1000, "producer does not wait for blocked sender")
        verify(blocked.pendingLines() <= 500, "queue includes in-flight batch in 500 row cap")
        verify(diagnostics.any { it.contains("缓冲已满") }, "queue loss explicitly reported")
        val finishedAt = System.nanoTime()
        verify(!blocked.finish(100), "blocked sender cannot report successful drain")
        verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - finishedAt) < 500, "finish returns within bounded budget")
        await("guard cancellation terminates background sender") { blocked.isTerminated() }
        verify(diagnostics.any { it.contains("未送达") || it.contains("取消发送") }, "undelivered final logs explicitly reported")
        verify(Thread.currentThread().name == caller, "sender never takes producer thread")

        val attempts = AtomicInteger()
        val delivered = Collections.synchronizedList(mutableListOf<String>())
        val retry = AsyncTaskLog("retry", { true }, { lines, _ ->
            if (attempts.incrementAndGet() == 1) error("temporary unavailable")
            delivered.addAll(lines)
        }, {}, flushIntervalMillis = 1, retryMillis = 30)
        retry.add("keep-A"); retry.add("keep-B")
        await("failed batch retried") { delivered.size == 2 }
        verify(retry.finish(500), "recovered sender drains")
        verify(delivered == listOf("keep-A", "keep-B"), "retry retains order without successful-batch duplicates")

        val retryAttempts = AtomicInteger()
        val failed = AsyncTaskLog("backoff", { true }, { _, _ -> retryAttempts.incrementAndGet(); error("offline") }, {},
            flushIntervalMillis = 1, retryMillis = 100)
        repeat(100) { failed.add("full-$it") }
        Thread.sleep(80)
        verify(retryAttempts.get() <= 1, "full queue cannot bypass failure backoff")
        verify(!failed.finish(40), "permanent failures cannot block finish")
        await("permanently failing sender terminates") { failed.isTerminated() }

        val active = AtomicBoolean(true)
        val canceledCalls = AtomicInteger()
        val canceled = AsyncTaskLog("cancel", { active.get() }, { _, _ -> canceledCalls.incrementAndGet() }, {}, flushIntervalMillis = 1000)
        canceled.add("must not outlive task")
        active.set(false)
        await("lifecycle cancellation stops idle worker") { canceled.isTerminated() }
        verify(canceledCalls.get() == 0, "canceled lifecycle does not send queued lines")

        val privateReceiver = Collections.synchronizedList(mutableListOf<String>())
        val nextRun = AsyncTaskLog("next-run", { true }, { lines, _ -> privateReceiver.addAll(lines) }, {}, flushIntervalMillis = 1)
        nextRun.add("only-next-run")
        verify(nextRun.finish(500), "next run independent drain")
        verify(privateReceiver == listOf("only-next-run"), "no late rows cross run boundary")

        // Actual HttpURLConnection: server accepts a request but never responds until after the guard expires.
        val httpEntered = CountDownLatch(1)
        val httpRelease = CountDownLatch(1)
        val slowMode = AtomicBoolean(false)
        val forms = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val httpExecutor = Executors.newCachedThreadPool { Thread(it, "async-log-http-fixture").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = httpExecutor
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) }
            val form = body.split('&').associate { part ->
                val pair = part.split('=', limit = 2)
                URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
            }
            forms.add(form)
            if (slowMode.get()) {
                httpEntered.countDown()
                httpRelease.await(4, TimeUnit.SECONDS)
            }
            try {
                val response = "{\"ret\":200,\"data\":{\"ok\":true},\"msg\":\"\"}".toByteArray()
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            } catch (_: Exception) { } finally { exchange.close() }
        }
        server.start()
        try {
            val client = CloudClient("http://127.0.0.1:${server.address.port}")
            val successLog = AsyncTaskLog("success-http", { true }, { lines, guard -> client.addLog(19, lines, "fixture-device", 7, guard) }, {}, flushIntervalMillis = 1)
            successLog.add("acknowledged")
            verify(successLog.finish(1000), "real AddLog ok object response drains successfully")
            verify(forms.first()["taskId"] == "19" && forms.first()["runCount"] == "7" && forms.first()["device"] == "fixture-device", "HTTP batch bound to original task, round and device")
            verify(JSONArray(forms.first()["lines"]).getString(0) == "acknowledged", "actual form preserves JSON lines")
            slowMode.set(true)
            val httpLog = AsyncTaskLog("http-run", { true }, { lines, guard -> client.addLog(19, lines, "fixture-device", 7, guard) }, {},
                flushIntervalMillis = 1, requestTimeoutMillis = 250, retryMillis = 1000)
            httpLog.add("network-blocked")
            verify(httpEntered.await(2, TimeUnit.SECONDS), "actual HTTP request entered server")
            val enqueueStart = System.nanoTime()
            httpLog.add("caller-can-continue")
            verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - enqueueStart) < 100, "real blocked HTTP does not block producer")
            val closeStart = System.nanoTime()
            verify(!httpLog.finish(80), "actual blocked HTTP finish is bounded")
            verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart) < 400, "actual HTTP cannot extend final wait")
            await("real guarded HTTP sender exits after cancellation", 2000) { httpLog.isTerminated() }
            verify(httpLog.pendingLines() == 0, "terminated HTTP sender releases queue memory")
        } finally {
            httpRelease.countDown()
            server.stop(0)
            httpExecutor.shutdownNow()
        }
        println("PASS: $checks async cloud log, wire budget, bounded queue/retry/finish and real HTTP cancellation checks")
    }
}
