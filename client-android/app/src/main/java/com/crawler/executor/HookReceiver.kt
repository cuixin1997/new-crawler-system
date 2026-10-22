package com.crawler.executor

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Semaphore
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * HOOK 数据通道：:xposed 伴生模块（注入目标 App）把 OkHttp 请求/响应镜像 POST 到本回环服务，
 * 这里收流进环形缓冲，脚本经 BaseTask.hook（HookBridge）按过滤条件消费。
 *
 * 镜像 JSON 结构：
 * {"type":"req","app":"com.target","ts":ms,
 *  "request":{"method":"GET","url":"...","headers":{...},"body":"..."},
 *  "response":{"status":200,"message":"OK","headers":{...},"body":"..."}}
 */
object HookReceiver {

    const val PORT = 9517
    private const val BACKLOG = 50
    // A raw 20 MiB JSON response is escaped again inside the mirror envelope.
    private const val MAX_BODY = 64 * 1024 * 1024
    private const val MAX_HEADERS = 16_384
    private const val MAX_BUFFER = 500
    private const val MAX_BUFFER_BYTES = 96 * 1024 * 1024
    private const val MAX_INCOMING_BYTES = 96L * 1024 * 1024
    private const val MAX_CONNECTIONS = 16

    private data class Mirror(val json: JSONObject, val bytes: Int)
    private val buffer = ArrayDeque<Mirror>()
    private val connectionSlots = Semaphore(MAX_CONNECTIONS)
    private var bufferedBytes = 0
    private val seenIds = linkedSetOf<String>()
    private val dropped = AtomicLong()
    private val droppedByApp = mutableMapOf<String, Long>()
    private val incomingBytes = AtomicLong()

    @Volatile
    var started = false
        private set

    @Volatile
    var lastPingAt = 0L
        private set

    @Volatile
    /** 已收到过流量的目标应用包名（状态页展示用） */
    var lastApp = ""
        private set

    private var server: ServerSocket? = null

