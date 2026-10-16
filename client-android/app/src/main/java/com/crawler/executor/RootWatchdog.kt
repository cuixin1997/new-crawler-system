package com.crawler.executor

import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.concurrent.thread

/**
 * 用户主动运行时启用的进程外 ROOT 守护。仅监测本 APP 主进程是否存在，
 * 不将网络故障或任务等待视作崩溃，也不安装开机模块或修改系统启动文件。
 */
object RootWatchdog {
    private const val ROOT_TIMEOUT_MS = 20_000L
    private const val ACK_FRESH_MS = 12_000L
    private const val RECOVER_ACTION = "com.crawler.executor.RECOVER"
    private val tokenPattern = Regex("[a-f0-9]{32}")
    private val lock = Any()
    private var generation = 0L
    private var workerRunning = false
    private var pending: Request? = null
    private var activeToken: String? = null
    private var directory: File? = null
    @Volatile private var message = "ROOT 守护未启用"

    private data class Request(val app: Context, val token: String, val generation: Long)

    /** 内部单飞后台执行；可直接从主线程调用，不在 UI 线程等待 su。 */
    fun sync(context: Context, enabled: Boolean) {
        if (!enabled) {
            disarm(context)
            return
        }
        val app = context.applicationContext
        synchronized(lock) {
            // 调用方检查运行态后可能与 Stop 交叉；以锁内最新持久意图为准。
            if (!shouldWatch(app)) {
                disarm(app)
                return
            }
            val dir = directory(app)
            directory = dir
            val token = readToken(dir) ?: newToken().also {
                try {
                    require(dir.isDirectory || dir.mkdirs())
                    writeAtomic(File(dir, "enabled"), it)
                } catch (_: Exception) {
                    message = "ROOT 守护不可用：无法保存运行意图，使用系统恢复"
                    return
                }
            }
            if (activeToken == token && (workerRunning || freshAck(dir, token))) return
            if (freshAck(dir, token)) {
                activeToken = token
                message = "ROOT 守护已启用（约 2 秒检测）"
                return
            }
            activeToken = token
            pending = Request(app, token, ++generation)
            message = "正在启动 ROOT 守护…"
            if (workerRunning) return
            workerRunning = true
            thread(name = "root-watchdog-setup", isDaemon = true) { work() }
        }
    }

    /**
     * 必须先于停止执行器调用。先同步撤销运行意图，守护随后自行退出，
     * 不通过 PID kill 清理，避免 PID 复用时杀到其他进程。
     */
    fun disarm(context: Context) {
        synchronized(lock) {
            generation++
            pending = null
            activeToken = null
            val dir = directory(context.applicationContext)
            directory = dir
            val enabled = File(dir, "enabled")
            try {
                if (enabled.exists() && !enabled.delete()) {
                    FileOutputStream(enabled).use { it.fd.sync() }
                }
                message = "ROOT 守护未启用"
            } catch (_: IOException) {
                message = "ROOT 守护关闭失败，请检查 APP 存储权限"
            }
        }
    }

    /** RECOVER 收到守护代次后必须调用；拒绝停止之后迟到的旧启动命令。 */
    fun isArmed(context: Context, expectedToken: String? = null): Boolean {
        synchronized(lock) {
            if (!shouldWatch(context.applicationContext)) return false
            val token = readToken(directory(context.applicationContext)) ?: return false
            return expectedToken == null || token == expectedToken
        }
    }

    /** 心跳仅证明守护活着；不将 su 命令返回成功当成守护已经运行。 */
    fun status(): String = synchronized(lock) {
        val dir = directory
        val token = activeToken
        if (dir != null && token != null && message.startsWith("ROOT 守护已启用") &&
            !freshAck(dir, token)
        ) {
            "ROOT 守护心跳已失联，使用系统恢复"
        } else message
    }

