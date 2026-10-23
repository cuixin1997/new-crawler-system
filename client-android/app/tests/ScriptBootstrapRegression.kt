package com.crawler.executor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

private const val BIZ = "sample"
private const val APP = "com.example.target"
private var checks = 0

private fun verify(value: Boolean, message: String) { check(value) { message }; checks++ }

private fun hook(path: String = "/v1") = JSONObject().put("package", APP).put("rules", JSONArray()
    .put(JSONObject().put("host", "api.example.com").put("path", path).put("maxBodyBytes", 4096)))

private fun published(version: Int = 1, declaration: JSONObject? = hook(), init: Boolean = true,
                      result: JSONObject? = null, caps: Boolean = true, marker: String = "original"): JSONObject {
    val contents = linkedMapOf("app.py" to "# $marker\nTaskClass = object\n")
    if (init) {
        contents["init.py"] = "# startup declaration\n"
        contents["init-result.json"] = (result ?: JSONObject().put("ok", true)
            .put("hook", declaration ?: JSONObject.NULL)).toString()
    }
    val manifest = contents.entries.sortedBy { it.key }.joinToString("") {
        "${it.key}:${HookRegistry.digest(it.value)}\n"
    }
    return JSONObject().put("id", 7).put("version", version).put("entry", "app.py")
        .put("language", "python").put("name", BIZ).put("sha256", HookRegistry.digest(manifest))
        .put("capabilities", if (caps) JSONArray().put("hook") else JSONArray())
        .put("files", JSONArray().apply {
            for ((path, content) in contents) put(JSONObject().put("path", path).put("content", content))
        })
}

private data class Fixture(val context: Context, val cfg: Config, val store: ScriptStore, val client: CloudClient)

private fun fixture(directory: File, cfg: Config = Config(), script: JSONObject = published()): Fixture {
    directory.mkdirs()
    val context = Context(directory, cfg)
    val store = ScriptStore(context)
    HookRegistry.open(directory, HookRegistry.scopeOf(cfg))
    ScriptBootstrap.restore(context, cfg, store)
    val client = CloudClient().apply { publications[BIZ] = script }
    return Fixture(context, cfg, store, client)
}

private fun refresh(f: Fixture) {
    ScriptBootstrap::class.java.getDeclaredField("lastRefresh").apply {
        isAccessible = true
        setLong(null, 0L)
    }
    ScriptBootstrap.refresh(f.client, f.cfg, f.store)
}

private fun subscribed(directory: File) = JSONObject(File(directory, "script-startup.json").readText())
    .getJSONArray("bizCodes").let { list -> (0 until list.length()).map { list.getString(it) } }

private fun accepts(path: String = "/v1") = HookRegistry.accepts(APP, "https://api.example.com$path")

private fun stopped(directory: File) {
    verify(HookRegistry.targetFor(BIZ) == null, "rejected package must not expose an active target")
    verify(!accepts(), "rejected package must disable old target traffic, not enter legacy mode")
    verify(BIZ !in subscribed(directory), "rejected package must be removed from persisted startup manifest")
}

private fun expectFailure(action: () -> Unit) {
    try { action(); error("expected authoritative failure") }
    catch (error: CloudApiException) { checks++ }
    catch (error: IOException) { checks++ }
}

