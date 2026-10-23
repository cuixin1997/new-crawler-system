package com.crawler.executor

import org.json.JSONArray
import org.json.JSONObject

/** Discovery hints may only avoid work. They never authorize or claim a task. */
internal object TaskDiscoveryHints {
    data class Snapshot(
        val targetsByTask: Map<Long, String>,
        val targetsByBusiness: Map<String, String>,
        /** null means at least one bound business has an unknown or ambiguous target. */
        val allBoundTargets: Set<String>?,
    )

    private val packageName = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")

    fun parse(sync: JSONObject): Snapshot {
        val bound = linkedSetOf<String>()
        var completeBindings = true
        val codes = sync.optJSONArray("bizCodes")
        if (codes == null || codes.length() == 0) completeBindings = false
        if (codes != null) for (i in 0 until codes.length()) {
            val code = business(codes.opt(i))
            if (code == null || !bound.add(code)) completeBindings = false
        }

        val byBusiness = linkedMapOf<String, String>()
        val seenBusinesses = hashSetOf<String>()
        val invalidBusinesses = hashSetOf<String>()
        val businessHints = sync.optJSONArray("bizTargets")
        if (businessHints != null) for (i in 0 until businessHints.length()) {
            val hint = businessHints.optJSONObject(i) ?: continue
            val code = business(hint.opt("bizCode")) ?: continue
            if (code !in bound) continue
            if (!seenBusinesses.add(code)) {
                byBusiness.remove(code)
                invalidBusinesses.add(code)
                continue
            }
            val app = target(hint.opt("targetApp"))
            if (app != null) byBusiness[code] = app
        }

        val ids = currentIds(sync.optJSONArray("taskIds"))
        val byTask = linkedMapOf<Long, String>()
        val businessByTask = hashMapOf<Long, String>()
        val conflictingBusinesses = hashSetOf<String>()
        val seenTasks = hashSetOf<Long>()
        val invalidTasks = hashSetOf<Long>()
        val taskHints = sync.optJSONArray("taskHints")
        if (taskHints != null && taskHints.length() <= 100) for (i in 0 until taskHints.length()) {
            val hint = taskHints.optJSONObject(i) ?: continue
            val id = positiveId(hint.opt("taskId")) ?: continue
            if (id !in ids) continue
            if (!seenTasks.add(id)) {
                byTask.remove(id)
                invalidTasks.add(id)
                continue
            }
            val code = business(hint.opt("bizCode")) ?: continue
            if (code !in bound) continue
            val app = target(hint.opt("targetApp"))
            if (app == null) {
                byBusiness.remove(code)
                invalidBusinesses.add(code)
                continue
            }
            val businessTarget = byBusiness[code]
            if (businessTarget != null && businessTarget != app) {
                // Separate discovery queries can observe a concurrent business edit.
                // Neither conflicting hint is sufficient to sleep the whole device.
                byBusiness.remove(code)
                invalidBusinesses.add(code)
                conflictingBusinesses.add(code)
                continue
            }
            byTask[id] = app
            businessByTask[id] = code
        }
        invalidTasks.forEach(byTask::remove)
        byTask.keys.removeAll { businessByTask[it] in conflictingBusinesses }
        invalidBusinesses.forEach(byBusiness::remove)
        val allTargets = if (completeBindings && bound.all { it in byBusiness }) byBusiness.values.toSet() else null
        return Snapshot(byTask.toMap(), byBusiness.toMap(), allTargets)
    }

    private fun currentIds(input: JSONArray?): Set<Long> {
        if (input == null || input.length() > 100) return emptySet()
        val ids = linkedSetOf<Long>()
        val duplicated = hashSetOf<Long>()
        for (i in 0 until input.length()) {
            val id = positiveId(input.opt(i)) ?: continue
            if (!ids.add(id)) duplicated.add(id)
        }
        ids.removeAll(duplicated)
        return ids
    }

    private fun positiveId(value: Any?): Long? = when (value) {
        is Int -> value.toLong().takeIf { it > 0 }
        is Long -> value.takeIf { it > 0 }
        else -> null // No strings, fractions, booleans, infinities or truncating coercion.
    }

    private fun business(value: Any?): String? = (value as? String)?.takeIf {
        it.isNotBlank() && it.length <= 64 && it.none { ch -> ch.isISOControl() }
    }

    private fun target(value: Any?): String? = (value as? String)?.takeIf {
        it.length <= 255 && packageName.matches(it)
    }
}
