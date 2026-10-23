package com.crawler.executor

import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** App-owned UTF-8 files only. Calendar keeps this usable on Android API 24/25. */
class DailyLogStore(
    private val directory: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val timeZone: () -> TimeZone = TimeZone::getDefault,
    private val onError: (Exception) -> Unit = {},
) {
    private var preparedDay: String? = null
    private var preparedZone: String? = null

    @Synchronized
    fun prepare(): Boolean = safely {
        prepareLocked(clock(), timeZone())
    }

    /** Opens/closes each append so completed writes are not left in a userspace buffer. */
    @Synchronized
    fun append(line: String, atMillis: Long = clock(), threadName: String = Thread.currentThread().name): Boolean = safely {
        val zone = timeZone()
        prepareLocked(clock(), zone)
        // Delayed messages older than retention must not recreate an expired file.
        val day = dayFormat(zone).format(Date(atMillis))
        val today = dayFormat(zone).format(Date(clock()))
        val cutoff = oldestDay(clock(), zone)
        if (day < cutoff || day > today) return@safely
        val file = ownFile("executor-$day.log")
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.ROOT).apply { timeZone = zone }
        val thread = threadName.replace('\r', ' ').replace('\n', ' ')
        val prefix = "${formatter.format(Date(atMillis))} [$thread] "
        val safeLine = redact(line).replace("\r\n", "\n").replace('\r', '\n')
        file.appendText(prefix + safeLine.replace("\n", "\n$prefix") + "\n", Charsets.UTF_8)
    }

    /** Consistent snapshot under the same lock as append/retention; leaves output open. */
    @Synchronized
    @Throws(IOException::class)
    fun exportTo(output: OutputStream): Int {
        try {
            val now = clock()
            val zone = timeZone()
            prepareLocked(now, zone)
            val files = ownedFiles().filter { it.name.substring(9, 19) in oldestDay(now, zone)..dayFormat(zone).format(Date(now)) }
                .sortedBy { it.name }
            val nonClosing = object : FilterOutputStream(output) {
                override fun close() { flush() }
            }
            ZipOutputStream(nonClosing, Charsets.UTF_8).use { zip ->
                for (file in files) {
                    zip.putNextEntry(ZipEntry(file.name).apply { time = file.lastModified() })
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            return files.size
        } catch (failure: Exception) {
            report(failure)
            throw if (failure is IOException) failure else IOException("日志文件导出失败", failure)
        }
    }

    private fun prepareLocked(now: Long, zone: TimeZone) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建日志目录")
        val today = dayFormat(zone).format(Date(now))
        if (preparedDay == today && preparedZone == zone.id) return
        val cutoff = oldestDay(now, zone)
        var complete = true
        for (file in ownedFiles()) {
            val day = file.name.substring(9, 19)
            if ((day < cutoff || day > today) && !file.delete()) {
                complete = false
                report(IOException("无法清理过期日志 ${file.name}"))
            }
        }
        // Retry failed cleanup on a later append instead of silently retaining old files all day.
        if (complete) {
            preparedDay = today
            preparedZone = zone.id
        }
    }

    private fun ownedFiles(): List<File> {
        val files = directory.listFiles() ?: throw IOException("无法读取日志目录")
        return files.filter { file ->
            file.isFile && FILE_NAME.matches(file.name) && validDay(file.name.substring(9, 19)) &&
                file.canonicalFile == File(directory.canonicalFile, file.name)
        }
    }

    private fun ownFile(name: String): File {
        val file = File(directory, name)
        if (file.canonicalFile != File(directory.canonicalFile, name)) throw IOException("日志文件路径异常")
        return file
    }

    private fun validDay(value: String): Boolean = try {
        val formatter = dayFormat(TimeZone.getTimeZone("UTC")).apply { isLenient = false }
        formatter.parse(value) != null
    } catch (_: Exception) { false }

    private fun oldestDay(now: Long, zone: TimeZone): String {
        val calendar = Calendar.getInstance(zone, Locale.ROOT).apply {
            timeInMillis = now
            add(Calendar.DAY_OF_YEAR, -6)
        }
        return dayFormat(zone).format(calendar.time)
    }

    private fun dayFormat(zone: TimeZone) = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = zone }

    private inline fun safely(action: () -> Unit): Boolean = try {
        action()
        true
    } catch (failure: Exception) {
        report(failure)
        false
    }

    private fun report(failure: Exception) {
        try { onError(failure) } catch (_: Exception) { /* Logging must not stop collection. */ }
    }

    companion object {
        private val FILE_NAME = Regex("^executor-\\d{4}-\\d{2}-\\d{2}\\.log$")
        private const val QUOTED = "\"(?:\\\\.|[^\"\\\\\\r\\n])*\"|'(?:\\\\.|[^'\\\\\\r\\n])*'"
        private val HEADER = Regex("(?i)(\\b(?:authorization|proxy-authorization|cookie|set-cookie)\\b[\"']?\\s*[:=]\\s*)(?:$QUOTED|[^\\r\\n]+)")
        private val SECRET = Regex("(?i)(\\b(?:password|passwd|pwd|token|access_token|refresh_token|api[_-]?key|secret|session[_-]?token)\\b[\"']?\\s*[:=]\\s*)(?:$QUOTED|[^\\s&,;\\r\\n}\\]]+)")
        private val BEARER = Regex("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9+/=_~.%-]+")
        private val URL_PASSWORD = Regex("(?i)(\\b[a-z][a-z0-9+.-]*://)[^\\s/@:]+:[^\\s/@]+@")

        /** Common structured credentials only; never add raw request headers/body to diagnostic logs. */
        fun redact(line: String): String {
            var safe = URL_PASSWORD.replace(line) { "${it.groupValues[1]}[REDACTED]@" }
            safe = HEADER.replace(safe) { "${it.groupValues[1]}[REDACTED]" }
            safe = SECRET.replace(safe) { "${it.groupValues[1]}[REDACTED]" }
            return BEARER.replace(safe) { "${it.groupValues[1]} [REDACTED]" }
        }
    }
}
