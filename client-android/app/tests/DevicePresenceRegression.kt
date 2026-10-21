package com.crawler.executor

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Real guarded HttpURLConnection against an isolated loopback server; no Android/ROOT/cloud. */
object DevicePresenceRegression {
    private var checks = 0
    private fun verify(value: Boolean, message: String) { checks++; check(value) { message } }
    private fun until(message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        verify(condition(), message)
    }
    @JvmStatic fun main(args: Array<String>) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.executor = executor
        val mode = AtomicReference("initial-hold")
        val logins = AtomicInteger()
        val beats = AtomicInteger()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelledEntered = CountDownLatch(1)
        val cancelledRelease = CountDownLatch(1)
        server.createContext("/") { exchange ->
            try {
                val login = exchange.requestURI.rawQuery.contains("Auth.Login")
                val reply = if (login) {
                    val input = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                    check(input.contains("username=fixture") && input.contains("password=not-live"))
                    val number = logins.incrementAndGet()
                    if (mode.get() == "bad-password") """{"ret":400,"msg":"invalid login"}"""
                    else """{"ret":200,"data":{"token":"session-$number"}}"""
                } else {
                    check(exchange.requestURI.rawQuery.contains("Task.DeviceHeartbeat")) { "Heartbeat scanned tasks" }
                    beats.incrementAndGet()
                    check(!exchange.requestHeaders.getFirst("token").isNullOrEmpty())
                    when (mode.get()) {
                        "initial-hold" -> { held.countDown(); release.await(4, TimeUnit.SECONDS) }
                        "cancel-hold" -> { cancelledEntered.countDown(); cancelledRelease.await(4, TimeUnit.SECONDS) }
                    }
                    when (mode.get()) {
                        "offline" -> """{"ret":500,"msg":"temporary"}"""
                        "disabled" -> """{"ret":403,"msg":"device disabled"}"""
                        "expired" -> { mode.set("ready"); """{"ret":401,"msg":"expired"}""" }
                        else -> """{"ret":200,"data":{"device":"phone","online":true}}"""
                    }
                }
                val body = reply.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } catch (_: Exception) { exchange.close() }
        }
        server.start()
        val client = CloudClient("http://127.0.0.1:${server.address.port}")
        val active = AtomicBoolean(true)
        val events = CopyOnWriteArrayList<Boolean>()
        val presence = DevicePresence(client, "fixture", "not-live", "phone", { active.get() },
            { online, _ -> events.add(online) }, intervalMillis = 40, timeoutMillis = 1500)
        try {
            presence.start()
            verify(held.await(2, TimeUnit.SECONDS), "startup did not log in and register immediately")
            verify(!presence.isOnline() && true !in events, "login alone falsely marked the device online")
            mode.set("ready"); release.countDown()
            until("successful registration did not confirm online") { presence.isOnline() }
            until("heartbeats stalled while task/capability thread was not progressing") { beats.get() >= 4 }
            verify(logins.get() == 1, "heartbeats repeatedly logged in and invalidated the session")
            mode.set("offline")
            until("failed heartbeat remained online") { !presence.isOnline() }
            verify(!presence.rejected, "temporary server failure incorrectly revoked binding cache")
            mode.set("ready")
            until("temporary network recovery did not reconnect") { presence.isOnline() }
            verify(logins.get() == 1, "network failure discarded a valid session")
            mode.set("disabled")
            until("disabled device was not marked rejected") { presence.rejected && !presence.isOnline() }
            mode.set("ready")
            until("re-enabled device did not reconnect") { presence.isOnline() && !presence.rejected }
            mode.set("expired")
            until("expired session did not automatically re-login") { logins.get() == 2 && presence.isOnline() }
            client.resetToken("session-1")
            verify(client.token == "session-2", "late rejection cleared a newer authenticated session")
            mode.set("cancel-hold")
            verify(cancelledEntered.await(2, TimeUnit.SECONDS), "cancellation fixture did not receive heartbeat")
            presence.close()
            val eventCount = events.size
            cancelledRelease.countDown()
            Thread.sleep(200)
            verify(!presence.isOnline() && events.size == eventCount, "late heartbeat revived a stopped service")
            mode.set("bad-password")
            val invalidClient = CloudClient("http://127.0.0.1:${server.address.port}")
            val invalidEvents = CopyOnWriteArrayList<Boolean>()
            val invalid = DevicePresence(invalidClient, "fixture", "not-live", "phone", { true },
                { online, _ -> invalidEvents.add(online) }, intervalMillis = 40, timeoutMillis = 1000)
            try {
                invalid.start()
                until("login rejection was not exposed") { invalid.rejected }
                verify(!invalid.isOnline() && true !in invalidEvents, "invalid credentials appeared online")
            } finally { invalid.close() }
            println("Device presence regression: $checks checks passed; real loopback HTTP, no cloud/device/ROOT")
        } finally {
            active.set(false); presence.close(); release.countDown(); cancelledRelease.countDown()
            server.stop(0); executor.shutdownNow()
        }
    }
}
