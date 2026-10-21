package com.crawler.executor

import org.json.JSONObject

/** Monotonic task progress and server-confirmed deadline. Logging/heartbeats do not advance counters. */
class TaskLeaseState(private val timeoutSeconds: Int, private val clock: () -> Long = { System.nanoTime() }) {
    private val initialDeadline = clock() + timeoutSeconds.toLong() * 1_000_000_000L
    @Volatile private var deadline = initialDeadline
    @Volatile private var active = true
    @Volatile private var welcomed = false
    @Volatile private var finishing = false
    private var stage = "preparing"
    private var scrolls = 0L
    private var records = 0L
    private var uploads = 0L
    private var details = 0L
    private val uploaded = mutableSetOf<String>()

    @Synchronized fun progress(nextStage: String, nextScrolls: Long, nextRecords: Long) {
        require(nextStage in setOf("preparing", "search", "note", "user", "parsing", "uploading", "details", "cooldown", "finishing"))
        require(nextScrolls in 0..1_000_000_000L && nextRecords in 0..1_000_000_000L)
        stage = nextStage
        scrolls = maxOf(scrolls, nextScrolls); records = maxOf(records, nextRecords)
    }
    @Synchronized fun uploaded(key: String) { if (uploaded.add(key)) uploads++; stage = "uploading" }
    @Synchronized fun detail() { details++; stage = "details" }
    @Synchronized fun snapshot(): JSONObject = JSONObject().put("stage", stage).put("scrolls", scrolls)
        .put("records", records).put("uploads", uploads).put("details", details)
    @Synchronized fun acknowledge(remainingMillis: Long, welcome: Boolean = false) {
        if (!active || clock() >= deadline || remainingMillis <= 0) return
        require(remainingMillis <= 60_000L)
        // Server sends the lesser of its progress deadline and 60-second reply window.
        deadline = clock() + remainingMillis * 1_000_000L
        if (welcome) welcomed = true
    }
    fun ready(): Boolean = welcomed && !expired()
    fun deadlineNanos(): Long = deadline
    fun remainingMillis(): Long = ((deadline - clock()) / 1_000_000L).coerceAtLeast(0)
    fun expired(): Boolean = !active || clock() >= deadline
    fun cancel() { if (!finishing) active = false }
    fun finish() { finishing = true }
}
