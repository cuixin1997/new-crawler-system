package com.crawler.executor

import android.content.Context
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Fixed, read-only XHS adapter. Uses the startup ROOT decision; never exposes a shell to scripts. */
object TargetAccountDetector {
    const val XHS = "com.xingin.xhs"
    @Volatile private var started = false
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "target-account-reader").apply { isDaemon = true }
    }
    private val readLock = Any()
    private var lastDiagnostic = ""
    private class ReadFailure(val code: String) : Exception()

    private fun diagnostic(code: String) {
        if (lastDiagnostic != code) {
            lastDiagnostic = code
            android.util.Log.i("TargetAccount", code) // Static states only; never data or exception messages.
        }
    }

    @Synchronized fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        worker.scheduleWithFixedDelay({
            try {
                RootMode.awaitReady(app)
                prepare(XHS)
                if (RootMode.current().success && RequestLimiter.hasPolicy(XHS)) refreshNow()
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            catch (_: Exception) { RequestLimiter.autoAccountUnavailable(XHS, "UNAVAILABLE") }
        }, 0, 3, TimeUnit.SECONDS)
    }

    fun prepare(app: String) {
        if (app == XHS && RootMode.current().success) RequestLimiter.requireAutoAccount(app)
    }

    fun refreshNow() = synchronized(readLock) {
        if (!RootMode.current().success) return@synchronized
        RequestLimiter.requireAutoAccount(XHS)
        var files: Array<ByteArray>? = null
        var stage = "READ"
        try {
            files = readFiles(android.os.Process.myUid() / 100000)
            stage = "DECODE"
            val result = XhsAccountStorage.decode(files)
            stage = "BIND"
            if (result.state == "READY") RequestLimiter.detectAccount(XHS, result.userId, result.nickname, result.redId)
            else RequestLimiter.autoAccountUnavailable(XHS, result.state)
            diagnostic(result.state)
        } catch (failure: Exception) {
            diagnostic(if (failure is ReadFailure) failure.code else "${stage}_${failure.javaClass.simpleName}")
            RequestLimiter.autoAccountUnavailable(XHS, "UNAVAILABLE")
        }
        finally { files?.forEach { it.fill(0) } }
    }

    private fun readFiles(user: Int): Array<ByteArray> {
        require(user >= 0)
        val base = "/data/user/$user/$XHS/files/mmkv/"
        val names = listOf("login_user_info_kv.crc", "login_user_info_kv", "login_user_info_kv.crc",
            "com.xingin.xhs.crc", "com.xingin.xhs", "com.xingin.xhs.crc")
        // Each frame has a decimal length line followed by exactly that many bytes.
        val command = "[ \"\$(/system/bin/id -u)\" = 0 ] || exit 11\n" + names.joinToString("\n") { name ->
            val max = if (name.endsWith(".crc")) 4096 else XhsAccountStorage.MAX_STORE
            "f='$base$name'\nn=\$(/system/bin/toybox stat -c %s \"\$f\") || exit 12\n" +
                "case \"\$n\" in ''|*[!0-9]*) exit 15 ;; esac\n" +
                "[ \"\$n\" -le $max ] || exit 13\nprintf '%s\\n' \"\$n\"\n/system/bin/toybox head -c \"\$n\" \"\$f\" || exit 14"
        }
        // Android isolates app data in the caller's mount namespace. KernelSU/Magisk -M
        // gives only this short-lived read process the global view; no system setting changes.
        val process = ProcessBuilder("su", "-M", "-c", command).start()
        val output = object : ByteArrayOutputStream() { fun wipe() { buf.fill(0); reset() } }
        val buffer = ByteArray(8192)
        val deadline = System.nanoTime() + 4_000_000_000L
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted || System.nanoTime() >= deadline) throw ReadFailure("READ_TIMEOUT")
                repeat(16) {
                    val available = process.inputStream.available()
                    if (available > 0) {
                        val n = process.inputStream.read(buffer, 0, minOf(buffer.size, available))
                        if (n > 0) {
                            if (output.size() + n > 2 * XhsAccountStorage.MAX_STORE + 17000) throw ReadFailure("READ_BUDGET")
                            output.write(buffer, 0, n)
                        }
                    }
                }
                val exit = runCatching { process.exitValue() }.getOrNull()
                if (exit != null && process.inputStream.available() == 0) {
                    if (exit != 0) {
                        val error = ByteArray(minOf(2048, process.errorStream.available()))
                        val hint = try {
                            if (error.isNotEmpty()) process.errorStream.read(error)
                            val text = String(error, Charsets.UTF_8)
                            when {
                                text.contains("Permission denied", true) -> "DENIED"
                                text.contains("No such file", true) -> "MISSING"
                                text.contains("not found", true) -> "COMMAND"
                                else -> "FAILED"
                            }
                        } finally { error.fill(0) }
                        throw ReadFailure("READ_EXIT_${exit}_${hint}_USER_$user")
                    }
                    break
                }
                Thread.sleep(10)
            }
            val bytes = output.toByteArray()
            try {
                var at = 0
                val files = ArrayList<ByteArray>()
                try {
                    for (name in names) {
                        val start = at
                        while (at < bytes.size && bytes[at] != 10.toByte() && at - start < 10) at++
                        if (at >= bytes.size || bytes[at] != 10.toByte()) throw ReadFailure("READ_HEADER")
                        val size = String(bytes, start, at - start, Charsets.US_ASCII).toInt()
                        at++
                        if (size !in 1..(if (name.endsWith(".crc")) 4096 else XhsAccountStorage.MAX_STORE) || size > bytes.size - at)
                            throw ReadFailure("READ_FRAME")
                        files.add(bytes.copyOfRange(at, at + size)); at += size
                    }
                    if (at != bytes.size) throw ReadFailure("READ_TRAILING")
                    return files.toTypedArray()
                } catch (e: Exception) { files.forEach { it.fill(0) }; throw e }
            } finally { bytes.fill(0) }
        } finally {
            buffer.fill(0); output.wipe()
            process.destroy()
            if (android.os.Build.VERSION.SDK_INT >= 26 && process.isAlive) process.destroyForcibly()
            runCatching { process.inputStream.close() }; runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
        }
    }
}
