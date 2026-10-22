package com.crawler.executor

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private var checks = 0
private fun verify(value: Boolean, message: String) { check(value) { message }; checks++ }
private fun declaration(app: String, path: String, host: String = "") = JSONObject()
    .put("package", app).put("rules", JSONArray().put(JSONObject().put("host", host).put("path", path).put("maxBodyBytes", 4096)))

private fun post(json: JSONObject): String {
    Socket("127.0.0.1", HookReceiver.PORT).use { socket ->
        socket.soTimeout = 20_000
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        socket.getOutputStream().apply {
            write("POST /hook HTTP/1.1\r\nHost: localhost\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray())
            write(bytes)
            flush()
        }
        val response = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
        verify(response.startsWith("HTTP/1.1 200"), "successful HTTP response")
        val (headers, body) = response.split("\r\n\r\n", limit = 2)
        val length = headers.lineSequence().first { it.startsWith("Content-Length:") }.substringAfter(':').trim().toInt()
        verify(body.toByteArray(Charsets.UTF_8).size == length, "UTF-8 response framing")
        return body
    }
}

private fun sync(app: String, version: String) = JSONObject().put("type", "sync").put("app", app)
    .put("pid", 42).put("process", app).put("mounted", true).put("ruleVersion", version)

private fun confirmFreshSync(app: String, version: String) {
    // An accept that began before invalidation conservatively rejects its first
    // connection. The next regular sync captures the current generation.
    repeat(3) {
        post(sync(app, version))
        if (HookRegistry.ready(app)) return
    }
    error("fresh connections did not restore readiness")
}

private fun mirror(app: String, path: String, id: String) = JSONObject().put("type", "req").put("app", app)
    .put("pid", 42).put("process", app).put("id", id).put("request", JSONObject().put("url", "https://api.example.com$path"))
    .put("response", JSONObject().put("body", "中文镜像"))

/** Leave the HTTP body incomplete so the connection is accepted before invalidation. */
private class PendingSync(json: JSONObject) : AutoCloseable {
    private val socket = Socket("127.0.0.1", HookReceiver.PORT).apply { soTimeout = 5000 }
    private val bytes = json.toString().toByteArray(Charsets.UTF_8)
    init {
        socket.getOutputStream().apply {
            write("POST /hook HTTP/1.1\r\nHost: localhost\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray())
            write(bytes, 0, 1)
            flush()
        }
    }
    fun finish() {
        socket.getOutputStream().apply { write(bytes, 1, bytes.size - 1); flush() }
        verify(socket.getInputStream().readBytes().toString(Charsets.UTF_8).startsWith("HTTP/1.1 200"), "late sync receives current rules")
    }
    override fun close() = socket.close()
}

fun main(args: Array<String>) {
    val directory = File(args[0])
    when (args[1]) {
        "restore" -> {
            HookRegistry.open(directory, "scope-a")
            verify(HookRegistry.targetFor("biz") == "com.demo.app", "cold process restores cached declaration")
            verify(HookRegistry.accepts("com.demo.app", "https://api.example.com/feed"), "restored rule matches")
            verify(!HookRegistry.ready("com.demo.app"), "persisted config never implies live injection")
        }
        "scope" -> {
            HookRegistry.open(directory, "scope-b")
            verify(HookRegistry.targetFor("biz") == null, "another account/subscription cannot restore prior package")
            verify(HookRegistry.responseFor("com.demo.app").getJSONArray("rules").length() == 0, "old target receives disable snapshot")
        }
        "lifecycle" -> {
            val scoped = File(directory, "lifecycle")
            val app = "com.scope.app"
            HookRegistry.open(scoped, "first")
            val version = HookRegistry.responseFor(app).getString("version")
            val epoch = HookRegistry.connectionGeneration()
            HookReceiver.start()
            try {
                PendingSync(sync(app, version)).use { previousScope ->
                    post(JSONObject().put("type", "ping"))
                    HookRegistry.open(scoped, "second")
                    verify(HookRegistry.connectionGeneration() > epoch, "scope reset advances the generation monotonically")
                    previousScope.finish()
                    verify(!HookRegistry.ready(app), "in-flight connection cannot restore process state across scope reset")
                }
                confirmFreshSync(app, version)
                verify(HookRegistry.ready(app), "new scope accepts a fresh connection")
            } finally { HookReceiver.stop() }
        }
        "poll" -> {
            HookRegistry.open(File(directory, "poll"), "poll-scope")
            val app = "com.poll.app"
            val bridge = HookBridge(app)
            HookReceiver.start()
            try {
                post(mirror(app, "/feed", "pending-before-ready"))
                verify(bridge.poll(timeout_seconds = 0) == null, "poll never consumes a target before rule acknowledgement")
                confirmFreshSync(app, HookRegistry.responseFor(app).getString("version"))
                val immediate = bridge.poll(path = "/feed", timeout_seconds = 0)
                verify(immediate != null && JSONObject(immediate).getString("app") == app, "zero-timeout poll attempts one immediate read")
                verify(bridge.poll(timeout_seconds = 0) == null, "poll consumes the selected mirror once")
                post(mirror(app, "/other", "selected"))
                post(mirror("com.another.app", "/other", "other-app"))
                verify(bridge.poll(path = "/absent", timeout_seconds = 0) == null, "poll leaves unmatched traffic buffered")
                verify(bridge.latest(path = "/other") != null, "latest remains compatible and does not consume")
                verify(bridge.poll(path = "/other", timeout_seconds = 0) != null, "matching traffic remains consumable after latest")
                verify(JSONObject(bridge.stats()).getInt("buffered") == 0, "target stats exclude another app's remaining mirror")
                verify(JSONObject(HookBridge("com.another.app").stats()).getInt("buffered") == 1, "other app retains its own buffer count")
                verify(JSONObject(HookBridge().stats()).getInt("buffered") == 1, "legacy unscoped stats retain total buffer count")
                verify(HookReceiver.take("", "", "com.another.app") != null, "poll preserves another package's traffic")
                val start = System.nanoTime()
                verify(bridge.poll(timeout_seconds = 1) == null, "normal poll timeout returns null")
                verify(System.nanoTime() - start < 2_500_000_000L, "poll respects bounded timeout")
                try { bridge.wait(timeout_seconds = 0); error("wait must preserve timeout exception") }
                catch (_: IllegalStateException) { checks++ }
                val active = AtomicBoolean(false)
                val cancelled = HookBridge(app) { active.get() }
                val operations: List<() -> Unit> = listOf(
                    { cancelled.await_ready(0) }, { cancelled.wait(timeout_seconds = 0) },
                    { cancelled.poll(timeout_seconds = 0) }, { cancelled.latest() },
                    { cancelled.clear() }, { cancelled.stats() },
                )
                for (operation in operations) {
                    try { operation(); error("expired bridge must reject cached capability") }
                    catch (_: CancellationException) { checks++ }
                }
                active.set(true)
                val entered = CountDownLatch(1)
                val failure = AtomicReference<Throwable>()
                val waiting = HookBridge(app) { entered.countDown(); active.get() }
                val worker = thread(name = "hook-poll-cancel", isDaemon = true) {
                    try { waiting.poll(timeout_seconds = 30) }
                    catch (error: Throwable) { failure.set(error) }
                }
                verify(entered.await(1, TimeUnit.SECONDS), "poll entered active wait")
                active.set(false)
                worker.join(1500)
                verify(!worker.isAlive && failure.get() is CancellationException, "in-flight poll observes task cancellation promptly")
                val unready = HookBridge("com.not.ready")
                val interrupted = AtomicReference<Throwable>()
                val awaiter = thread(name = "hook-ready-interrupt", isDaemon = true) {
                    try { unready.await_ready(30) }
                    catch (error: Throwable) { interrupted.set(error) }
                }
                awaiter.interrupt()
                awaiter.join(1500)
                verify(!awaiter.isAlive && interrupted.get() is CancellationException, "readiness wait respects thread interruption")
            } finally { HookReceiver.stop() }
        }
        "large" -> {
            val app = "com.large.app"
            val rawLimit = 20 * 1024 * 1024
            HookRegistry.open(File(directory, "large"), "large-scope")
            val declared = declaration(app, "/feed")
            declared.getJSONArray("rules").getJSONObject(0).put("maxBodyBytes", rawLimit)
            HookRegistry.set("large", declared)
            val version = HookRegistry.responseFor(app).getString("version")
            verify(HookRegistry.responseFor(app).getJSONArray("rules").getJSONObject(0).getInt("maxBodyBytes") == rawLimit,
                "registry accepts exactly 20 MiB raw capture limit")
            try {
                val invalid = JSONObject(declared.toString())
                invalid.getJSONArray("rules").getJSONObject(0).put("maxBodyBytes", rawLimit + 1)
                HookRegistry.set("large", invalid)
                error("raw limit plus one must be rejected")
            } catch (_: IllegalArgumentException) { checks++ }
            verify(HookRegistry.responseFor(app).getString("version") == version,
                "invalid oversized declaration preserves active revision")
            val incomingField = HookReceiver::class.java.getDeclaredField("incomingBytes").apply { isAccessible = true }
            val incoming = incomingField.get(HookReceiver) as java.util.concurrent.atomic.AtomicLong
            val reserve = HookReceiver::class.java.getDeclaredMethod("reserveIncoming", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            try {
                verify(reserve.invoke(HookReceiver, 64 * 1024 * 1024) == true, "one maximum wire read fits incoming budget")
                verify(reserve.invoke(HookReceiver, 32 * 1024 * 1024) == true, "concurrent incoming bytes fit exact 96 MiB budget")
                verify(reserve.invoke(HookReceiver, 1) == false, "incoming budget refuses one extra byte")
            } finally { incoming.set(0) }
            verify(reserve.invoke(HookReceiver, 64 * 1024 * 1024 + 1) == false, "single wire read remains capped at 64 MiB")
            val raw = "{\"x\":\"" + "\\\\".repeat((rawLimit - 8) / 2) + "\"}"
            verify(raw.toByteArray(Charsets.UTF_8).size == rawLimit, "fixture JSON has exactly 20 MiB raw bytes")
            HookReceiver.clearBuffer()
            HookReceiver.start()
            try {
                val before = HookReceiver.droppedCount()
                repeat(3) { index ->
                    val message = mirror(app, "/feed", "large-$index")
                    message.getJSONObject("response").put("body", raw)
                    post(message)
                }
                verify(HookReceiver.bufferedCount() == 2 && HookReceiver.droppedCount() == before + 1,
                    "96 MiB byte budget keeps two 40 MiB mirrors and evicts oldest")
                verify(JSONObject(HookBridge(app).stats()).getLong("dropped") == 1L,
                    "target stats count its own evicted mirror")
                verify(JSONObject(HookBridge("com.unrelated.app").stats()).getLong("dropped") == 0L,
                    "another target's eviction cannot invalidate this app's capture window")
                HookBridge("com.unrelated.app").clear()
                verify(JSONObject(HookBridge(app).stats()).getLong("dropped") == 1L,
                    "clearing buffers cannot erase loss history")
                val first = HookReceiver.take("", "", app)!!
                verify(first.getString("id") == "large-1" && first.getJSONObject("response").getString("body") == raw,
                    "large escaped mirror is preserved byte for byte after HTTP decode")
                val last = HookReceiver.take("", "", app)!!
                verify(last.getString("id") == "large-2" && last.getJSONObject("response").getString("body") == raw,
                    "newest large mirror is independently consumable")
                verify(HookReceiver.bufferedCount() == 0, "consumption releases large mirror buffer budget")
                Socket("127.0.0.1", HookReceiver.PORT).use { socket ->
                    socket.soTimeout = 3000
                    socket.getOutputStream().write(("POST /hook HTTP/1.1\r\nContent-Length: ${64 * 1024 * 1024 + 1}\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII))
                    verify(socket.getInputStream().read() == -1, "wire ceiling plus one rejected from header before body allocation")
                }
                Socket("127.0.0.1", HookReceiver.PORT).use { socket ->
                    socket.getOutputStream().write("POST /hook HTTP/1.1\r\nContent-Length: 1048576\r\n\r\nx"
                        .toByteArray(Charsets.US_ASCII))
                }
                // A successful ping also ensures the accept loop remains usable after rejected/partial large reads.
                post(JSONObject().put("type", "ping"))
                val deadline = System.nanoTime() + 2_000_000_000L
                while (incoming.get() != 0L && System.nanoTime() < deadline) Thread.sleep(10)
                verify(incoming.get() == 0L, "partial and completed reads release all incoming reservations")
            } finally { HookReceiver.stop(); HookReceiver.clearBuffer() }
        }
        else -> {
            HookRegistry.open(directory, "scope-a")
            HookRegistry.set("biz", declaration("com.demo.app", "/feed", "API.EXAMPLE.COM"))
            val expected = HookRegistry.responseFor("com.demo.app")
            verify(Regex("[0-9a-f]{64}").matches(expected.getString("version")), "stable revision identifier")
            verify(HookRegistry.accepts("com.demo.app", "https://api.example.com/feed?q=1"), "query excluded, host case insensitive")
            verify(!HookRegistry.accepts("com.demo.app", "https://api.example.com.evil/feed"), "host exact")
            verify(!HookRegistry.accepts("com.demo.app", "https://api.example.com/feed/more"), "path exact")
            verify(!HookRegistry.accepts("com.demo.app", "https://api.example.com/Feed"), "path case sensitive")
            verify(HookRegistry.responseFor("com.legacy.app").isNull("rules"), "unconfigured legacy packages remain compatible")
            try { HookRegistry.set("biz", declaration("com.demo.app", "invalid")); error("must reject") }
            catch (_: IllegalArgumentException) { checks++ }
            verify(HookRegistry.responseFor("com.demo.app").getString("version") == expected.getString("version"), "invalid declaration preserves working revision")
            HookReceiver.start()
            try {
                verify(!HookRegistry.ready("com.demo.app"), "listening socket alone is not readiness")
                val response = JSONObject(post(sync("com.demo.app", "legacy")))
                verify(response.getString("version") == expected.getString("version"), "cross-process sync returns current revision")
                verify(!HookRegistry.ready("com.demo.app"), "old revision acknowledgement is not readiness")
                post(sync("com.demo.app", expected.getString("version")))
                verify(HookRegistry.ready("com.demo.app"), "matching mounted revision confirms readiness")
                val otherVersion = HookRegistry.responseFor("com.other.app").getString("version")
                post(sync("com.other.app", otherVersion))
                verify(HookRegistry.ready("com.other.app"), "other process acknowledged independently")
                HookRegistry.invalidateProcessState("com.demo.app")
                verify(!HookRegistry.ready("com.demo.app"), "stopped process acknowledgement cannot confirm replacement injection")
                verify(HookRegistry.ready("com.other.app"), "stopping one package preserves another process acknowledgement")
                verify(HookRegistry.targetFor("biz") == "com.demo.app", "stopping target preserves script ownership")
                verify(HookRegistry.responseFor("com.demo.app").toString() == expected.toString(), "stopping target preserves rule snapshot")
                confirmFreshSync("com.demo.app", expected.getString("version"))
                verify(HookRegistry.ready("com.demo.app"), "new process acknowledgement restores readiness")
                PendingSync(sync("com.demo.app", expected.getString("version"))).use { old ->
                    PendingSync(sync("com.other.app", otherVersion)).use { other ->
                        // The accept loop is sequential: this completed third connection
                        // proves both earlier sockets captured their generations already.
                        post(JSONObject().put("type", "ping"))
                        HookRegistry.invalidateProcessState("com.demo.app")
                        old.finish()
                        verify(!HookRegistry.ready("com.demo.app"), "old socket cannot restore a stopped PID acknowledgement")
                        other.finish()
                        verify(HookRegistry.ready("com.other.app"), "target invalidation preserves another package's in-flight socket")
                    }
                }
                confirmFreshSync("com.demo.app", expected.getString("version"))
                verify(HookRegistry.ready("com.demo.app"), "new connection can confirm even when PID is reused")
                HookRegistry.set("fresh", declaration("com.fresh.app", "/feed"))
                val freshVersion = HookRegistry.responseFor("com.fresh.app").getString("version")
                PendingSync(sync("com.fresh.app", freshVersion)).use { first ->
                    post(JSONObject().put("type", "ping"))
                    HookRegistry.invalidateProcessState("com.fresh.app")
                    first.finish()
                    verify(!HookRegistry.ready("com.fresh.app"), "first acknowledgement delayed across stop is rejected")
                }
                confirmFreshSync("com.fresh.app", freshVersion)
                verify(HookRegistry.ready("com.fresh.app"), "fresh process can acknowledge through a new connection")
                HookRegistry.disable("fresh")
                val oldScopeEpoch = HookRegistry.connectionGeneration()
                for (i in 0..128) HookRegistry.invalidateProcessState("com.churn.app$i")
                val overflowApp = "com.overflow.app"
                val overflowVersion = HookRegistry.responseFor(overflowApp).getString("version")
                HookRegistry.acknowledge(sync(overflowApp, overflowVersion), oldScopeEpoch)
                verify(!HookRegistry.ready(overflowApp), "bounded invalidation history conservatively rejects stale epochs")
                confirmFreshSync(overflowApp, overflowVersion)
                verify(HookRegistry.ready(overflowApp), "new connections remain usable after history overflow")
                post(mirror("com.demo.app", "/feed", "same"))
                post(mirror("com.demo.app", "/feed", "same"))
                post(mirror("com.demo.app", "/unselected", "unselected"))
                verify(HookReceiver.bufferedCount() == 1, "retry deduplicated and unselected traffic excluded")
                post(mirror("com.other.app", "/other", "other"))
                HookBridge("com.demo.app").clear()
                verify(HookReceiver.bufferedCount() == 1, "clearing one task preserves other target traffic")
                verify(HookReceiver.take("", "", "com.other.app") != null, "legacy mirror available to correct consumer")
                HookRegistry.set("second", declaration("com.demo.app", "/new"))
                verify(!HookRegistry.ready("com.demo.app"), "rule update invalidates readiness until acknowledgement")
                verify(HookRegistry.responseFor("com.demo.app").getJSONArray("rules").length() == 2, "same target rules unioned across businesses")
                HookRegistry.retain(setOf("biz"))
                verify(HookRegistry.responseFor("com.demo.app").getString("version") == expected.getString("version"), "removing business removes its rules")
                HookRegistry.disable("biz")
                verify(HookRegistry.responseFor("com.demo.app").getJSONArray("rules").length() == 0, "disabled package receives empty rules")
                verify(!HookRegistry.ready("com.demo.app"), "disabled revision invalidates previous acknowledgement")
                HookRegistry.set("biz", null)
                verify(HookRegistry.responseFor("com.demo.app").isNull("rules"), "valid rollback to legacy releases managed rules")
                HookRegistry.set("biz", declaration("com.demo.app", "/feed", "api.example.com"))
            } finally { HookReceiver.stop() }
        }
    }
    println("PASS hook channel ${args[1]}: $checks checks")
}
