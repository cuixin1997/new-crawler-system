package com.crawler.executor

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Process-wide file logger. Normal logging never performs filesystem work on the caller. */
object ExecutorFileLog {
    data class Status(val directory: String?, val lastError: String?, val queuedLines: Int, val droppedLines: Long)

    @Volatile var lastError: String? = null
        private set
    @Volatile private var store: DailyLogStore? = null
    @Volatile private var directory: File? = null
    @Volatile private var writerThread: Thread? = null
    private val dropped = AtomicLong()
    private val totalDropped = AtomicLong()
    private val lastErrorAt = AtomicLong()
    private val writer = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4096), { work ->
        Thread(work, "executor-file-log").apply { isDaemon = true; writerThread = this }
    }, ThreadPoolExecutor.AbortPolicy())

    @Synchronized
    fun init(context: Context) {
        if (store != null) return
        val logDirectory = File(context.applicationContext.filesDir, "logs")
        directory = logDirectory
        val logStore = DailyLogStore(logDirectory, onError = ::recordFailure)
        store = logStore
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            try {
                // Finish accepted events first; fatal itself is written synchronously before process termination.
                flush()
                logStore.append("[FATAL] 未捕获异常\n${failure.stackTraceToString()}", System.currentTimeMillis(), thread.name)
            } catch (_: Throwable) {
                // Never replace the Android crash handler with another logging failure.
            } finally {
                previous?.uncaughtException(thread, failure)
            }
        }
        submit { logStore.prepare() }
        append("[INFO] 文件日志已启用，保留最近7天；Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})，pid=${Process.myPid()}")
    }

    fun append(line: String) {
        val logStore = store ?: return
        val atMillis = System.currentTimeMillis()
        val threadName = Thread.currentThread().name
        // Redact before queuing too, so credentials are not retained in the pending log queue.
        val safeLine = DailyLogStore.redact(line)
        submit {
            val lost = dropped.getAndSet(0)
            if (lost > 0) logStore.append("[WARN] 文件日志待写队列已满，丢弃 $lost 条日志", atMillis, threadName)
            logStore.append(safeLine, atMillis, threadName)
        }
    }

    /** A bounded barrier for exports/crash handling; callers must not use this in a normal UI callback. */
    fun flush(): Boolean {
        if (store == null) return true
        if (Thread.currentThread() === writerThread) return true
        val barrier = FutureTask { true }
        return try {
            writer.execute(barrier)
            barrier.get(3, TimeUnit.SECONDS)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            recordFailure(IOException("等待文件日志写入超时或失败", failure))
            false
        }
    }

    /** Run on IO dispatcher. Returns exported file count and leaves caller-owned output open. */
    @Throws(IOException::class)
    fun exportTo(output: OutputStream): Int {
        val logStore = store ?: throw IOException("文件日志尚未初始化")
        if (!flush()) throw IOException("文件日志仍在写入，请稍后重试")
        return logStore.exportTo(output)
    }

    fun status() = Status(directory?.absolutePath, lastError, writer.queue.size, totalDropped.get())

    private fun submit(work: () -> Unit) {
        try {
            writer.execute {
                try { work() } catch (failure: Exception) { recordFailure(failure) }
            }
        } catch (_: RejectedExecutionException) {
            dropped.incrementAndGet()
            totalDropped.incrementAndGet()
            lastError = "文件日志待写队列已满，部分日志丢失"
        }
    }

    private fun recordFailure(failure: Exception) {
        lastError = DailyLogStore.redact(failure.message ?: failure.javaClass.simpleName)
        val now = System.currentTimeMillis()
        val last = lastErrorAt.get()
        if (now - last >= 60_000 && lastErrorAt.compareAndSet(last, now)) {
            Log.e("ExecutorFileLog", "文件日志异常：$lastError")
        }
    }
}
