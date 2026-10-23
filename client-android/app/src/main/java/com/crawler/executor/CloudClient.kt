package com.crawler.executor

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URI
import java.net.URLEncoder
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A task-bound transport guard; never contains session credentials or caller-controlled identity. */
class TaskCallGuard(private val active: () -> Boolean, private val deadlineNanos: Long,
                    private val deadlineProvider: () -> Long = { deadlineNanos }) {
    fun isActive(): Boolean = active() && !Thread.currentThread().isInterrupted && System.nanoTime() - deadlineProvider() < 0
    fun check() {
        if (!isActive()) throw CancellationException("任务已取消或超时，停止云端调用")
    }
    fun remainingMillis(): Int {
        check()
        return ((deadlineProvider() - System.nanoTime()) / 1_000_000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }
}

class CloudApiException(val code: Int, message: String) : IllegalStateException(message)

/** URL stays in the POST body. Validation errors deliberately omit its possibly sensitive query. */
internal fun validateTaskSourceUrl(value: String) {
    require(value.length <= 4096) { "source_url 不能超过 4096 字" }
    if (value.isEmpty()) return
    require(value.none { Character.isISOControl(it) || Character.isWhitespace(it) }) {
        "source_url 不能包含空白或控制字符"
    }
    val uri = try { URI(value) } catch (_: Exception) {
        throw IllegalArgumentException("source_url 必须是有效 HTTP(S) URL")
    }
    require(uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()
        && uri.rawUserInfo == null && (uri.port == -1 || uri.port in 1..65535)) {
        "source_url 必须是无登录凭据的有效 HTTP(S) URL"
    }
}

/** 云端 API 封装：?s=类名.方法 形式，{ret,data,msg} 解包；HttpURLConnection + org.json，零第三方依赖 */
class CloudClient(private val baseUrl: String) {

    companion object {
        private const val MAX_TASK_RESPONSE_BYTES = 4 * 1024 * 1024
        // Packages allow 4 MiB of raw text; JSON escaping can expand each byte up to six times.
        private const val MAX_SCRIPT_RESPONSE_BYTES = 32 * 1024 * 1024
        private const val MAX_TASK_REQUEST_BYTES = 2 * 1024 * 1024
        private const val MAX_UPLOAD_DATA_BYTES = 20 * 1024 * 1024
        private const val MAX_UPLOAD_REQUEST_BYTES = 64 * 1024 * 1024
        private val taskCancellation = Executors.newScheduledThreadPool(1) { runnable ->
            Thread(runnable, "task-http-cancellation").apply { isDaemon = true }
        }
    }

    @Volatile var token: String = ""
        private set

    /** 清掉 token（出错重连时触发重新登录） */
    @Synchronized fun resetToken(expected: String = token) {
        if (token == expected) token = ""
    }

    private fun call(service: String, params: Map<String, String> = emptyMap(), post: Boolean = false,
                     withSession: Boolean = true): JSONObject {
        val qs = StringBuilder("s=").append(URLEncoder.encode(service, "UTF-8"))
        var body: ByteArray? = null
        if (post) {
            body = params.entries.joinToString("&") {
                "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
            }.toByteArray(Charsets.UTF_8)
        } else {
            for ((k, v) in params) {
                qs.append("&")
                    .append(URLEncoder.encode(k, "UTF-8"))
                    .append("=")
                    .append(URLEncoder.encode(v, "UTF-8"))
            }
        }
        val conn = URL("$baseUrl/?$qs").openConnection() as HttpURLConnection
        val sessionToken = if (withSession) token else ""
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.requestMethod = if (post) "POST" else "GET"
            conn.instanceFollowRedirects = false
            if (sessionToken.isNotEmpty()) conn.setRequestProperty("token", sessionToken)
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                conn.outputStream.use { it.write(body) }
            }
            val httpStatus = conn.responseCode
            if (httpStatus !in 200..299) throw CloudApiException(httpStatus, "平台 API HTTP $httpStatus")
            val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val j = JSONObject(text)
            if (j.optInt("ret") != 200) {
                if (withSession && j.optInt("ret") == 401) resetToken(sessionToken)
                throw CloudApiException(j.optInt("ret"), j.optString("msg", "接口调用失败"))
            }
            return j
        } finally {
            conn.disconnect()
        }
    }

    /** Match URLEncoder exactly without retaining the complete, potentially three-times-larger form. */
    private fun formParts(params: Map<String, String>, guard: TaskCallGuard, emit: (ByteArray) -> Unit) {
        fun encoded(value: String) {
            var start = 0
            while (start < value.length) {
                guard.check()
                var end = minOf(start + 4096, value.length)
                if (end < value.length && Character.isHighSurrogate(value[end - 1])
                    && Character.isLowSurrogate(value[end])) end--
                emit(URLEncoder.encode(value.substring(start, end), "UTF-8").toByteArray(Charsets.US_ASCII))
                start = end
            }
        }
        var first = true
        for ((key, value) in params) {
            guard.check()
            if (!first) emit(byteArrayOf(38))
            first = false
            encoded(key)
            emit(byteArrayOf(61))
            encoded(value)
        }
    }

    /** Task-only RPC. Writes are issued once: an interrupted response never proves the server did not commit. */
    private fun callGuarded(service: String, params: Map<String, String>, guard: TaskCallGuard,
                            post: Boolean = false): JSONObject {
        guard.check()
        val upload = post && service == "Task.UploadData"
        val responseLimit = if (service == "Script.Pull") MAX_SCRIPT_RESPONSE_BYTES else MAX_TASK_RESPONSE_BYTES
        val requestLimit = if (upload) MAX_UPLOAD_REQUEST_BYTES else if (service == "DeviceDebug.Upload") 6 * 1024 * 1024 else MAX_TASK_REQUEST_BYTES
        val queryBody = if (post) null else ByteArrayOutputStream()
        var requestBytes = 0
        formParts(params, guard) { part ->
            require(part.size <= requestLimit - requestBytes) {
                if (upload) "上传请求编码后超过 64 MiB 传输预算（业务 JSON 上限为 20 MiB）"
                else "任务 API 请求超过 2 MiB"
            }
            requestBytes += part.size
            queryBody?.write(part)
        }
        guard.check()
        val query = "s=" + URLEncoder.encode(service, "UTF-8") +
            if (queryBody != null && queryBody.size() > 0) "&" + queryBody.toString("UTF-8") else ""
        val connection = URL("$baseUrl/?$query").openConnection() as HttpURLConnection
        val sessionToken = token
        val watcher = taskCancellation.scheduleWithFixedDelay({
            if (!guard.isActive()) runCatching { connection.disconnect() }
        }, 100, 100, TimeUnit.MILLISECONDS)
        try {
            connection.connectTimeout = minOf(10_000, guard.remainingMillis())
            connection.readTimeout = minOf(30_000, guard.remainingMillis())
            connection.requestMethod = if (post) "POST" else "GET"
            connection.instanceFollowRedirects = false // Never send the session header to a redirect target.
            if (sessionToken.isNotEmpty()) connection.setRequestProperty("token", sessionToken)
            if (post) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(requestBytes)
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                guard.check()
                connection.outputStream.use { stream ->
                    formParts(params, guard) { part ->
                        var offset = 0
                        while (offset < part.size) {
                            guard.check()
                            val count = minOf(8192, part.size - offset)
                            stream.write(part, offset, count)
                            offset += count
                        }
                    }
                }
            }
            guard.check()
            val status = connection.responseCode
            if (status !in 200..299) throw CloudApiException(status, "任务 API HTTP $status")
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    guard.check()
                    connection.readTimeout = minOf(30_000, guard.remainingMillis())
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(output.size() + count <= responseLimit) {
                        if (service == "Script.Pull") "脚本 API 响应超过 32 MiB" else "任务 API 响应超过 4 MiB"
                    }
                    output.write(buffer, 0, count)
                }
            }
            guard.check()
            val json = JSONObject(output.toString("UTF-8"))
            if (json.optInt("ret") != 200)
                throw CloudApiException(json.optInt("ret"), json.optString("msg", "任务 API 调用失败"))
            guard.check()
            return json.getJSONObject("data")
        } catch (failure: Exception) {
            if (failure is CloudApiException && failure.code == 401) resetToken(sessionToken)
            guard.check() // Translate a disconnect caused by cancellation into a lifecycle error.
            throw failure
        } finally {
            watcher.cancel(false)
            connection.disconnect()
        }
    }

    fun queryTasks(bizCode: String, level: Int, status: String, afterId: Long, limit: Int,
                   guard: TaskCallGuard): JSONObject = callGuarded("Task.QueryByBiz", mapOf(
        "bizCode" to bizCode, "level" to level.toString(), "status" to status,
        "afterId" to afterId.toString(), "limit" to limit.toString(),
    ), guard)

    fun createDetail(sourceTaskId: Long, runCount: Long, device: String, detailId: String,
                     parentTaskId: Long, bizCode: String, name: String, paramsJson: String,
                     sourceWord: String, guard: TaskCallGuard): JSONObject = callGuarded("Task.CreateDetail", mapOf(
        "sourceTaskId" to sourceTaskId.toString(), "runCount" to runCount.toString(), "device" to device,
        "detailId" to detailId, "parentTaskId" to parentTaskId.toString(), "bizCode" to bizCode,
        "name" to name, "params" to paramsJson, "sourceWord" to sourceWord,
    ), guard, post = true)

    fun uploadData(taskId: Long, runCount: Long, device: String, resourceId: String,
                   recordKey: String, dataJson: String, sourceWord: String,
                   guard: TaskCallGuard, sourceUrl: String = ""): JSONObject {
        guard.check()
        validateTaskSourceUrl(sourceUrl)
        require(dataJson.toByteArray(Charsets.UTF_8).size <= MAX_UPLOAD_DATA_BYTES) { "上传 JSON 超过 20 MiB" }
        return callGuarded("Task.UploadData", mapOf(
            "taskId" to taskId.toString(), "runCount" to runCount.toString(), "device" to device,
            "resourceId" to resourceId, "recordKey" to recordKey, "data" to dataJson, "sourceWord" to sourceWord,
            "sourceUrl" to sourceUrl,
        ), guard, post = true)
    }

    fun runtimeConfig(taskId: Long, guard: TaskCallGuard): JSONObject =
        callGuarded("Task.RuntimeConfig", mapOf("taskId" to taskId.toString()), guard)

    fun notifyTask(taskId: Long, runCount: Long, device: String, event: String,
                   targetApp: String, account: String, guard: TaskCallGuard): JSONObject =
        callGuarded("Task.NotifyEvent", mapOf("taskId" to taskId.toString(), "runCount" to runCount.toString(),
            "device" to device, "event" to event, "targetApp" to targetApp, "account" to account), guard, post = true)

    fun login(username: String, password: String, guard: TaskCallGuard? = null): String {
        synchronized(this) {
        if (token.isNotEmpty()) return token
        val params = mapOf("username" to username, "password" to password)
        val data = if (guard == null) call("Auth.Login", params, post = true).getJSONObject("data")
            else callGuarded("Auth.Login", params, guard, post = true)
        guard?.check()
        token = data.getString("token")
        return token
        }
    }

    fun deviceControlInfo(device: String, guard: TaskCallGuard): JSONObject =
        callGuarded("DeviceDebug.ConnectInfo", mapOf("device" to device), guard)

    fun uploadDeviceDebug(device: String, requestId: String, epoch: String, nonce: String,
                          uploadToken: String, result: JSONObject, guard: TaskCallGuard): JSONObject {
        val encoded = result.toString()
        require(encoded.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024) { "DEBUG_RESULT_TOO_LARGE" }
        return callGuarded("DeviceDebug.Upload", mapOf("device" to device, "requestId" to requestId,
            "connectionEpoch" to epoch, "nonce" to nonce, "uploadToken" to uploadToken, "result" to encoded), guard, post = true)
    }

    /** Validates credentials without replacing the account's active executor session. */
    fun checkCredentials(username: String, password: String): JSONObject =
        call("Auth.CheckCredentials", mapOf("username" to username, "password" to password), post = true, withSession = false)
            .getJSONObject("data")

    /** 按编号认领任务：claimed=true 时 data.task 为完整任务 */
    fun pull(taskId: Long, device: String, guard: TaskCallGuard? = null): JSONObject {
        val params = mapOf("taskId" to taskId.toString(), "device" to device)
        return if (guard == null) call("Task.Pull", params).getJSONObject("data")
            else callGuarded("Task.Pull", params, guard)
    }

    // 递归遍历需要看到已完成的一级父节点，否则其二级待办会永远不可达。
    // Process each page before requesting the next one; do not accumulate all child params on the phone.
    // An empty page can still have hasMore=true (permission filtering); always follow nextCursor.
    fun childrenPage(parentTaskId: Long, afterId: Long = 0, limit: Int = 100): JSONObject =
        call("Task.ChildrenPage", mapOf(
            "parentTaskId" to parentTaskId.toString(),
            "includeAncestors" to "1",
            "afterId" to afterId.toString(),
            "limit" to limit.toString(),
        )).getJSONObject("data")

    fun deviceSync(device: String, afterAt: Long = 0, afterId: Long = 0,
                   guard: TaskCallGuard? = null): JSONObject {
        val params = mapOf("device" to device, "afterAt" to afterAt.toString(), "afterId" to afterId.toString())
        return if (guard == null) call("Task.DeviceSync", params).getJSONObject("data")
            else callGuarded("Task.DeviceSync", params, guard)
    }

    fun deviceHeartbeat(device: String, guard: TaskCallGuard): JSONObject =
        callGuarded("Task.DeviceHeartbeat", mapOf("device" to device), guard)

    fun reportApps(device: String, apps: String, guard: TaskCallGuard): JSONObject =
        callGuarded("Device.ReportApps", mapOf("device" to device, "apps" to apps), guard, post = true)

    /** 父任务执行期间申报下级任务；服务端会校验级别、设备归属与数量上限。 */
    fun spawn(parentTaskId: Long, device: String, name: String, bizCode: String,
              paramsJson: String, intervalSeconds: Long, runCount: Long): Long {
        val result = call(
            "Task.Spawn",
            mapOf(
                "parentTaskId" to parentTaskId.toString(),
                "runCount" to runCount.toString(),
                "device" to device,
                "name" to name,
                "bizCode" to bizCode,
                "params" to paramsJson,
                "intervalSeconds" to intervalSeconds.toString(),
            ),
            post = true,
        ).getJSONObject("data")
        val id = result.optLong("taskId")
        check(id > 0) { result.optString("message", "派生子任务被拒绝") }
        return id
    }

    fun report(taskId: Long, status: String, message: String, device: String, runCount: Long) {
        call(
            "Task.Report",
            mapOf("taskId" to taskId.toString(), "status" to status, "message" to message, "device" to device, "runCount" to runCount.toString()),
            post = true,
        )
    }

    fun addLog(taskId: Long, lines: List<String>, device: String, runCount: Long, guard: TaskCallGuard? = null) {
        val arr = JSONArray()
        lines.forEach { arr.put(it) }
        val params = mapOf("taskId" to taskId.toString(), "lines" to arr.toString(), "device" to device, "runCount" to runCount.toString())
        if (guard == null) call("Task.AddLog", params, post = true)
        else callGuarded("Task.AddLog", params, guard, post = true)
    }

    /** 比对版本拉脚本包：updated=true 时 data.script 含全量文件与能力声明 */
    fun scriptPull(bizCode: String, version: Int, scriptId: Long, guard: TaskCallGuard? = null): JSONObject {
        val params = mapOf(
            "bizCode" to bizCode,
            "version" to version.toString(),
            "scriptId" to scriptId.toString(),
        )
        return if (guard == null) call("Script.Pull", params).getJSONObject("data")
            else callGuarded("Script.Pull", params, guard)
    }
}
