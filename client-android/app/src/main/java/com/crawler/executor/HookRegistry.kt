package com.crawler.executor

import org.json.JSONArray
import org.json.JSONObject
import android.util.AtomicFile
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/** Published script declarations and process acknowledgements, independent of task instances. */
object HookRegistry {
    private val declarations = linkedMapOf<String, JSONObject>()
    private val knownApps = linkedSetOf<String>()
    private val owners = linkedMapOf<String, String>()
    private data class ProcessState(val app: String, val version: String, val seen: Long, val dropped: Long)
    private val processes = linkedMapOf<String, ProcessState>()
    private var generation = 0L
    private var minimumConnectionGeneration = 0L
    private val invalidationBarriers = linkedMapOf<String, Long>()
    private var file: File? = null
    private var scope = ""
    private val packageName = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")

    fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    fun scopeOf(cfg: Config): String = digest(listOf("cloud-business-bindings-v1", cfg.serverUrl,
        cfg.username, cfg.deviceName.ifBlank { cfg.username }).joinToString("\n"))

    @Synchronized
    fun open(directory: File, newScope: String) {
        if (file != null && scope == newScope) return
        file = File(directory, "hook-rules.json")
        scope = newScope
        declarations.clear()
        knownApps.clear()
        owners.clear()
        processes.clear()
        // Never reset the generation: an in-flight connection from the previous scope
        // must not restore process state after an account/configuration switch.
        minimumConnectionGeneration = ++generation
        invalidationBarriers.clear()
        runCatching {
            val saved = file!!.takeIf { it.isFile && it.length() <= 2 * 1024 * 1024 } ?: return@runCatching
            val json = AtomicFile(saved).openRead().use { JSONObject(it.readBytes().toString(Charsets.UTF_8)) }
            val apps = json.optJSONArray("knownApps") ?: JSONArray()
            for (i in 0 until minOf(apps.length(), 128)) {
                val app = apps.getString(i)
                if (packageName.matches(app)) knownApps.add(app)
            }
            if (json.optString("scope") == scope) {
                val savedOwners = json.optJSONObject("owners") ?: JSONObject()
                for (biz in savedOwners.keys()) {
                    val app = savedOwners.optString(biz)
                    if (packageName.matches(app)) owners[biz] = app
                }
                val all = json.optJSONObject("declarations") ?: JSONObject()
                for (biz in all.keys()) {
                    declarations[biz] = normalize(all.getJSONObject(biz))
                    owners[biz] = declarations.getValue(biz).getString("package")
                }
            }
        }.onFailure { declarations.clear() }
        persist()
    }

    /** Validate before replacing the last working declaration. null explicitly returns a script to legacy mode. */
    @Synchronized
    fun set(biz: String, hook: JSONObject?) {
        val value = hook?.let { normalize(it) }
        val previous = declarations[biz]
        val previousOwner = owners[biz]
        if (value == null) {
            declarations.remove(biz)
            owners.remove(biz)
            if (previousOwner != null && declarations.values.none { it.getString("package") == previousOwner }) {
                knownApps.remove(previousOwner)
            }
        } else {
            declarations[biz] = value
            owners[biz] = value.getString("package")
            knownApps.add(value.getString("package"))
        }
        try {
            if (value != null) require(responseFor(value.getString("package")).toString()
                    .toByteArray(Charsets.UTF_8).size <= 256 * 1024) { "HOOK 规则响应超过 256 KiB" }
            persist()
        } catch (e: Exception) {
            if (previous == null) declarations.remove(biz) else declarations[biz] = previous
            if (previousOwner == null) owners.remove(biz) else owners[biz] = previousOwner
            throw e
        }
    }

    /** Unlike a valid legacy package, a rejected/disabled package must stop producing traffic. */
    @Synchronized
    fun disable(biz: String) {
        declarations.remove(biz)
        owners[biz]?.let { knownApps.add(it) }
        persist()
    }

    @Synchronized
    fun retain(bizCodes: Set<String>) {
        declarations.keys.retainAll(bizCodes)
        persist()
    }

    @Synchronized
    fun targetFor(biz: String): String? = declarations[biz]?.getString("package")

    private fun normalize(source: JSONObject): JSONObject {
        val app = source.getString("package")
        require(packageName.matches(app) && app.length <= 200) { "init.py HOOK.package 必须是有效包名" }
        val input = source.getJSONArray("rules")
        require(input.length() <= 256) { "单个脚本最多声明 256 条 HOOK 规则" }
        val rules = JSONArray()
        for (i in 0 until input.length()) {
            val rule = input.getJSONObject(i)
            val host = rule.optString("host", "").trim().lowercase(Locale.ROOT)
            val path = rule.getString("path")
            val rawMax = if (rule.has("maxBodyBytes")) rule.get("maxBodyBytes") else 2 * 1024 * 1024
            require(rawMax is Number && rawMax.toDouble().isFinite() && rawMax.toDouble() == rawMax.toLong().toDouble()) {
                "HOOK maxBodyBytes 必须是整数"
            }
            val max = rawMax.toLong()
            require(host.length <= 253 && (host.isEmpty() || Regex("[a-z0-9.:-]+").matches(host))) {
                "HOOK host 应填写主机名，不能包含协议或路径"
            }
            require(path.startsWith("/") && path.length <= 1024 && path.none { it.isWhitespace() || it == '?' || it == '#' }) {
                "HOOK path 必须是以 / 开头的精确 URL 路径"
            }
            require(max in 1..20L * 1024 * 1024) { "HOOK maxBodyBytes 必须在 1~20971520 之间" }
            rules.put(JSONObject().put("host", host).put("path", path).put("maxBodyBytes", max))
        }
        return JSONObject().put("package", app).put("rules", rules)
    }

