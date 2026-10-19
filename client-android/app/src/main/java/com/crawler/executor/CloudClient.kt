package com.crawler.executor

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class CloudApiException(val code: Int, message: String) : IllegalStateException(message)

/** 云端 API 封装：?s=类名.方法 形式，{ret,data,msg} 解包；HttpURLConnection + org.json，零第三方依赖 */
class CloudClient(private val baseUrl: String) {

    var token: String = ""
        private set

    /** 清掉 token（出错重连时触发重新登录） */
    fun resetToken() {
        token = ""
    }

    private fun call(service: String, params: Map<String, String> = emptyMap(), post: Boolean = false): JSONObject {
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
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.requestMethod = if (post) "POST" else "GET"
            if (token.isNotEmpty()) conn.setRequestProperty("token", token)
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                conn.outputStream.use { it.write(body) }
            }
            val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val j = JSONObject(text)
            if (j.optInt("ret") != 200) throw CloudApiException(j.optInt("ret"), j.optString("msg", "接口调用失败"))
            return j
        } finally {
            conn.disconnect()
        }
    }

    fun login(username: String, password: String): String {
        val data = call("Auth.Login", mapOf("username" to username, "password" to password), post = true)
            .getJSONObject("data")
        token = data.getString("token")
        return token
    }

    /** 按编号认领任务：claimed=true 时 data.task 为完整任务 */
    fun pull(taskId: Long, device: String): JSONObject =
        call("Task.Pull", mapOf("taskId" to taskId.toString(), "device" to device)).getJSONObject("data")

    // 递归遍历需要看到已完成的一级父节点，否则其二级待办会永远不可达。
    fun children(parentTaskId: Long): JSONArray =
        call("Task.Children", mapOf(
            "parentTaskId" to parentTaskId.toString(),
            "includeAncestors" to "1",
        )).getJSONArray("data")

    fun bootstrap(taskIds: String): JSONArray =
        call("Task.Bootstrap", mapOf("taskIds" to taskIds)).getJSONObject("data").getJSONArray("bizCodes")

    /** 父任务执行期间申报下级任务；服务端会校验级别、设备归属与数量上限。 */
    fun spawn(parentTaskId: Long, device: String, name: String, bizCode: String,
              paramsJson: String, intervalSeconds: Long): Long {
        val result = call(
            "Task.Spawn",
            mapOf(
                "parentTaskId" to parentTaskId.toString(),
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

    fun report(taskId: Long, status: String, message: String, device: String) {
        call(
            "Task.Report",
            mapOf("taskId" to taskId.toString(), "status" to status, "message" to message, "device" to device),
            post = true,
        )
    }

    fun addLog(taskId: Long, lines: List<String>, device: String) {
        val arr = JSONArray()
        lines.forEach { arr.put(it) }
        call(
            "Task.AddLog",
            mapOf("taskId" to taskId.toString(), "lines" to arr.toString(), "device" to device),
            post = true,
        )
    }

    /** 比对版本拉脚本包：updated=true 时 data.script 含全量文件与能力声明 */
    fun scriptPull(bizCode: String, version: Int, scriptId: Long): JSONObject =
        call("Script.Pull", mapOf(
            "bizCode" to bizCode,
            "version" to version.toString(),
            "scriptId" to scriptId.toString(),
        )).getJSONObject("data")
}
