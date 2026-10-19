package com.crawler.executor

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Socket
import java.nio.file.Files

private var checks = 0
private fun verify(value: Boolean, message: String) { check(value) { message }; checks++ }
private fun declaration(app: String, path: String, host: String = "") = JSONObject()
    .put("package", app).put("rules", JSONArray().put(JSONObject().put("host", host).put("path", path).put("maxBodyBytes", 4096)))

private fun post(json: JSONObject): String {
    Socket("127.0.0.1", HookReceiver.PORT).use { socket ->
        socket.soTimeout = 5000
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

private fun mirror(app: String, path: String, id: String) = JSONObject().put("type", "req").put("app", app)
    .put("pid", 42).put("process", app).put("id", id).put("request", JSONObject().put("url", "https://api.example.com$path"))
    .put("response", JSONObject().put("body", "中文镜像"))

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
