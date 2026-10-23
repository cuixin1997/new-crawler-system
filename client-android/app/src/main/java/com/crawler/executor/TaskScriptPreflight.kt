package com.crawler.executor

import org.json.JSONObject
import java.util.concurrent.CancellationException

/** One discovery page: bad packages do not consume task rounds or repeatedly initialize per candidate. */
internal class TaskScriptPreflight(
    private val active: () -> Boolean,
    private val loadAndPrepare: (String) -> JSONObject,
) {
    private val results = mutableMapOf<String, Result<JSONObject>>()

    /** A completed claim may have run for minutes; require a new server decision for the next task. */
    fun afterClaim() { results.entries.removeAll { it.value.isSuccess } }

    fun prepare(business: String): JSONObject {
        checkActive()
        val result = results[business] ?: try {
            val prepared = loadAndPrepare(business)
            checkActive()
            Result.success(JSONObject(prepared.toString()))
        } catch (failure: InterruptedException) {
            throw failure
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Result.failure(failure)
        }.also { results[business] = it }
        checkActive()
        // Pin the initialized metadata for this run; another candidate cannot mutate it.
        return JSONObject(result.getOrThrow().toString())
    }

    private fun checkActive() {
        if (!active() || Thread.currentThread().isInterrupted) throw CancellationException("脚本准备已取消，未认领任务")
    }
}
