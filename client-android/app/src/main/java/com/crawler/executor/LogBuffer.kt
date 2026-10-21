package com.crawler.executor

import org.json.JSONArray

/** Bound the actual JSON field length; keep failed batches until a later flush succeeds. */
class LogBuffer(private val flusher: (List<String>) -> Unit) {
    private val buf = mutableListOf<String>()
    private var lastFlush = System.currentTimeMillis()

    @Synchronized fun add(line: String) {
        var remaining = if (line.length <= 32_000) line
            else line.take(1000) + "\n[WARN] 日志过长，保留开头和末尾\n" + line.takeLast(30_000)
        while (remaining.isNotEmpty()) {
            var end = minOf(remaining.length, 2000)
            while (JSONArray().put(remaining.substring(0, end)).toString().length > 8000) end /= 2
            if (end < remaining.length && Character.isHighSurrogate(remaining[end - 1]) && Character.isLowSurrogate(remaining[end])) end--
            buf.add(remaining.substring(0, end))
            remaining = remaining.substring(end)
        }
        if (buf.size > 500) {
            val dropped = buf.size - 500
            repeat(dropped) { buf.removeAt(0) }
            ExecutorState.log("日志缓冲已满，丢弃 $dropped 条最早日志")
        }
        if (buf.size >= 50 || System.currentTimeMillis() - lastFlush >= 1500) flushLocked()
    }

    @Synchronized fun flush() = flushLocked()

    private fun flushLocked() {
        lastFlush = System.currentTimeMillis()
        while (buf.isNotEmpty()) {
            val batch = mutableListOf<String>()
            for (line in buf) {
                if (batch.size == 50 || JSONArray(batch + line).toString().length > 8000) break
                batch.add(line)
            }
            check(batch.isNotEmpty()) { "日志行超过传输预算" }
            try { flusher(batch) }
            catch (failure: Exception) {
                ExecutorState.log("${batch.size} 条任务日志上报失败，已保留等待重试：${failure.message}")
                return
            }
            repeat(batch.size) { buf.removeAt(0) }
        }
    }
}
