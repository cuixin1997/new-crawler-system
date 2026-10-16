package com.crawler.executor

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Semaphore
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
    private const val MAX_BODY = 4_000_000
    private const val MAX_HEADERS = 16_384
    private const val MAX_BUFFER = 500
    private const val MAX_BUFFER_BYTES = 16_000_000
    private const val MAX_CONNECTIONS = 16

    private data class Mirror(val json: JSONObject, val bytes: Int)
    private val buffer = ArrayDeque<Mirror>()
    private val connectionSlots = Semaphore(MAX_CONNECTIONS)
    private var bufferedBytes = 0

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
                    val socket = try { ss.accept() } catch (_: Exception) { break }
                    handle(socket)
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

    private fun handle(socket: Socket) {
        if (!connectionSlots.tryAcquire()) {
            runCatching { socket.close() }
            return
        }
        thread(name = "hook-conn", isDaemon = true) {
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
                    val body = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(body, read, contentLength - read)
                        if (n <= 0) return@use
                        read += n
                    }
                    val json = JSONObject(String(body, Charsets.UTF_8))
                    if (json.optString("type") == "ping") {
                        lastPingAt = System.currentTimeMillis()
                    } else {
                        lastApp = json.optString("app", lastApp)
                        synchronized(buffer) {
                            buffer.addLast(Mirror(json, contentLength))
                            bufferedBytes += contentLength
                            while (buffer.size > MAX_BUFFER || bufferedBytes > MAX_BUFFER_BYTES) {
                                bufferedBytes -= buffer.removeFirst().bytes
                            }
                        }
                    }
                    s.getOutputStream().use {
                        it.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                    }
                }
            } catch (_: Exception) {
                // 模块侧连接中断等：忽略
            } finally {
                connectionSlots.release()
            }
        }
    }

    // ---------------- 给 HookBridge 的缓冲操作（均在锁内） ----------------

    /** 取走最早一条匹配的镜像（host/path 为包含匹配，空串=不限）；无匹配返回 null */
    fun take(host: String, path: String): JSONObject? {
        synchronized(buffer) {
            val it = buffer.iterator()
            while (it.hasNext()) {
                val item = it.next()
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
    fun peekLatest(host: String, path: String): JSONObject? {
        synchronized(buffer) {
            for (item in buffer.reversed()) {
                val url = item.json.optJSONObject("request")?.optString("url") ?: continue
                if ((host.isEmpty() || url.contains(host, ignoreCase = true))
                    && (path.isEmpty() || url.contains(path, ignoreCase = true))
                ) return item.json
            }
            return null
        }
    }

    fun clearBuffer() {
        synchronized(buffer) {
            buffer.clear()
            bufferedBytes = 0
        }
    }

    fun bufferedCount(): Int = synchronized(buffer) { buffer.size }
}

/**
 * HOOK 能力对象：脚本经 BaseTask.hook 使用（snake_case，直接被 Python 调用）。
 *
 * 示例：
 *   data = json.loads(self.hook.wait("api.xxx.com", "/login", 20))
 *   req, resp = data["request"], data["response"]
 */
class HookBridge {

    /** 阻塞等待一条匹配的镜像流量（消费掉），返回 JSON 串；超时抛错 */
    @JvmOverloads
    fun wait(host: String = "", path: String = "", timeout_seconds: Int = 15): String {
        val deadline = System.currentTimeMillis() + timeout_seconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            val hit = HookReceiver.take(host, path)
            if (hit != null) return hit.toString()
            Thread.sleep(100)
        }
        throw IllegalStateException(
            "等待镜像流量超时（${timeout_seconds}s，host=$host path=$path）：确认目标 App 已装伴生模块并产生了该请求")
    }

    /** 看最新一条匹配镜像（不消费），无则返回 null */
    @JvmOverloads
    fun latest(host: String = "", path: String = ""): String? =
        HookReceiver.peekLatest(host, path)?.toString()

    /** 清空缓冲（任务开始时调用可避免拿到上个任务的旧流量） */
    fun clear() = HookReceiver.clearBuffer()

    /** 通道状态：started/缓冲条数/最近活跃目标应用 */
    fun stats(): String = JSONObject().apply {
        put("started", HookReceiver.started)
        put("buffered", HookReceiver.bufferedCount())
        put("lastApp", HookReceiver.lastApp)
        put("lastPingAt", HookReceiver.lastPingAt)
    }.toString()
}