    private fun work() {
        while (true) {
            val request = synchronized(lock) {
                val next = pending
                pending = null
                if (next == null) workerRunning = false
                next
            } ?: return
            val result = try { ensure(request) } catch (_: Exception) { false }
            synchronized(lock) {
                if (generation == request.generation && activeToken == request.token &&
                    readToken(directory(request.app)) == request.token
                ) {
                    message = if (result) "ROOT 守护已启用（约 2 秒检测）"
                        else "ROOT 守护不可用：${failureReason(directory(request.app))}；使用系统恢复"
                    if (!result) {
                        // ROOT 授权在超时后才抵达，也不能再启动本次失败的守护。
                        val enabled = File(directory(request.app), "enabled")
                        if (!enabled.delete() && enabled.exists()) {
                            runCatching { FileOutputStream(enabled).use { it.fd.sync() } }
                        }
                        activeToken = null
                    }
                }
            }
        }
    }

    private fun ensure(request: Request): Boolean {
        val dir = directory(request.app)
        synchronized(lock) {
            if (generation != request.generation || !shouldWatch(request.app) ||
                readToken(dir) != request.token
            ) return false
            // 整个脚本仅使用固定自身包名、Android 用户和 APP 私有目录，不读账号配置。
            require(request.app.packageName == "com.crawler.executor")
            // ROOT 创建的新文件可能缺失 APP 的 SELinux 类别。固定槽由 APP 先创建，
            // 守护仅截断原文件写入，保留所有者和安全标签；双槽避免读到半行心跳。
            writeAtomic(File(dir, "heartbeat"), "")
            writeAtomic(File(dir, "heartbeat.alt"), "")
            writeAtomic(File(dir, "diagnostic"), "STARTING\n")
            writeAtomic(File(dir, "watchdog.sh"), daemonScript(dir, Process.myUid(), Process.myPid()))
        }
        val expires = (System.currentTimeMillis() + ROOT_TIMEOUT_MS) / 1000
        val command = """
            [ "${'$'}(id -u)" = 0 ] || exit 10
            [ "${'$'}(date +%s)" -lt $expires ] || exit 11
            [ "${'$'}(cat ${quote(File(dir, "enabled").absolutePath)} 2>/dev/null)" = '${request.token}' ] || exit 12
            [ -x /system/bin/nohup ] && [ -x /system/bin/setsid ] && [ -x /system/bin/flock ] && [ -x /system/bin/timeout ] || exit 13
            /system/bin/nohup /system/bin/setsid /system/bin/sh ${quote(File(dir, "watchdog.sh").absolutePath)} '${request.token}' </dev/null >/dev/null 2>&1 &
            printf 'CX_WATCHDOG_SPAWNED\n'
        """.trimIndent()
        val launchFailure = runRoot(command)
        if (launchFailure != null) {
            writeAtomic(File(dir, "diagnostic"), launchFailure + "\n")
            return false
        }
        // 旧代次可能正在进行一次有界 am 调用；等它释放锁后再确认新守护。
        val deadline = SystemClock.elapsedRealtime() + 14_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            synchronized(lock) {
                if (generation != request.generation || readToken(dir) != request.token) return false
                if (freshAck(dir, request.token)) return true
            }
            Thread.sleep(100)
        }
        return false
    }

    /** null 表示 su 已完成启动命令；守护就绪仍须独立等心跳确认。 */
    private fun runRoot(command: String): String? {
        val process = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (_: IOException) { return "SU_UNAVAILABLE" }
          catch (_: SecurityException) { return "ROOT_REJECTED" }
        val captured = ByteArrayOutputStream()
        val reader = thread(name = "root-watchdog-output", isDaemon = true) {
            try {
                process.inputStream.use { input ->
                    val buf = ByteArray(1024)
                    while (true) {
                        val count = input.read(buf)
                        if (count < 0) break
                        synchronized(captured) {
                            val remaining = 8192 - captured.size()
                            if (remaining > 0) captured.write(buf, 0, minOf(count, remaining))
                        }
                    }
                }
            } catch (_: IOException) { }
        }
        return try {
            val deadline = SystemClock.elapsedRealtime() + ROOT_TIMEOUT_MS
            var code: Int? = null
            while (SystemClock.elapsedRealtime() < deadline) {
                code = try { process.exitValue() } catch (_: IllegalThreadStateException) { null }
                if (code != null) break
                Thread.sleep(100)
            }
            reader.join(300)
            val output = synchronized(captured) { captured.toString("UTF-8") }
            when {
                code == null -> "ROOT_TIMEOUT"
                code == 11 -> "ROOT_EXPIRED"
                code == 13 -> "TOOLS_MISSING"
                code != 0 -> "ROOT_REJECTED"
                output.lineSequence().none { it.trim() == "CX_WATCHDOG_SPAWNED" } -> "ROOT_LAUNCH_FAILED"
                else -> null
            }
        } finally {
            process.destroy()
            if (Build.VERSION.SDK_INT >= 26 && process.isAlive) process.destroyForcibly()
            runCatching { process.inputStream.close() }
        }
    }

    private fun daemonScript(dir: File, uid: Int, appPid: Int): String {
        val user = uid / 100_000
        require(user >= 0 && appPid > 0)
        return """
            #!/system/bin/sh
            DIR=${quote(dir.absolutePath)}
            TOKEN="${'$'}1"
            fail() { printf '%s\n' "${'$'}1" > "${'$'}DIR/diagnostic"; exit 1; }
            case "${'$'}TOKEN" in ''|*[!a-f0-9]*) exit 10 ;; esac
            [ "${'$'}{#TOKEN}" -eq 32 ] || exit 10
            armed() { [ "${'$'}(cat "${'$'}DIR/enabled" 2>/dev/null)" = "${'$'}TOKEN" ]; }
            armed || exit 0
            exec 9>"${'$'}DIR/watchdog.lock" || fail LOCK_OPEN_FAILED
            # Android mksh 默认关闭 exec 创建的高位 FD；显式复制，才会传给 flock。
            /system/bin/flock -x 9 9>&9 || fail LOCK_FAILED
            armed || exit 0
            # setsid 只脱离终端；若 ROOT 进程仍继承 APP cgroup，只迁移守护自身。
            case "${'$'}(cat /proc/${'$'}${'$'}/cgroup)" in
                *"/uid_$uid/"*)
                    [ -w /sys/fs/cgroup/cgroup.procs ] || fail CGROUP_FAILED
                    printf '%s\n' "${'$'}${'$'}" > /sys/fs/cgroup/cgroup.procs || fail CGROUP_FAILED
                    case "${'$'}(cat /proc/${'$'}${'$'}/cgroup)" in *"/uid_$uid/"*) fail CGROUP_FAILED ;; esac
                    ;;
            esac
            START_TICKS="${'$'}(awk '{print ${'$'}22}' /proc/${'$'}${'$'}/stat)"
            [ -n "${'$'}START_TICKS" ] || fail IDENTITY_FAILED
            cleanup() {
                for slot in "${'$'}DIR/heartbeat" "${'$'}DIR/heartbeat.alt"; do
                    current="${'$'}(cat "${'$'}slot" 2>/dev/null)"
                    case "${'$'}current" in "${'$'}TOKEN ${'$'}${'$'} ${'$'}START_TICKS "*) : > "${'$'}slot" ;; esac
                done
            }
            trap cleanup EXIT
            printf 'RUNNING\n' > "${'$'}DIR/diagnostic"
            current_pid() {
                for candidate in ${'$'}(/system/bin/pidof com.crawler.executor 2>/dev/null); do
                    owner="${'$'}(awk '/^Uid:/{print ${'$'}2; exit}' /proc/${'$'}candidate/status 2>/dev/null)"
                    if [ "${'$'}owner" = '$uid' ]; then printf '%s' "${'$'}candidate"; return; fi
                done
            }
            # 无障碍可能先于 sticky 重建 APP 进程；PID 变化也必须恢复任务服务。
            last_pid='$appPid'
            last_attempt=0
            failures=0
            retry_at=0
            slot_index=0
            while armed; do
                now="${'$'}(date +%s)"
                if [ "${'$'}slot_index" = 0 ]; then slot="${'$'}DIR/heartbeat"; slot_index=1; else slot="${'$'}DIR/heartbeat.alt"; slot_index=0; fi
                printf '%s %s %s %s\n' "${'$'}TOKEN" "${'$'}${'$'}" "${'$'}START_TICKS" "${'$'}now" > "${'$'}slot" || fail HEARTBEAT_FAILED
                app_pid="${'$'}(current_pid)"
                if { [ -z "${'$'}app_pid" ] || [ "${'$'}app_pid" != "${'$'}last_pid" ]; } && [ "${'$'}now" -ge "${'$'}retry_at" ]; then
                    armed || break
                    if [ "${'$'}((now - last_attempt))" -ge 30 ]; then failures=0; fi
                    failures="${'$'}((failures + 1))"
                    last_attempt="${'$'}now"
                    if /system/bin/timeout -k 2 6 /system/bin/am start-foreground-service --user $user -n com.crawler.executor/.TaskLoopService -a $RECOVER_ACTION --es watchdogToken "${'$'}TOKEN" >/dev/null 2>&1; then
                        last_pid="${'$'}(current_pid)"
                    fi
                    case "${'$'}failures" in 1) delay=2 ;; 2) delay=4 ;; 3) delay=8 ;; 4) delay=16 ;; *) delay=30 ;; esac
                    retry_at="${'$'}((now + delay))"
                fi
                sleep 2
            done
        """.trimIndent() + "\n"
    }

    private fun freshAck(dir: File, token: String): Boolean =
        listOf("heartbeat", "heartbeat.alt").any { freshAckSlot(dir, token, it) }

    private fun freshAckSlot(dir: File, token: String, name: String): Boolean = runCatching {
        if (readToken(dir) != token) return@runCatching false
        val fields = File(dir, name).readText().trim().split(' ')
        if (fields.size != 4 || fields[0] != token) return@runCatching false
        // PID + start ticks 是进程身份；本实现从不依据 PID 执行 kill。
        if ((fields[1].toLongOrNull() ?: 0) <= 0 || (fields[2].toLongOrNull() ?: 0) <= 0) {
            return@runCatching false
        }
        val time = fields[3].toLongOrNull()?.times(1000) ?: return@runCatching false
        System.currentTimeMillis() - time in 0..ACK_FRESH_MS
    }.getOrDefault(false)

    private fun failureReason(dir: File): String = when (runCatching {
        File(dir, "diagnostic").readText().trim()
    }.getOrNull()) {
        "LOCK_OPEN_FAILED", "LOCK_FAILED" -> "系统文件锁不可用"
        "CGROUP_FAILED" -> "无法将守护移出 APP 进程组"
        "IDENTITY_FAILED" -> "无法核验守护进程身份"
        "HEARTBEAT_FAILED" -> "无法写入守护心跳"
        "RUNNING" -> "无法读取守护心跳"
        "SU_UNAVAILABLE" -> "找不到 su，请检查 ROOT 环境"
        "ROOT_REJECTED" -> "ROOT 请求被拒绝，请检查超级用户授权"
        "ROOT_TIMEOUT", "ROOT_EXPIRED" -> "ROOT 请求超时，请检查超级用户授权"
        "TOOLS_MISSING" -> "系统缺少守护所需的命令"
        "ROOT_LAUNCH_FAILED" -> "ROOT 未确认守护启动命令"
        "STARTING" -> "ROOT 已响应，但守护启动未完成"
        else -> "守护未响应，请检查运行诊断"
    }

    private fun readToken(dir: File): String? = runCatching {
        File(dir, "enabled").readText().trim().takeIf { tokenPattern.matches(it) }
    }.getOrNull()

    private fun directory(context: Context) = File(context.filesDir, "root_watchdog")
    private fun shouldWatch(context: Context): Boolean =
        context.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("desiredRunning", false) &&
            Config.load(context.getSharedPreferences("config", Context.MODE_PRIVATE)).rootWatchdog

    private fun newToken() = UUID.randomUUID().toString().replace("-", "")
    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private fun writeAtomic(target: File, text: String) {
        val temp = File.createTempFile("write-", ".tmp", target.parentFile)
        try {
            FileOutputStream(temp).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            check(temp.renameTo(target)) { "无法保存守护状态" }
        } finally {
            temp.delete()
        }
    }
}
