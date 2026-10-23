package com.crawler.executor

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** A backend-valid raw 4 MiB text package exceeds 4 MiB once encoded as JSON. */
object ScriptResponseBudgetRegression {
    private var checks = 0
    private fun verify(value: Boolean, description: String) { check(value) { description }; checks++ }
    private fun guard() = TaskCallGuard({ true }, System.nanoTime() + TimeUnit.SECONDS.toNanos(20))
    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    @JvmStatic fun main(args: Array<String>) {
        val contents = "x\n".repeat(256 * 1024) // 512 KiB per file, exactly the backend file limit.
        val files = JSONArray()
        val fingerprints = mutableListOf<String>()
        repeat(8) { index ->
            val path = if (index == 0) "app.py" else "data$index.txt"
            files.put(JSONObject().put("path", path).put("content", contents))
            fingerprints.add("$path:${sha256(contents.toByteArray(Charsets.UTF_8))}\n")
        }
        val script = JSONObject().put("id", 12).put("version", 3).put("entry", "app.py")
            .put("language", "python").put("files", files).put("capabilities", JSONArray())
            .put("sha256", sha256(fingerprints.sorted().joinToString("").toByteArray(Charsets.UTF_8)))
        val data = JSONObject().put("updated", true).put("script", script)
        val response = JSONObject().put("ret", 200).put("data", data).put("msg", "").toString().toByteArray(Charsets.UTF_8)
        verify(contents.toByteArray(Charsets.UTF_8).size == 512 * 1024 && files.length() == 8, "fixture respects file count and per-file raw size")
        verify(contents.toByteArray(Charsets.UTF_8).size * files.length() == 4 * 1024 * 1024, "fixture respects raw package 4 MiB total")
        verify(response.size > 4 * 1024 * 1024 && response.size < 32 * 1024 * 1024, "valid package expands past old response cap")

        val mode = AtomicReference("valid")
        val service = AtomicReference("")
        val executor = Executors.newCachedThreadPool { Thread(it, "script-budget-fixture").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/") { exchange ->
            service.set(exchange.requestURI.rawQuery.orEmpty().substringBefore('&'))
            try {
                if (mode.get() == "valid") {
                    exchange.sendResponseHeaders(200, response.size.toLong())
                    exchange.responseBody.use { it.write(response) }
                } else {
                    val cap = if (mode.get() == "script-too-large") 32 * 1024 * 1024 else 4 * 1024 * 1024
                    val prefix = "{\"ret\":200,\"data\":{\"padding\":\"".toByteArray()
                    val suffix = "\"},\"msg\":\"\"}".toByteArray()
                    val padding = cap + 1 - prefix.size - suffix.size
                    exchange.sendResponseHeaders(200, (cap + 1).toLong())
                    exchange.responseBody.use { out ->
                        out.write(prefix)
                        val chunk = ByteArray(64 * 1024) { 'x'.code.toByte() }
                        var left = padding
                        while (left > 0) { val count = minOf(left, chunk.size); out.write(chunk, 0, count); left -= count }
                        out.write(suffix)
                    }
                }
            } catch (_: Exception) { /* Oversize clients disconnect before the fixture finishes writing. */ }
            finally { exchange.close() }
        }
        server.start()
        try {
            val client = CloudClient("http://127.0.0.1:${server.address.port}")
            val pulled = client.scriptPull("fixture", 0, 0, guard())
            verify(pulled.getBoolean("updated"), "guarded Script.Pull accepts a backend-valid escaped package")
            verify(pulled.getJSONObject("script").getJSONArray("files").length() == 8, "full package file list retained")
            verify(pulled.getJSONObject("script").getJSONArray("files").getJSONObject(7).getString("content") == contents, "large file content remains lossless")
            verify(service.get() == "s=Script.Pull", "script-specific budget selected by service")

            mode.set("script-too-large")
            val scriptError = runCatching { client.scriptPull("fixture", 0, 0, guard()) }.exceptionOrNull()
            verify(scriptError is IllegalStateException && scriptError.message?.contains("32 MiB") == true, "Script.Pull rejects 32 MiB plus one byte")

            mode.set("task-too-large")
            val taskError = runCatching { client.queryTasks("fixture", 0, "", 0, 10, guard()) }.exceptionOrNull()
            verify(taskError is IllegalStateException && taskError.message?.contains("4 MiB") == true, "ordinary task responses retain 4 MiB cap")
            verify(service.get() == "s=Task.QueryByBiz", "ordinary task cannot receive script budget")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
        println("PASS: $checks guarded script response expansion and bounded task/script budget checks")
    }
}