    @Synchronized
    fun start() {
        if (started) return
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), BACKLOG)
            }
        } catch (e: Exception) {
            android.util.Log.e("CxHook", "HOOK 通道启动失败", e)
            ExecutorState.log("HOOK 通道启动失败：${e.message}（端口被占？）")
            return
        }
        server = ss
        started = true
        lastPingAt = 0L
        lastApp = ""
        android.util.Log.i("CxHook", "HOOK 通道监听 127.0.0.1:$PORT")
        ExecutorState.log("HOOK 数据通道已就绪：127.0.0.1:$PORT（等待伴生模块镜像流量）")
        thread(name = "hook-receiver", isDaemon = true) {
            try {
                while (!ss.isClosed) {
                    // Snapshot before blocking: a stop during accept must not let an
                    // already queued request acquire the post-stop generation.
                    val connectionGeneration = HookRegistry.connectionGeneration()
                    val socket = try { ss.accept() } catch (_: Exception) { break }
                    handle(socket, connectionGeneration)
                }
            } finally {
                synchronized(this) {
                    if (server === ss) {
                        server = null
                        started = false
                    }
                }
                runCatching { ss.close() }
            }
        }
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        started = false
    }

    private fun handle(socket: Socket, connectionGeneration: Long) {
        if (!connectionSlots.tryAcquire()) {
            runCatching { socket.close() }
            return
        }
        thread(name = "hook-conn", isDaemon = true) {
            var reservedBytes = 0
            try {
                socket.use { s ->
                    s.soTimeout = 5000
                    val input = s.getInputStream()
                    val headers = ByteArray(MAX_HEADERS)
                    var headerSize = 0
                    // HTTP Content-Length counts bytes, including multibyte UTF-8 characters.
                    while (headerSize < headers.size) {
                        val byte = input.read()
                        if (byte < 0) return@use
                        headers[headerSize++] = byte.toByte()
                        if (headerSize >= 4 && headers[headerSize - 4] == 13.toByte()
                            && headers[headerSize - 3] == 10.toByte()
                            && headers[headerSize - 2] == 13.toByte()
                            && headers[headerSize - 1] == 10.toByte()
                        ) break
                    }
                    if (headerSize >= headers.size && !(headers[headerSize - 4] == 13.toByte()
                        && headers[headerSize - 3] == 10.toByte()
                        && headers[headerSize - 2] == 13.toByte()
                        && headers[headerSize - 1] == 10.toByte())) return@use
                    val headerText = String(headers, 0, headerSize, Charsets.ISO_8859_1)
                    val lines = headerText.split("\r\n")
                    if (!lines.first().startsWith("POST /hook HTTP/")) return@use
                    val lengths = lines.drop(1).filter { it.startsWith("Content-Length:", ignoreCase = true) }
                    if (lengths.size != 1) return@use
                    val contentLength = lengths.first().substringAfter(':').trim().toIntOrNull() ?: return@use
                    if (contentLength !in 1..MAX_BODY) return@use
                    if (!reserveIncoming(contentLength)) return@use
                    reservedBytes = contentLength
                    val body = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(body, read, contentLength - read)
                        if (n <= 0) return@use
                        read += n
                    }
                    val json = JSONObject(String(body, Charsets.UTF_8))
                    val response: String
                    if (json.optString("type") == "sync") {
                        HookRegistry.acknowledge(json, connectionGeneration)
                        RequestLimiter.noteMeter(json)
                        lastPingAt = System.currentTimeMillis()
                        response = HookRegistry.responseFor(json.optString("app")).toString()
                    } else if (json.optString("type") == "request_count") {
                        val accepted = RequestLimiter.onRequest(json.optString("app"), json.optString("id"),
                            json.optString("binding"), json.optLong("ts"))
                        response = JSONObject().put("accepted", accepted).toString()
                    } else if (json.optString("type") == "request_loss") {
                        val accepted = RequestLimiter.onLoss(json.optString("app"), json.optString("id"),
                            json.optString("binding"), json.optLong("ts"))
                        response = JSONObject().put("accepted", accepted).toString()
                    } else if (json.optString("type") == "ping") {
                        lastPingAt = System.currentTimeMillis()
                        response = "ok"
                    } else {
                        val app = json.optString("app")
                        val request = json.optJSONObject("request")
                        if (request != null && HookRegistry.accepts(app, request.optString("url"))) {
                            lastApp = app
                            val id = json.optString("id").take(128)
                            val key = "$app:${json.optString("process")}:${json.optLong("pid")}:$id"
                            synchronized(buffer) {
                                if (id.isEmpty() || seenIds.add(key)) {
                                    buffer.addLast(Mirror(json, contentLength))
                                    bufferedBytes += contentLength
                                    while (seenIds.size > 2048) seenIds.remove(seenIds.first())
                                    while (buffer.size > MAX_BUFFER || bufferedBytes > MAX_BUFFER_BYTES) {
                                        val removed = buffer.removeFirst()
                                        bufferedBytes -= removed.bytes
                                        dropped.incrementAndGet()
                                        val removedApp = removed.json.optString("app")
                                        droppedByApp[removedApp] = (droppedByApp[removedApp] ?: 0L) + 1L
                                    }
                                }
                            }
                        }
                        response = "ok"
                    }
                    val responseBytes = response.toByteArray(Charsets.UTF_8)
                    s.getOutputStream().use {
                        it.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                            + "Content-Length: ${responseBytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                        it.write(responseBytes)
                    }
                }
            } catch (_: Exception) {
                // 模块侧连接中断等：忽略
            } finally {
                if (reservedBytes != 0) incomingBytes.addAndGet(-reservedBytes.toLong())
                connectionSlots.release()
            }
        }
    }

    private fun reserveIncoming(size: Int): Boolean {
        if (size !in 1..MAX_BODY) return false
        while (true) {
            val current = incomingBytes.get()
            if (current + size > MAX_INCOMING_BYTES) return false
            if (incomingBytes.compareAndSet(current, current + size)) return true
        }
    }

    // ---------------- 给 HookBridge 的缓冲操作（均在锁内） ----------------

    /** 取走最早一条匹配的镜像（host/path 为包含匹配，空串=不限）；无匹配返回 null */
    fun take(host: String, path: String, app: String? = null): JSONObject? {
        synchronized(buffer) {
            val it = buffer.iterator()
            while (it.hasNext()) {
                val item = it.next()
                if (app != null && item.json.optString("app") != app) continue
                val url = item.json.optJSONObject("request")?.optString("url") ?: continue
                if ((host.isEmpty() || url.contains(host, ignoreCase = true))
                    && (path.isEmpty() || url.contains(path, ignoreCase = true))
                ) {
                    it.remove()
                    bufferedBytes -= item.bytes
                    return item.json
                }
            }
            return null
        }
    }

    /** 只看不清（最新一条匹配） */
    fun peekLatest(host: String, path: String, app: String? = null): JSONObject? {
        synchronized(buffer) {
            for (item in buffer.reversed()) {
                if (app != null && item.json.optString("app") != app) continue
                val url = item.json.optJSONObject("request")?.optString("url") ?: continue
                if ((host.isEmpty() || url.contains(host, ignoreCase = true))
                    && (path.isEmpty() || url.contains(path, ignoreCase = true))
                ) return item.json
            }
            return null
        }
    }

    fun clearBuffer(app: String? = null) {
        synchronized(buffer) {
            val iterator = buffer.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (app == null || item.json.optString("app") == app) {
                    iterator.remove()
                    bufferedBytes -= item.bytes
                }
            }
        }
    }

    fun bufferedCount(app: String? = null): Int = synchronized(buffer) {
        if (app == null) buffer.size else buffer.count { it.json.optString("app") == app }
    }
    fun droppedCount(app: String? = null): Long = synchronized(buffer) {
        if (app == null) dropped.get() else droppedByApp[app] ?: 0L
    }
}

