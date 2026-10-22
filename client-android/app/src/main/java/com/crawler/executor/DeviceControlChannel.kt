package com.crawler.executor

import org.json.JSONObject
import java.net.URI
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal class DeviceDebugContext(val command: JSONObject, private val alive: () -> Boolean) {
    val requestId = command.getString("requestId")
    val operation = command.getString("operation")
    val leaseId = command.optString("leaseId")
    val arguments: JSONObject = command.optJSONObject("arguments") ?: JSONObject()
    private val deadline = command.getLong("deadlineAt")
    fun active(): Boolean = alive() && !Thread.currentThread().isInterrupted && System.currentTimeMillis() < deadline
    fun check() { if (!active()) throw CancellationException("DEBUG_COMMAND_EXPIRED") }
    fun guard() = TaskCallGuard({ active() }, System.nanoTime() + (deadline - System.currentTimeMillis()).coerceAtLeast(0) * 1_000_000)
}

/** Independent idle-capable control wire. Commands are accepted once and never replayed on reconnect. */
internal class DeviceControlChannel(
    baseUrl: String, port: Int, private val client: CloudClient, private val device: String,
    private val alive: () -> Boolean, private val state: () -> JSONObject,
    private val capabilities: () -> JSONObject, private val execute: (DeviceDebugContext) -> JSONObject,
    private val status: (Boolean) -> Unit = {},
    private val reset: () -> Unit = {},
) : AutoCloseable {
    private val endpoint: String
    private val live = AtomicBoolean(true)
    private val bootId = UUID.randomUUID().toString()
    @Volatile private var wire: TaskWebSocket? = null
    @Volatile private var epoch = ""
    private var worker: Thread? = null
    private val commands = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { runnable -> Thread(runnable, "device-debug-command").apply { isDaemon = true } })
    private val seen = linkedMapOf<String, Long>()
    init {
        val uri = URI(baseUrl)
        require(port in 1..65535 && uri.scheme in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null)
        endpoint = URI(if (uri.scheme == "https") "wss" else "ws", null, uri.host, port, "/", null, null).toASCIIString()
    }
    private fun stateMessage(expectedEpoch: String): JSONObject = JSONObject().put("action", "control_state")
        .put("connectionEpoch", expectedEpoch).put("state", state()).put("capabilities", capabilities())

    fun start() {
        worker = thread(name = "device-control-ws", isDaemon = true) {
            while (live.get() && alive()) {
                try {
                    DeviceOperationArbiter.disconnect()
                    reset()
                    val connection = TaskWebSocket(endpoint)
                    wire = connection
                    connection.use {
                        it.send(JSONObject().put("action", "hello").put("channel", "device_control").put("protocolVersion", 1)
                            .put("token", client.token).put("name", device).put("bootId", bootId)
                            .put("capabilities", capabilities()).put("state", state()).toString())
                        val welcome = JSONObject(it.read())
                        require(welcome.optString("action") == "control_welcome" && welcome.getInt("protocolVersion") == 1)
                        val currentEpoch = welcome.getString("connectionEpoch")
                        val deviceId = welcome.getLong("deviceId")
                        epoch = currentEpoch
                        status(true)
                        val ticker = thread(name = "device-control-state", isDaemon = true) {
                            try {
                                while (live.get() && alive() && epoch == currentEpoch) {
                                    it.send(stateMessage(currentEpoch).toString()); Thread.sleep(3000)
                                }
                            } catch (_: Exception) { connection.close() }
                        }
                        try {
                            while (live.get() && alive() && epoch == currentEpoch) {
                                val message = JSONObject(it.read())
                                when (message.optString("action")) {
                                    "control_ping" -> it.send(stateMessage(currentEpoch).toString())
                                    "control_revoke" -> {
                                        require(message.getString("connectionEpoch") == currentEpoch)
                                        DeviceOperationArbiter.release(message.getString("leaseId"))
                                    }
                                    "device_command" -> {
                                        require(message.getString("connectionEpoch") == currentEpoch && message.getLong("deviceId") == deviceId)
                                        val requestId = message.getString("requestId")
                                        require(requestId.length in 16..128 && message.getString("nonce").matches(Regex("[A-Za-z0-9_-]{16,128}")))
                                        val deadline = message.getLong("deadlineAt")
                                        require(deadline <= System.currentTimeMillis() + 120000) { "INVALID_COMMAND_DEADLINE" }
                                        val duplicate = synchronized(seen) {
                                            val now = System.currentTimeMillis()
                                            seen.entries.removeAll { entry -> entry.value < now }
                                            if (seen.containsKey(requestId)) true else {
                                                check(seen.size < 512) { "TOO_MANY_COMMANDS" }
                                                seen[requestId] = deadline; false
                                            }
                                        }
                                        if (duplicate) continue
                                        val ctx = DeviceDebugContext(message) { live.get() && alive() && epoch == currentEpoch }
                                        try {
                                            commands.execute {
                                                var response = try {
                                                    ctx.check()
                                                    val data = execute(ctx)
                                                    JSONObject().put("ok", data.optBoolean("ok", true)).put("data", data).also {
                                                        if (!data.optBoolean("ok", true)) it.put("error", data.optString("code", "COMMAND_FAILED"))
                                                    }
                                                }
                                                catch (_: CancellationException) { JSONObject().put("ok", false).put("error", "DEBUG_COMMAND_EXPIRED") }
                                                catch (error: Exception) { JSONObject().put("ok", false).put("error", (error.message ?: "COMMAND_FAILED").take(300)) }
                                                val metadata = JSONObject(response.toString())
                                                metadata.optJSONObject("data")?.remove("artifacts")
                                                if (metadata.toString().toByteArray(Charsets.UTF_8).size > 256 * 1024)
                                                    response = JSONObject().put("ok", false).put("error", "DEBUG_METADATA_TOO_LARGE")
                                                try {
                                                    ctx.check()
                                                    val result = JSONObject(response.toString()).put("action", "control_result").put("deviceId", deviceId)
                                                        .put("connectionEpoch", currentEpoch).put("requestId", requestId).put("nonce", message.getString("nonce"))
                                                    if (result.toString().toByteArray(Charsets.UTF_8).size < 48 * 1024) connection.send(result.toString())
                                                    else client.uploadDeviceDebug(device, requestId, currentEpoch, message.getString("nonce"), message.getString("uploadToken"), response, ctx.guard())
                                                    connection.send(stateMessage(currentEpoch).toString())
                                                } catch (_: Exception) { /* A disconnected result never replays the action. */ }
                                            }
                                        } catch (_: java.util.concurrent.RejectedExecutionException) {
                                            connection.send(JSONObject().put("action", "control_result").put("deviceId", deviceId)
                                                .put("connectionEpoch", currentEpoch).put("requestId", requestId).put("nonce", message.getString("nonce"))
                                                .put("ok", false).put("error", "DEVICE_COMMAND_QUEUE_FULL").toString())
                                        }
                                    }
                                    else -> error("INVALID_CONTROL_MESSAGE")
                                }
                            }
                        } finally { ticker.interrupt() }
                    }
                } catch (_: Exception) {
                    // Presence owns authentication. A wire failure never performs an extra account login.
                } finally {
                    epoch = ""; status(false); DeviceOperationArbiter.disconnect()
                    wire?.close(); wire = null; commands.queue.clear()
                    reset()
                }
                if (live.get() && alive()) try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }
    }
    override fun close() { live.set(false); epoch = ""; DeviceOperationArbiter.disconnect(); wire?.close(); worker?.interrupt(); commands.shutdownNow() }
}
