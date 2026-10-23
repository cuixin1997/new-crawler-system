package com.crawler.executor

import org.json.JSONArray
import org.json.JSONObject

private const val A = "com.example.alpha"
private const val B = "com.example.beta"
private fun row(id: Any, biz: Any = "A", app: Any = A) = JSONObject().put("taskId", id).put("bizCode", biz).put("targetApp", app)
private fun biz(code: Any = "A", app: Any = A) = JSONObject().put("bizCode", code).put("targetApp", app)
private fun base() = JSONObject().put("bizCodes", JSONArray().put("A").put("B"))
    .put("taskIds", JSONArray().put(1L).put(2L))
    .put("bizTargets", JSONArray().put(biz()).put(biz("B", B)))
    .put("taskHints", JSONArray().put(row(1L)).put(row(2L, "B", B)))

fun main() {
    var checks = 0
    fun verify(value: Boolean, message: String) { check(value) { message }; checks++ }
    fun parsed(value: JSONObject) = TaskDiscoveryHints.parse(value)
    val valid = parsed(base())
    verify(valid.targetsByTask == mapOf(1L to A, 2L to B), "only current page task hints parsed")
    verify(valid.targetsByBusiness == mapOf("A" to A, "B" to B), "all binding targets parsed independently of current page")
    verify(valid.allBoundTargets == setOf(A, B), "complete multi-app bindings permit all-target reasoning")
    val old = parsed(base().apply { remove("taskHints"); remove("bizTargets") })
    verify(old.targetsByTask.isEmpty() && old.targetsByBusiness.isEmpty() && old.allBoundTargets == null, "old protocol keeps authoritative lookup fallback")
    val tasksOnly = parsed(base().apply { remove("bizTargets") })
    verify(tasksOnly.targetsByTask.size == 2 && tasksOnly.allBoundTargets == null, "task-only hints cannot prove all bound apps")
    val bindingsOnly = parsed(base().apply { remove("taskHints") })
    verify(bindingsOnly.targetsByTask.isEmpty() && bindingsOnly.allBoundTargets == setOf(A, B), "binding hints do not invent task mapping")
    val pageA = parsed(base().put("taskIds", JSONArray().put(1L)).put("taskHints", JSONArray().put(row(1L))))
    verify(pageA.allBoundTargets == setOf(A, B), "one-app page does not hide another bound app")
    verify(pageA.targetsByTask == mapOf(1L to A), "only the current discovery page can be skipped")
    val pendingB = parsed(base().put("taskHints", JSONArray().put(row(1L))))
    verify(pendingB.targetsByTask[2L] == null && pendingB.allBoundTargets == setOf(A, B), "missing task hint retains per-task fallback")

    for (unknown in listOf("", "not-a-package", "https://example.com", "com.example/alpha", "com..alpha", "com.alpha\n", "a".repeat(256), 7, JSONObject.NULL)) {
        val got = parsed(base().put("bizTargets", JSONArray().put(biz("A", unknown)).put(biz("B", B))))
        verify(got.targetsByBusiness["A"] == null && got.allBoundTargets == null, "unknown business target must not sleep device: $unknown")
        val task = parsed(base().put("taskHints", JSONArray().put(row(1L, "A", unknown)).put(row(2L, "B", B))))
        verify(task.targetsByTask[1L] == null && task.targetsByTask[2L] == B && task.allBoundTargets == null,
            "unknown task target keeps lookup fallback and makes whole-device wait unsafe")
    }
    val empty = parsed(base().put("bizCodes", JSONArray()).put("taskIds", JSONArray()))
    verify(empty.targetsByTask.isEmpty() && empty.targetsByBusiness.isEmpty() && empty.allBoundTargets == null, "empty bindings are unknown rather than all cooling")
    for (invalidCodes in listOf<Any>("A", JSONObject.NULL, JSONArray().put("A").put(7), JSONArray().put("A").put("A"))) {
        val got = parsed(base().put("bizCodes", invalidCodes))
        verify(got.allBoundTargets == null, "bad or duplicate bindings cannot prove complete coverage")
    }
    val duplicateBiz = parsed(base().put("bizTargets", JSONArray().put(biz()).put(biz("A", A)).put(biz("B", B))))
    verify(duplicateBiz.targetsByBusiness == mapOf("B" to B) && duplicateBiz.allBoundTargets == null, "duplicate business target is ambiguous even when values agree")
    val badThenGoodBiz = parsed(base().put("bizTargets", JSONArray().put(biz("A", "")).put(biz()).put(biz("B", B))))
    verify(badThenGoodBiz.targetsByBusiness["A"] == null && badThenGoodBiz.allBoundTargets == null, "later valid duplicate cannot heal an ambiguous business")
    val foreignBiz = parsed(base().put("bizTargets", JSONArray().put(biz()).put(biz("B", B)).put(biz("foreign", "com.foreign.app"))))
    verify(foreignBiz.targetsByBusiness.keys == setOf("A", "B") && foreignBiz.allBoundTargets == setOf(A, B), "foreign business hint cannot expand eligible target set")

    for (id in listOf<Any>(0, -1L, 1.0, 1.5, "1", true, JSONObject.NULL, Long.MAX_VALUE)) {
        val got = parsed(base().put("taskHints", JSONArray().put(row(id))))
        verify(got.targetsByTask.isEmpty(), "non-current/non-integral task ID cannot suppress lookup: $id")
    }
    val maxId = parsed(base().put("taskIds", JSONArray().put(Long.MAX_VALUE)).put("taskHints", JSONArray().put(row(Long.MAX_VALUE))))
    verify(maxId.targetsByTask[Long.MAX_VALUE] == A, "valid positive 64-bit IDs must not truncate to 32-bit")
    val wrongBusiness = parsed(base().put("taskHints", JSONArray().put(row(1L, "foreign", A))))
    verify(wrongBusiness.targetsByTask.isEmpty(), "current task ID with foreign business cannot skip authoritative checks")
    val duplicateId = parsed(base().put("taskHints", JSONArray().put(row(1L)).put(row(1L)).put(row(2L, "B", B))))
    verify(duplicateId.targetsByTask == mapOf(2L to B), "duplicate hints invalidate that task rather than taking first or last")
    val badThenGoodId = parsed(base().put("taskHints", JSONArray().put(row(1L, "A", "")).put(row(1L)).put(row(2L, "B", B))))
    verify(badThenGoodId.targetsByTask == mapOf(2L to B), "valid duplicate cannot heal a malformed first hint")
    val duplicateInput = parsed(base().put("taskIds", JSONArray().put(1L).put(1L).put(2L)))
    verify(duplicateInput.targetsByTask == mapOf(2L to B), "duplicate discovery IDs have no usable hint")
    val malformedHints = parsed(base().put("taskHints", "invalid").put("bizTargets", "invalid"))
    verify(malformedHints.targetsByTask.isEmpty() && malformedHints.allBoundTargets == null, "malformed hint containers fall back")
    val mixed = parsed(base().put("taskHints", JSONArray().put("invalid").put(JSONObject()).put(row(1L))))
    verify(mixed.targetsByTask == mapOf(1L to A), "unattributable malformed items cannot invent a task mapping")
    val tooMany = parsed(base().put("taskHints", JSONArray().apply { repeat(101) { put(row(it + 1L)) } }))
    verify(tooMany.targetsByTask.isEmpty(), "oversized hint page does not get partially trusted")
    val tooManyIds = parsed(base().put("taskIds", JSONArray().apply { repeat(101) { put(it + 1L) } }))
    verify(tooManyIds.targetsByTask.isEmpty(), "oversized task ID page keeps fallback")
    val conflict = parsed(base().put("taskHints", JSONArray().put(row(1L, "A", B)).put(row(2L, "B", B))))
    verify(conflict.targetsByTask[1L] == null && conflict.targetsByBusiness["A"] == null && conflict.allBoundTargets == null,
        "concurrent conflicting target hints cannot suppress authoritative lookup or sleep whole device")
    val sameBizConflict = parsed(base().put("taskIds", JSONArray().put(1L).put(3L))
        .put("taskHints", JSONArray().put(row(1L)).put(row(3L, "A", B))))
    verify(sameBizConflict.targetsByTask.isEmpty() && sameBizConflict.allBoundTargets == null,
        "one conflicting task invalidates earlier task hints for that business")
    val original = base()
    val detached = parsed(original)
    original.getJSONArray("taskHints").getJSONObject(0).put("targetApp", B)
    original.getJSONArray("bizTargets").getJSONObject(0).put("targetApp", B)
    verify(detached.targetsByTask[1L] == A && detached.targetsByBusiness["A"] == A && detached.allBoundTargets == setOf(A, B),
        "parsed hints are detached from mutable network JSON")
    println("PASS: $checks production discovery-hint compatibility, ambiguity, page/binding scope and exact-ID checks")
}
