package com.crawler.executor

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Config(val serverUrl: String = "https://one.example", val username: String = "worker",
                  val deviceName: String = "") {
    companion object { fun load(prefs: SharedPreferences): Config = prefs.config }
}

object ExecutorState {
    val messages = mutableListOf<String>()
    fun log(message: String) { messages.add(message) }
}

object RequestLimiter {
    fun counterConfig(app: String) = JSONObject().put("enabled", false)
}

/** Models the Python JSON result boundary; this does not execute or validate Python. */
object PyRunner {
    val calls = linkedMapOf<String, Int>()
    fun isBusy(): Boolean = false
    fun initializeScript(scriptDir: File, purgeRoot: File, biz: String): JSONObject {
        calls[biz] = (calls[biz] ?: 0) + 1
        check(scriptDir.canonicalPath.startsWith(purgeRoot.canonicalPath + File.separator))
        if (!File(scriptDir, "init.py").isFile) return JSONObject().put("ok", true).put("hook", JSONObject.NULL)
        return JSONObject(File(scriptDir, "init-result.json").readText(Charsets.UTF_8))
    }
}

class CloudApiException(val code: Int, message: String) : IllegalStateException(message)
class TaskCallGuard

/** Mirrors the server's identity/version decision; never performs network access. */
class CloudClient {
    data class Pull(val biz: String, val version: Int, val scriptId: Long)
    var bootstrapFailure: Exception? = null
    var bootstrapCalls = 0
    val publications = linkedMapOf<String, JSONObject>()
    val pullFailures = linkedMapOf<String, Exception>()
    val pulls = mutableListOf<Pull>()

    fun deviceSync(device: String, afterAt: Long = 0, afterId: Long = 0): JSONObject {
        bootstrapCalls++
        bootstrapFailure?.let { throw it }
        return JSONObject().put("bizCodes", JSONArray(publications.keys.toList())).put("taskIds", JSONArray())
    }

    fun scriptPull(biz: String, version: Int, scriptId: Long, guard: TaskCallGuard? = null): JSONObject {
        pulls.add(Pull(biz, version, scriptId))
        pullFailures[biz]?.let { throw it }
        val script = publications[biz] ?: throw CloudApiException(400, "script missing")
        return if (script.getInt("version") == version && script.getLong("id") == scriptId) {
            JSONObject().put("updated", false).put("version", version).put("scriptId", scriptId)
                .put("entry", script.getString("entry")).put("language", script.getString("language"))
                .put("capabilities", script.getJSONArray("capabilities"))
        } else JSONObject().put("updated", true).put("script", JSONObject(script.toString()))
    }
}