/**
 * HOOK 能力对象：脚本经 BaseTask.hook 使用（snake_case，直接被 Python 调用）。
 *
 * 示例：
 *   data = json.loads(self.hook.wait("api.xxx.com", "/login", 20))
 *   req, resp = data["request"], data["response"]
 */
class HookBridge @JvmOverloads constructor(
    private val targetApp: String? = null,
    private val active: () -> Boolean = { true },
) {

    /** Confirms the target process acknowledged the current rule revision, not merely a listening socket. */
    @JvmOverloads
    fun await_ready(timeout_seconds: Int = 15): Boolean {
        val deadline = System.nanoTime() + timeout_seconds.coerceIn(0, 60) * 1_000_000_000L
        while (true) {
            requireActive()
            if (HookReceiver.started && (targetApp == null || HookRegistry.ready(targetApp))) return true
            if (System.nanoTime() >= deadline) break
            pause(deadline)
        }
        error("目标 APP 尚未确认 HOOK 注入或初始化规则：${targetApp ?: "接收通道"}；请检查伴生模块版本、Vector 作用域并重启目标 APP")
    }

    /** 阻塞等待一条匹配的镜像流量（消费掉），返回 JSON 串；超时抛错 */
    @JvmOverloads
    fun wait(host: String = "", path: String = "", timeout_seconds: Int = 15): String {
        return poll(host, path, timeout_seconds) ?: throw IllegalStateException(
            "等待镜像流量超时（${timeout_seconds}s，host=$host path=$path）：确认目标 App 已装伴生模块并产生了该请求")
    }

    /** Normal timeout is not an error. A zero timeout attempts one non-blocking read. */
    @JvmOverloads
    fun poll(host: String = "", path: String = "", timeout_seconds: Int = 3): String? {
        val deadline = System.nanoTime() + timeout_seconds.coerceIn(0, 3600) * 1_000_000_000L
        while (true) {
            requireActive()
            val hit = if (targetApp == null || HookRegistry.ready(targetApp)) HookReceiver.take(host, path, targetApp) else null
            if (hit != null) {
                requireActive()
                return hit.toString()
            }
            if (System.nanoTime() >= deadline) return null
            pause(deadline)
        }
    }

    /** 看最新一条匹配镜像（不消费），无则返回 null */
    @JvmOverloads
    fun latest(host: String = "", path: String = ""): String? {
        requireActive()
        return HookReceiver.peekLatest(host, path, targetApp)?.toString()
    }

    /** 清空缓冲（任务开始时调用可避免拿到上个任务的旧流量） */
    fun clear() {
        requireActive()
        HookReceiver.clearBuffer(targetApp)
    }

    /** 通道状态：started/缓冲条数/最近活跃目标应用 */
    fun stats(): String {
        requireActive()
        return JSONObject().apply {
        put("started", HookReceiver.started)
        put("buffered", HookReceiver.bufferedCount(targetApp))
        put("lastApp", HookReceiver.lastApp)
        put("lastPingAt", HookReceiver.lastPingAt)
        put("targetApp", targetApp ?: JSONObject.NULL)
        put("targetReady", targetApp?.let { HookRegistry.ready(it) } ?: false)
        put("targets", HookRegistry.stats())
        put("dropped", HookReceiver.droppedCount(targetApp))
        }.toString()
    }

    private fun requireActive() {
        if (!active() || Thread.currentThread().isInterrupted) throw CancellationException("任务已停止或超时，不能继续使用 HOOK 能力")
    }

    private fun pause(deadline: Long) {
        requireActive()
        try {
            Thread.sleep(((deadline - System.nanoTime()) / 1_000_000L).coerceIn(1L, 100L))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("HOOK 等待已中断")
        }
    }
}
