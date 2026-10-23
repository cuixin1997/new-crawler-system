package com.crawler.executor

/** Counts acknowledged operations only; no request bodies, credentials or response data. */
internal class TaskRunProgress(
    private val timeoutSeconds: Int,
    private val emit: (String) -> Unit,
    private val leaseRemaining: (() -> Long)? = null,
    private val observe: (TaskProgressSnapshot) -> Unit = {},
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val started = clock()
    private var lastBusiness = started
    private var confirmed = 0
    private var skipped = 0
    private var created = 0
    private var reused = 0
    private val uploadedKeys = mutableSetOf<String>()
    private val publishLock = Any()
    private var stage = "preparing"
    private var scrolls = 0L
    private var records = 0L
    private var lastAdvancedNanos: Long? = null

    @Synchronized fun activity() { lastBusiness = clock() }
    fun report(nextStage: String, nextScrolls: Long, nextRecords: Long) {
        if (nextStage !in STAGES || nextScrolls !in 0..1_000_000_000L || nextRecords !in 0..1_000_000_000L) return
        synchronized(this) {
            stage = nextStage
            if (nextScrolls > scrolls || nextRecords > records) lastAdvancedNanos = clock() * 1_000_000L
            scrolls = maxOf(scrolls, nextScrolls)
            records = maxOf(records, nextRecords)
        }
        publish()
    }
    fun phase(nextStage: String) {
        if (nextStage !in STAGES) return
        synchronized(this) { stage = nextStage }
        publish()
    }
    fun upload(wasConfirmed: Boolean, wasSkipped: Boolean, recordKey: String? = null) {
        synchronized(this) {
            if (!wasConfirmed && !wasSkipped) return
            if (recordKey != null && !uploadedKeys.add(recordKey)) return
            if (wasConfirmed) confirmed++ else if (wasSkipped) skipped++
            stage = "uploading"
            lastAdvancedNanos = clock() * 1_000_000L
        }
        publish()
    }
    fun detail(wasCreated: Boolean) {
        val line = synchronized(this) {
            if (wasCreated) created++ else reused++
            stage = "details"
            lastAdvancedNanos = clock() * 1_000_000L
            if (created + reused == 1 || (created + reused) % 20 == 0)
                "[INFO] 详情任务进度：新增 $created 个，复用 $reused 个" else null
        }
        publish()
        if (line != null) emit(line)
    }
    fun pulse() {
        val line = synchronized(this) {
            val now = clock()
            val elapsed = ((now - started) / 1000).coerceAtLeast(0)
            val remaining = leaseRemaining?.let { "WS状态确认剩余 ${it()/1000}s" } ?: "剩余 ${(timeoutSeconds - elapsed).coerceAtLeast(0)}s"
            "[PROGRESS] 任务进度：已运行 ${elapsed}s，${remaining}；" +
                "已确认上传 $confirmed 批，复用已采 $skipped 批；新增详情 $created 个，复用 $reused 个；" +
                "最近业务日志 ${((now - lastBusiness) / 1000).coerceAtLeast(0)}s 前"
        }
        emit(line)
    }
    @Synchronized fun summary() = "[INFO] 运行统计：耗时 ${((clock() - started) / 1000).coerceAtLeast(0)}s；" +
            "确认上传 $confirmed 批，复用已采 $skipped 批；新增详情 $created 个，复用 $reused 个"

    @Synchronized fun snapshot() = TaskProgressSnapshot(stage, scrolls, records, confirmed, skipped, created, reused, lastAdvancedNanos)

    private fun publish() = synchronized(publishLock) {
        try { observe(snapshot()) } catch (_: Exception) { /* Observations never affect task execution. */ }
    }

    companion object {
        private val STAGES = setOf("preparing", "search", "note", "user", "parsing", "uploading", "details", "cooldown", "finishing")
    }
}