    @Synchronized
    fun responseFor(app: String): JSONObject {
        if (app !in knownApps) return JSONObject().put("version", "legacy").put("rules", JSONObject.NULL)
            .put("counter", RequestLimiter.counterConfig(app))
        val merged = sortedMapOf<String, JSONObject>()
        for (declaration in declarations.values) {
            if (declaration.getString("package") != app) continue
            val rules = declaration.getJSONArray("rules")
            for (i in 0 until rules.length()) {
                val rule = rules.getJSONObject(i)
                val key = rule.getString("host") + "\n" + rule.getString("path")
                if (rule.getLong("maxBodyBytes") > (merged[key]?.getLong("maxBodyBytes") ?: 0)) merged[key] = rule
            }
        }
        require(merged.size <= 256) { "同一目标 APP 合并后的 HOOK 规则超过 256 条" }
        val rules = JSONArray()
        for (rule in merged.values) rules.put(rule)
        return JSONObject().put("version", digest(rules.toString())).put("rules", rules)
            .put("counter", RequestLimiter.counterConfig(app))
    }

    @Synchronized
    fun connectionGeneration(): Long = generation

    @JvmOverloads
    @Synchronized
    fun acknowledge(message: JSONObject, connectionGeneration: Long = generation) {
        val app = message.optString("app")
        val pid = message.optLong("pid")
        val process = message.optString("process")
        if (!packageName.matches(app) || pid <= 0 || process.length > 256 || !message.optBoolean("mounted")) return
        if (connectionGeneration < minimumConnectionGeneration
            || connectionGeneration < (invalidationBarriers[app] ?: 0L)) return
        val key = "$app:$pid:$process"
        processes.remove(key)
        processes[key] = ProcessState(app, message.optString("ruleVersion"), System.nanoTime(),
            message.optLong("dropped").coerceAtLeast(0))
        while (processes.size > 128) processes.remove(processes.keys.first())
    }

    @Synchronized
    fun ready(app: String): Boolean {
        val expected = responseFor(app).getString("version")
        val now = System.nanoTime()
        return processes.values.any { it.app == app && it.version == expected && now - it.seen < 15_000_000_000L }
    }

    /** A stopped process cannot prove that its replacement has mounted the current rules. */
    @Synchronized
    fun invalidateProcessState(app: String) {
        processes.entries.removeAll { it.value.app == app }
        invalidationBarriers.remove(app)
        invalidationBarriers[app] = ++generation
        while (invalidationBarriers.size > 128) {
            // Bound history. Extreme churn conservatively rejects older connections
            // for every package; new connections still capture the current generation.
            val oldest = invalidationBarriers.entries.first()
            minimumConnectionGeneration = maxOf(minimumConnectionGeneration, oldest.value)
            invalidationBarriers.remove(oldest.key)
        }
    }

    @Synchronized
    fun accepts(app: String, url: String): Boolean {
        val rules = responseFor(app).optJSONArray("rules") ?: return true
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        for (i in 0 until rules.length()) {
            val rule = rules.getJSONObject(i)
            if (rule.getString("path") == uri.rawPath && (rule.getString("host").isEmpty()
                    || rule.getString("host").equals(uri.host, ignoreCase = true))) return true
        }
        return false
    }

    @Synchronized
    fun summary(): String {
        val apps = declarations.values.map { it.getString("package") }.distinct()
        if (apps.isEmpty()) return "尚无脚本声明监听规则"
        val ready = apps.count { ready(it) }
        return "${declarations.size} 个脚本已初始化 · $ready/${apps.size} 个目标已确认规则"
    }

    @Synchronized
    fun stats(): JSONArray = JSONArray().apply {
        for (app in declarations.values.map { it.getString("package") }.distinct()) {
            put(JSONObject().put("app", app).put("ready", ready(app))
                .put("rules", responseFor(app).getJSONArray("rules").length())
                .put("dropped", processes.values.filter { it.app == app }.sumOf { it.dropped }))
        }
    }

    private fun persist() {
        val target = file ?: return
        val all = JSONObject()
        for ((biz, hook) in declarations) all.put(biz, hook)
        val json = JSONObject().put("scope", scope).put("knownApps", JSONArray(knownApps.toList()))
            .put("owners", JSONObject(owners.toMap())).put("declarations", all)
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 2 * 1024 * 1024) { "HOOK 初始化缓存超过 2 MiB" }
        val atomic = AtomicFile(target)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }
}
