package com.crawler.executor

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.zip.ZipInputStream

object DailyLogRegression {
    private var checks = 0
    private fun verify(value: Boolean, message: String) { check(value) { message }; checks++ }
    private fun millis(day: String, zone: TimeZone) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { timeZone = zone }.parse(day)!!.time

    @JvmStatic fun main(args: Array<String>) {
        val root = File(args[0])
        val zone = TimeZone.getTimeZone("Asia/Shanghai")
        var now = millis("2026-10-23 23:59:59", zone)
        val directory = File(root, "daily")
        directory.mkdirs()
        for (day in 1..23) File(directory, "executor-2026-10-${day.toString().padStart(2, '0')}.log").writeText("day=$day\n")
        val foreign = listOf("notes.txt", "executor-2026-10-01.log.bak", "executor-2026-02-31.log", "other-2026-10-01.log")
        foreign.forEach { File(directory, it).writeText("keep") }
        File(directory, "executor-2026-11-01.log").writeText("future")
        val nested = File(directory, "executor-2026-10-01.log")
        nested.delete()
        nested.mkdirs()
        File(nested, "important.txt").writeText("keep")
        val errors = Collections.synchronizedList(mutableListOf<Exception>())
        val store = DailyLogStore(directory, { now }, { zone }, errors::add)
        verify(store.prepare(), "startup prepare")
        verify((17..23).all { File(directory, "executor-2026-10-$it.log").isFile }, "today plus six previous days kept")
        verify((2..16).none { File(directory, "executor-2026-10-${it.toString().padStart(2, '0')}.log").exists() }, "old logs removed")
        verify(!File(directory, "executor-2026-11-01.log").exists(), "future file not part of last seven days")
        verify(foreign.all { File(directory, it).readText() == "keep" }, "unowned/invalid names preserved")
        verify(File(nested, "important.txt").readText() == "keep", "matching directory never recursively removed")
        val trace = "[ERROR] 中文异常 😀\njava.lang.IllegalStateException: synthetic\n\tat trace.All.frames(All.kt:17)\n" + "中文堆栈\n".repeat(12_000)
        verify(store.append(trace, now, "worker"), "full trace append")
        val oldDay = File(directory, "executor-2026-10-23.log").readText()
        verify(oldDay.contains("2026-10-23 23:59:59.000 +0800 [worker] [ERROR] 中文异常 😀"), "full local timestamp/thread and UTF8")
        verify(oldDay.countSubstring("中文堆栈") == 12_000, "no stack truncation")
        now = millis("2026-10-24 00:00:01", zone)
        verify(store.append("after midnight"), "cross midnight append")
        verify(File(directory, "executor-2026-10-24.log").readText().contains("after midnight"), "new local date file")
        verify(!File(directory, "executor-2026-10-17.log").exists(), "cross midnight retention")
        verify(store.append("stale pending event", millis("2026-10-01 12:00:00", zone)), "expired pending event does not fail caller")
        verify(!File(directory, "executor-2026-10-01.log").isFile, "expired pending event cannot recreate old log")

        val threads = (0 until 8).map { worker -> Thread {
            repeat(125) { index -> check(store.append("parallel-$worker-$index", now, "thread-$worker")) }
        }.apply { start() } }
        threads.forEach { it.join() }
        val concurrent = File(directory, "executor-2026-10-24.log").readText()
        verify(concurrent.lines().count { it.contains("parallel-") } == 1000, "concurrent records complete")
        verify((0 until 8).all { w -> (0 until 125).all { i -> concurrent.countSubstring(" parallel-$w-$i\n") == 1 } }, "each concurrent record exactly once")
        val secrets = """password="has spaces" token=abc123 access_token=def456 API_KEY='secret-key'
Authorization: Bearer header-secret
Cookie: session=cookie-secret; user=value
{"password":"escaped\"password-tail","token":"json-token","Authorization":"Bearer json-auth"}
https://alice:url-password@example.invalid/path?token=url-token&ok=1
standalone Bearer bearer-secret
"""
        verify(store.append(secrets), "credential-shaped log append")
        val redacted = File(directory, "executor-2026-10-24.log").readText()
        verify(listOf("has spaces", "abc123", "def456", "secret-key", "header-secret", "cookie-secret", "password-tail", "json-token", "json-auth", "url-password", "url-token", "bearer-secret").none { redacted.contains(it) }, "common credentials redacted including escaped JSON")
        verify(redacted.contains("&ok=1"), "nonsecret URL metadata preserved")

        var closed = false
        val zipBytes = object : ByteArrayOutputStream() { override fun close() { closed = true; super.close() } }
        verify(store.exportTo(zipBytes) == 7, "export seven daily files")
        verify(!closed, "export leaves caller output open")
        val entries = mutableMapOf<String, String>()
        ZipInputStream(zipBytes.toByteArray().inputStream(), Charsets.UTF_8).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                zip.closeEntry()
            }
        }
        verify(entries.keys == (18..24).map { "executor-2026-10-$it.log" }.toSet(), "ZIP includes only valid retained own files")
        verify(entries.getValue("executor-2026-10-23.log").countSubstring("中文堆栈") == 12_000, "ZIP full trace preserved")
        verify(entries.getValue("executor-2026-10-24.log") == redacted, "ZIP is consistent complete snapshot")
        verify(foreign.all { File(directory, it).readText() == "keep" }, "export leaves unrelated files untouched")
        try {
            store.exportTo(object : java.io.OutputStream() { override fun write(value: Int) { throw IOException("synthetic export failure") } })
            error("export failure swallowed")
        } catch (_: IOException) { checks++ }

        val blocked = File(root, "not-a-directory").apply { writeText("keep") }
        val broken = DailyLogStore(blocked, { now }, { zone }, errors::add)
        verify(!broken.prepare(), "directory failure isolated")
        verify(!broken.append("disk failure"), "append failure isolated")
        verify(blocked.readText() == "keep", "failure does not alter foreign file")
        verify(errors.size >= 3, "errors reported to status callback")
        val throwingCallback = DailyLogStore(blocked, { now }, { zone }) { error("callback failed") }
        verify(!throwingCallback.append("still safe"), "broken diagnostic callback also isolated")

        // Calendar days, not 24h durations, across a DST transition.
        val dstZone = TimeZone.getTimeZone("America/New_York")
        val dstDir = File(root, "dst").apply { mkdirs() }
        val dstNow = millis("2026-03-09 00:30:00", dstZone)
        for (day in 1..9) File(dstDir, "executor-2026-03-${day.toString().padStart(2, '0')}.log").writeText("DST")
        val dst = DailyLogStore(dstDir, { dstNow }, { dstZone })
        verify(dst.prepare(), "DST retention prepares")
        verify(dstDir.listFiles()!!.map { it.name }.toSet() == (3..9).map { "executor-2026-03-${it.toString().padStart(2, '0')}.log" }.toSet(), "seven local dates across DST")

        // Android wrapper is compiled against minimal stubs; no actual device or business data.
        var fatal = ""
        val oldHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> fatal = failure.message ?: "" }
        val appDirectory = File(root, "app").apply { mkdirs() }
        val context = android.content.Context(appDirectory)
        ExecutorFileLog.init(context)
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        ExecutorFileLog.init(context)
        verify(Thread.getDefaultUncaughtExceptionHandler() === handler, "crash handler only installed once")
        val latch = CountDownLatch(6)
        repeat(6) { worker -> Thread {
            repeat(50) { ExecutorFileLog.append("async-$worker-$it token=async-secret") }
            latch.countDown()
        }.start() }
        latch.await()
        verify(ExecutorFileLog.flush(), "async writer flush barrier")
        val wrapperText = File(appDirectory, "logs").listFiles()!!.joinToString("") { it.readText() }
        verify(wrapperText.lines().count { it.contains("async-") } == 300, "async writes complete")
        verify(!wrapperText.contains("async-secret"), "wrapper redacts pending messages")
        verify(ExecutorFileLog.status().directory == File(appDirectory, "logs").absolutePath, "status exposes app-private directory")
        verify(ExecutorFileLog.status().lastError == null, "healthy writer status")
        val wrapperZip = ByteArrayOutputStream()
        verify(ExecutorFileLog.exportTo(wrapperZip) == 1, "wrapper export flushes and includes current date")
        handler!!.uncaughtException(Thread.currentThread(), IllegalStateException("fatal-test-unique"))
        verify(fatal == "fatal-test-unique", "original uncaught handler preserved")
        val fatalText = File(appDirectory, "logs").listFiles()!!.joinToString("") { it.readText() }
        verify(fatalText.contains("[FATAL]") && fatalText.contains("java.lang.IllegalStateException: fatal-test-unique") && fatalText.contains("DailyLogRegression.main"), "fatal stack completed before delegation")
        Thread.setDefaultUncaughtExceptionHandler(oldHandler)
        verify(android.util.Log.errors.isEmpty(), "healthy operation has no Logcat file errors")
        println("PASS: $checks daily file, retention, concurrency, redaction, export, failure and fatal-handler checks")
    }

    private fun String.countSubstring(value: String): Int = windowed(value.length).count { it == value }
}
