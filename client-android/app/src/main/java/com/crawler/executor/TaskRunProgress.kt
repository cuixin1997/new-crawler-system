package com.crawler.executor

/** Counts acknowledged operations only; no request bodies, credentials or response data. */
internal class TaskRunProgress(
    private val timeoutSeconds: Int,
    private val emit: (String) -> Unit,
    private val leaseRemaining: (() -> Long)? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val started = clock()
    private var lastBusiness = started
    private var confirmed = 0
    private var skipped = 0
    private var created = 0
    private var reused = 0
    private val uploadedKeys = mutableSetOf<String>()

    @Synchronized fun activity() { lastBusiness = clock() }
    @Synchronized fun upload(wasConfirmed: Boolean, wasSkipped: Boolean, recordKey: String? = null) {
        if (!wasConfirmed && !wasSkipped) return
        if (recordKey != null && !uploadedKeys.add(recordKey)) return
        if (wasConfirmed) confirmed++ else if (wasSkipped) skipped++
    }
    fun detail(wasCreated: Boolean) {
        val line = synchronized(this) {
            if (wasCreated) created++ else reused++
            if (created + reused == 1 || (created + reused) % 20 == 0)
                "[INFO] 详情任务进度：新增 $created 个，复用 $reused 个" else null
        }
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
}