fun main(args: Array<String>) {
    val directory = File(args[0])
    when (val scenario = args[1]) {
        "preflight" -> {
            val f = fixture(directory)
            var rounds = 0
            fun page() = TaskScriptPreflight({ true }) { ScriptBootstrap.prepareForTask(f.client, f.store, it) }
            fun claim(preflight: TaskScriptPreflight) { preflight.prepare(BIZ); rounds++ }
            val first = page()
            val initial = first.prepare(BIZ)
            initial.put("version", 999)
            verify(first.prepare(BIZ).getInt("version") == 1, "caller cannot mutate pinned initialized metadata")
            verify(f.client.pulls.size == 1 && PyRunner.calls[BIZ] == 1, "one initialization per business per discovery page")
            first.afterClaim()
            first.prepare(BIZ)
            verify(f.client.pulls.size == 2 && PyRunner.calls[BIZ] == 1, "after a claimed run the next candidate rechecks the server without rerunning unchanged init")
            f.client.publications[BIZ] = published(2, result = JSONObject().put("ok", false).put("error", "broken init"))
            val broken = page()
            repeat(2) {
                verify(runCatching { claim(broken) }.isFailure, "bad initialization blocks claim")
            }
            verify(rounds == 0, "failed initialization consumes no task round")
            verify(PyRunner.calls[BIZ] == 2, "same failed business is not initialized for each candidate")
            verify(HookRegistry.targetFor(BIZ) == null, "failed initialization disables its hook rules")
            f.client.pullFailures[BIZ] = CloudApiException(400, "disabled")
            val disabled = page()
            val before = f.client.pulls.size
            repeat(2) { verify(runCatching { claim(disabled) }.isFailure, "cached disabled package cannot be claimed") }
            verify(f.client.pulls.size == before + 1 && rounds == 0, "authoritative rejection cached only within page, never falls back")
            stopped(directory)
            f.client.pullFailures.clear()
            f.client.publications[BIZ] = published(3)
            claim(page())
            verify(rounds == 1 && PyRunner.calls[BIZ] == 3, "next discovery recovers after fixed publication")
            var live = true
            val cancelled = TaskScriptPreflight({ live }) { live = false; JSONObject().put("version", 3) }
            verify(runCatching { cancelled.prepare(BIZ) }.exceptionOrNull() is java.util.concurrent.CancellationException,
                "stop during preparation prevents claim")
            val healthy = TaskScriptPreflight({ true }) { if (it == "bad") error("bad package") else JSONObject().put("version", 1) }
            verify(runCatching { healthy.prepare("bad") }.isFailure, "bad business reports its own failure")
            verify(healthy.prepare("other").getInt("version") == 1, "other businesses still prepare after one failure")
            val loads = mutableMapOf<String, Int>()
            val acrossBusinesses = TaskScriptPreflight({ true }) {
                loads[it] = (loads[it] ?: 0) + 1
                if (it == "broken") error("broken init")
                JSONObject().put("version", loads[it])
            }
            acrossBusinesses.prepare("a"); acrossBusinesses.prepare("b")
            runCatching { acrossBusinesses.prepare("broken") }
            acrossBusinesses.afterClaim()
            verify(acrossBusinesses.prepare("a").getInt("version") == 2 && acrossBusinesses.prepare("b").getInt("version") == 2,
                "any actual task invalidates all successful preflights before later claims")
            runCatching { acrossBusinesses.prepare("broken") }
            verify(loads["broken"] == 1, "failed packages remain isolated for this discovery page")
            var failures = 0
            val retryCancel = TaskScriptPreflight({ true }) {
                failures++
                if (failures == 1) throw InterruptedException("stopped")
                JSONObject().put("version", 1)
            }
            verify(runCatching { retryCancel.prepare(BIZ) }.exceptionOrNull() is InterruptedException,
                "interruption propagates without wrapping or caching")
            verify(retryCancel.prepare(BIZ).getInt("version") == 1, "cancelled preparation was not memoized")
        }
        "lifecycle" -> {
            val f = fixture(directory)
            refresh(f)
            verify(PyRunner.calls[BIZ] == 1, "first published version initializes once")
            refresh(f)
            ScriptBootstrap.prepare(f.store, BIZ)
            verify(PyRunner.calls[BIZ] == 1, "same version refresh/task preparation does not reinitialize")
            verify(f.client.pulls.last().version == 1 && f.client.pulls.last().scriptId == 7L,
                "same source sends cached version and identity")
            f.client.publications[BIZ] = published(2, hook("/v2"))
            refresh(f)
            verify(PyRunner.calls[BIZ] == 2, "new published version initializes again")
            verify(accepts("/v2") && !accepts("/v1"), "version update replaces URL rules")
            f.client.publications[BIZ] = published()
            refresh(f)
            verify(PyRunner.calls[BIZ] == 2, "already-initialized immutable version runs only once after rollback")
            verify(accepts() && !accepts("/v2"), "rollback restores that version's declaration")
        }
        "scope" -> {
            val first = fixture(directory)
            refresh(first)
            val server = fixture(directory, Config(serverUrl = "https://two.example"),
                published(declaration = hook("/server"), marker = "server-two"))
            verify(server.store.meta(BIZ) == null, "another server cannot read previous cache metadata")
            refresh(server)
            verify(server.client.pulls.single().version == 0 && server.client.pulls.single().scriptId == 0L,
                "same id/version on another server forces full package pull")
            verify(File(server.store.scriptDir(BIZ), "app.py").readText().contains("server-two"),
                "another server executes its own package contents")
            verify(accepts("/server") && !accepts(), "another server has its own URL declaration")
            val account = fixture(directory, Config(serverUrl = "https://two.example", username = "different"),
                published(declaration = hook("/account"), marker = "account-two"))
            verify(account.store.meta(BIZ) == null, "another account cannot restore previous account metadata")
            refresh(account)
            verify(account.client.pulls.single().version == 0 && account.client.pulls.single().scriptId == 0L,
                "same id/version on another account forces full package pull")
            verify(accepts("/account") && !accepts("/server"), "another account has its own rules")
            val device = fixture(directory, Config(deviceName = "another-phone"))
            verify(!accepts("/account"), "another device cannot restore previous device binding rules")
            refresh(device)
            verify(accepts(), "another device restores its own cloud binding after synchronization")
        }
        "binding-poll" -> {
            val f = fixture(directory)
            refresh(f)
            val pulls = f.client.pulls.size
            ScriptBootstrap.refresh(f.client, f.cfg, f.store)
            verify(f.client.pulls.size == pulls, "unchanged bindings do not recheck package on every poll")
            f.client.publications.clear()
            val result = ScriptBootstrap.refresh(f.client, f.cfg, f.store)
            verify(result.getJSONArray("bizCodes").length() == 0, "empty cloud bindings are authoritative")
            stopped(directory)
            f.client.publications[BIZ] = published()
            ScriptBootstrap.refresh(f.client, f.cfg, f.store)
            verify(accepts(), "new cloud binding restores initialization without restarting the executor")
        }
        "cache-seed" -> {
            val f = fixture(directory)
            refresh(f)
            verify(subscribed(directory) == listOf(BIZ), "successful initialization persists startup subscription")
            verify(f.store.meta(BIZ) != null, "verified package metadata persisted")
        }
        "cache-restore" -> {
            val f = fixture(directory)
            verify(f.client.bootstrapCalls == 0 && f.client.pulls.isEmpty(), "cold restore does not require network")
            verify(PyRunner.calls[BIZ] == 1, "cold process initializes the cached version once")
            verify(HookRegistry.targetFor(BIZ) == APP && accepts(), "cold restore activates cached rules")
            verify(!HookRegistry.ready(APP), "restored rules alone never claim target-process injection")
        }
        "disabled" -> {
            val f = fixture(directory)
            refresh(f)
            f.client.pullFailures[BIZ] = CloudApiException(400, "script disabled")
            refresh(f)
            stopped(directory)
            verify(f.store.meta(BIZ) != null, "disabled scenario retains files to test resurrection protection")
        }
        "revoked" -> {
            val f = fixture(directory)
            refresh(f)
            f.client.bootstrapFailure = CloudApiException(403, "task execution permission revoked")
            expectFailure { refresh(f) }
            stopped(directory)
        }
        "device-rejected" -> {
            val f = fixture(directory)
            refresh(f)
            ScriptBootstrap.revoke(f.context, f.cfg)
            ScriptBootstrap.revoke(f.context, f.cfg)
            stopped(directory)
        }
        "disabled-restore", "revoked-restore", "device-rejected-restore" -> {
            val f = fixture(directory)
            verify(PyRunner.calls.isEmpty(), "cold process must not initialize revoked/disabled cached package")
            verify(f.client.bootstrapCalls == 0 && f.client.pulls.isEmpty(), "rejection tombstone is enforced offline")
            stopped(directory)
        }
        "temporary" -> {
            val f = fixture(directory)
            refresh(f)
            for (failure in listOf(IOException("offline"), CloudApiException(500, "temporary server failure"),
                CloudApiException(401, "session expired"))) {
                f.client.bootstrapFailure = failure
                expectFailure { refresh(f) }
                verify(HookRegistry.targetFor(BIZ) == APP && accepts(), "bootstrap temporary failure preserves listening rules")
                verify(subscribed(directory) == listOf(BIZ), "bootstrap temporary failure preserves startup cache")
            }
            f.client.bootstrapFailure = null
            for (failure in listOf(IOException("offline"), CloudApiException(500, "database temporarily unavailable"))) {
                f.client.pullFailures[BIZ] = failure
                refresh(f)
                verify(HookRegistry.targetFor(BIZ) == APP && accepts(), "package temporary failure preserves listening rules")
                verify(subscribed(directory) == listOf(BIZ), "package temporary failure preserves startup cache")
            }
            f.client.pullFailures[BIZ] = CloudApiException(401, "session expired")
            expectFailure { refresh(f) }
            verify(accepts() && BIZ in subscribed(directory), "package session expiration preserves cache for relogin")
            verify(PyRunner.calls[BIZ] == 1, "temporary failures do not rerun initialization")
        }
        "init-failure" -> {
            val f = fixture(directory)
            refresh(f)
            f.client.publications[BIZ] = published(2, hook("invalid-path"))
            refresh(f)
            verify(HookRegistry.targetFor(BIZ) == null && !accepts(), "invalid new declaration disables old rules")
            f.client.publications[BIZ] = published(3, result = JSONObject().put("ok", false).put("error", "synthetic init failure"))
            refresh(f)
            verify(HookRegistry.targetFor(BIZ) == null && !accepts(), "failed initialization cannot leave old rules active")
            f.client.publications[BIZ] = published(4, caps = false)
            refresh(f)
            verify(HookRegistry.targetFor(BIZ) == null && !accepts(), "declaration without hook capability is rejected")
            f.client.publications[BIZ] = published(5, hook("/fixed"))
            refresh(f)
            verify(HookRegistry.targetFor(BIZ) == APP && accepts("/fixed"), "later valid version recovers after init failures")
        }
        "legacy" -> {
            val legacy = published(init = false)
            val f = fixture(directory, script = legacy)
            refresh(f)
            verify(HookRegistry.responseFor(APP).isNull("rules"), "old package without init keeps legacy behavior")
            f.client.publications[BIZ] = published(2)
            refresh(f)
            verify(!HookRegistry.responseFor(APP).isNull("rules") && accepts(), "new init upgrades legacy package")
            HookRegistry.disable(BIZ)
            verify(!accepts(), "explicit rejection disables even previously configured targets")
            f.client.publications[BIZ] = legacy
            refresh(f)
            verify(HookRegistry.responseFor(APP).isNull("rules"), "valid no-init rollback restores legacy instead of staying disabled")
            verify(accepts("/legacy-any-path"), "valid legacy rollback restores unrestricted compatibility")
        }
        else -> error("unknown scenario: $scenario")
    }
    println("PASS script bootstrap ${args[1]}: $checks checks")
}
