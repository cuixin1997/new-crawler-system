package com.crawler.executor

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Cache-first application startup; polling this never claims a task. */
object ScriptBootstrap {
    private val initialized = linkedMapOf<String, JSONObject>()
    private var active = linkedSetOf<String>()
    private var scope = ""
    private var manifest: File? = null
    private var restored = false
    private var lastRefresh = 0L

    /** Called on the task loop after an authoritative device/login rejection, never on heartbeat threads. */
    fun revoke(context: Context, cfg: Config) {
        val newScope = HookRegistry.scopeOf(cfg)
        if (restored && scope == newScope && active.isEmpty()) return
        scope = newScope
        active.clear()
        manifest = File(context.filesDir, "script-startup.json")
        restored = true
        lastRefresh = 0L
        HookRegistry.retain(emptySet())
        saveManifest()
    }

    fun restore(context: Context, cfg: Config, store: ScriptStore) {
        val newScope = HookRegistry.scopeOf(cfg)
        if (restored && newScope == scope) return
        scope = newScope
        active.clear()
        lastRefresh = 0
        manifest = File(context.filesDir, "script-startup.json")
        val saved = manifest?.takeIf { it.isFile && it.length() < 32 * 1024 }
            ?.let { runCatching { JSONObject(it.readText(Charsets.UTF_8)) }.getOrNull() }
        if (saved?.optString("scope") == scope) {
            val list = saved.optJSONArray("bizCodes") ?: JSONArray()
            for (i in 0 until minOf(list.length(), 128)) active.add(list.getString(i))
        }
        HookRegistry.retain(active)
        for (biz in active) {
            if (PyRunner.isBusy()) break
            runCatching { prepare(store, biz) }.onFailure {
                HookRegistry.disable(biz)
                ExecutorState.log("脚本 $biz 本地初始化失败：${it.message?.take(250)}")
            }
        }
        restored = true
        ExecutorState.log("已恢复 ${active.size} 个脚本的启动配置；${HookRegistry.summary()}")
    }

    fun refresh(client: CloudClient, cfg: Config, store: ScriptStore,
                afterAt: Long = 0, afterId: Long = 0): JSONObject {
        val now = System.nanoTime()
        // Synchronize bindings on every poll; only package version checks are throttled.
        val sync = try {
            client.deviceSync(cfg.deviceName.ifBlank { cfg.username }, afterAt, afterId)
        } catch (e: CloudApiException) {
            // Explicit authorization/deletion errors are not offline operation.
            if (e.code in setOf(400, 403, 404)) {
                active.clear()
                HookRegistry.retain(emptySet())
                saveManifest()
            }
            throw e
        }
        val all = sync.getJSONArray("bizCodes")
        val next = linkedSetOf<String>()
        for (i in 0 until all.length()) next.add(all.getString(i))
        val changed = next != active
        active = next
        HookRegistry.retain(active)
        saveManifest()
        if (!changed && lastRefresh != 0L && now - lastRefresh < 60_000_000_000L) return sync
        for (biz in active.toList()) {
            if (PyRunner.isBusy()) break
            var pulled = false
            try {
                pull(client, store, biz)
                pulled = true
                prepare(store, biz)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                // A reachable server rejecting a disabled/missing package must not leave old rules active.
                if (e is CloudApiException && e.code == 401) throw e
                if ((e is CloudApiException && e.code in setOf(400, 403, 404)) || pulled) {
                    HookRegistry.disable(biz)
                    if (e is CloudApiException) active.remove(biz)
                    saveManifest()
                }
                ExecutorState.log("脚本 $biz 启动更新失败：${e.message?.take(250)}")
            }
        }
        lastRefresh = now
        return sync
    }

    fun pull(client: CloudClient, store: ScriptStore, biz: String, guard: TaskCallGuard? = null): JSONObject? {
        val response = client.scriptPull(biz, store.versionOf(biz), store.scriptIdOf(biz), guard)
        if (response.optBoolean("updated")) store.save(biz, response.getJSONObject("script"))
        else store.refreshMeta(biz, response)
        return store.meta(biz)
    }

    fun prepare(store: ScriptStore, biz: String) {
        try {
            preparePackage(store, biz)
        } catch (e: Exception) {
            HookRegistry.disable(biz)
            throw e
        }
    }

    /** Always obtain an authoritative package decision before claiming a task; never fall back to stale meta. */
    fun prepareForTask(client: CloudClient, store: ScriptStore, biz: String, guard: TaskCallGuard? = null): JSONObject {
        val meta = try {
            pull(client, store, biz, guard) ?: error("业务 $biz 没有可用的脚本包")
        } catch (failure: CloudApiException) {
            if (failure.code in setOf(400, 403, 404)) {
                HookRegistry.disable(biz)
                active.remove(biz)
                saveManifest()
            }
            throw failure
        }
        prepare(store, biz)
        return JSONObject(meta.toString())
    }

    private fun preparePackage(store: ScriptStore, biz: String) {
        val meta = store.meta(biz) ?: error("脚本包不存在：$biz")
        check(meta.optString("language", "python") == "python") { "暂不支持该脚本语言" }
        val key = "$scope:$biz:${meta.optLong("id")}:${meta.optInt("version")}:${meta.optString("sha256")}:${meta.optJSONArray("capabilities")}"
        val result = initialized[key] ?: PyRunner.initializeScript(store.scriptDir(biz), store.rootDir(), biz).also {
            check(it.optBoolean("ok")) { "init.py 初始化失败：${it.optString("error")}" }
        }
        val hook = result.optJSONObject("hook")
        val caps = meta.optJSONArray("capabilities") ?: JSONArray()
        check(hook == null || (0 until caps.length()).any { caps.optString(it) == "hook" }) {
            "init.py 声明了 HOOK，脚本包 capabilities 必须勾选 hook"
        }
        HookRegistry.set(biz, hook)
        if (key !in initialized) {
            initialized[key] = result
            while (initialized.size > 128) initialized.remove(initialized.keys.first())
            ExecutorState.log("脚本已初始化：$biz v${meta.optInt("version")}${if (hook != null) " · URL 规则已恢复" else ""}")
        }
        if (active.add(biz)) saveManifest()
    }

    private fun saveManifest() {
        val target = manifest ?: return
        val atomic = AtomicFile(target)
        val output = atomic.startWrite()
        try {
            output.write(JSONObject().put("scope", scope).put("bizCodes", JSONArray(active.toList()))
                .toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }
}
