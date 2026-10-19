package com.crawler.executor

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException

/** 启动准备和手动按钮共用；必须在后台线程调用，ROOT 设置操作串行执行。 */
object RootAccessibility {
    private const val ROOT_TIMEOUT_MS = 20_000L
    private const val CONNECT_TIMEOUT_MS = 10_000L
    private const val ROOT_OK = "CX_A11Y_ROOT_OK"
    private const val SETTINGS_OK = "CX_A11Y_SETTINGS_OK"
    private const val EXPIRED = "CX_A11Y_EXPIRED"

    data class Result(val connected: Boolean, val message: String)

    @Synchronized
    fun enable(context: Context): Result {
        check(Looper.myLooper() != Looper.getMainLooper()) { "ROOT 授权必须在后台线程执行" }
        if (AccessibilityBridge.ready(context).first) {
            return Result(true, "无障碍服务已连接，无需重复开启")
        }

        // Android UID 每 100000 为一个用户。与本 APP 的 Settings.Secure 读取使用同一用户，
        // 避免在分身/工作资料内运行时改到主用户的无障碍列表。
        val androidUser = Process.myUid() / 100_000
        val component = ComponentName(context, AccessibilityBridge::class.java)
        val expiresAt = (System.currentTimeMillis() + ROOT_TIMEOUT_MS) / 1000
        val script = enableScript(androidUser, component.flattenToString(), component.flattenToShortString(), expiresAt)
        val process = try {
            ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        } catch (_: IOException) {
            return Result(false, "无法调用 su，请先在 ROOT 管理器的超级用户列表允许本 APP，确认 ROOT 环境后重试（部分管理器会向未授权 APP 隐藏 su）")
        } catch (_: SecurityException) {
            return Result(false, "系统拒绝运行 su，请检查 ROOT 管理器是否允许本 APP")
        }

        // 持续排空管道，最多保留 8 KiB 诊断标记，防止子进程输出阻塞或无限占用内存。
        val captured = ByteArrayOutputStream()
        val reader = Thread({
            try {
                process.inputStream.use { input ->
                    val buffer = ByteArray(1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        synchronized(captured) {
                            val remaining = 8192 - captured.size()
                            if (remaining > 0) captured.write(buffer, 0, minOf(count, remaining))
                        }
                    }
                }
            } catch (_: IOException) {
                // 超时终止进程时，输入流也会关闭。
            }
        }, "root-accessibility-output").apply { isDaemon = true; start() }

        try {
            // 不使用 API 26 才加入的 Process.waitFor(timeout)，保持 Android 7/API 24 可用。
            val deadline = SystemClock.elapsedRealtime() + ROOT_TIMEOUT_MS
            var exitCode: Int? = null
            while (SystemClock.elapsedRealtime() < deadline) {
                exitCode = try { process.exitValue() } catch (_: IllegalThreadStateException) { null }
                if (exitCode != null) break
                Thread.sleep(100)
            }
            if (exitCode == null) {
                return Result(false, "ROOT 请求超时（20 秒），请在 ROOT 管理器允许本 APP 后重试；无障碍状态以本页连接状态为准")
            }
            reader.join(500)
            val output = synchronized(captured) { captured.toString("UTF-8") }
            val markers = output.lineSequence().map(String::trim).toSet()
            if (ROOT_OK in markers) RootMode.rootGranted()
            if (EXPIRED in markers) {
                return Result(false, "ROOT 授权已超过等待时间，本次未修改无障碍设置，请重试")
            }
            if (ROOT_OK !in markers) {
                return Result(false, "ROOT 授权被拒绝或未取得 root，请在 ROOT 管理器允许本 APP 后重试")
            }
            if (exitCode != 0 || SETTINGS_OK !in markers) {
                return Result(false, "已取得 ROOT，但无障碍设置写入或核对失败，请打开系统无障碍设置检查")
            }

            val connectDeadline = SystemClock.elapsedRealtime() + CONNECT_TIMEOUT_MS
            do {
                if (AccessibilityBridge.ready(context).first) {
                    return Result(true, "ROOT 开启成功，无障碍服务已连接")
                }
                Thread.sleep(200)
            } while (SystemClock.elapsedRealtime() < connectDeadline)
            return Result(false, "无障碍设置已写入，但服务在 10 秒内尚未连接；请打开系统无障碍设置检查开关或系统限制")
        } finally {
            process.destroy()
            if (Build.VERSION.SDK_INT >= 26 && process.isAlive) process.destroyForcibly()
            try { process.inputStream.close() } catch (_: IOException) { }
        }
    }

    private fun enableScript(androidUser: Int, fullComponent: String, shortComponent: String, expiresAt: Long): String {
        // 参数仅来自本 APP 的 UID 与 ComponentName，不接受脚本/用户传入的 shell 文本。
        require(androidUser >= 0 && expiresAt > 0)
        val safeComponent = Regex("[A-Za-z0-9_./]+")
        require(safeComponent.matches(fullComponent) && safeComponent.matches(shortComponent))
        return """
            [ "${'$'}(id -u)" = "0" ] || exit 10
            printf '$ROOT_OK\n'
            expires_at=$expiresAt
            check_expiry() {
                now="${'$'}(date +%s)" || exit 26
                case "${'$'}now" in ''|*[!0-9]*) exit 26 ;; esac
                if [ "${'$'}now" -ge "${'$'}expires_at" ]; then
                    printf '$EXPIRED\n'
                    exit 11
                fi
            }
            check_expiry
            android_user=$androidUser
            enabled="${'$'}(settings --user "${'$'}android_user" get secure enabled_accessibility_services)" || exit 20
            [ "${'$'}enabled" != "null" ] || enabled=''
            case ":${'$'}enabled:" in
              *":$fullComponent:"*|*":$shortComponent:"*) merged="${'$'}enabled" ;;
              *)
                if [ -n "${'$'}enabled" ]; then
                  merged="${'$'}enabled:$fullComponent"
                else
                  merged='$fullComponent'
                fi
                ;;
            esac
            check_expiry
            settings --user "${'$'}android_user" put secure enabled_accessibility_services "${'$'}merged" || exit 21
            settings --user "${'$'}android_user" put secure accessibility_enabled 1 || exit 22
            actual="${'$'}(settings --user "${'$'}android_user" get secure enabled_accessibility_services)" || exit 23
            [ "${'$'}actual" = "${'$'}merged" ] || exit 24
            [ "${'$'}(settings --user "${'$'}android_user" get secure accessibility_enabled)" = "1" ] || exit 25
            printf '$SETTINGS_OK\n'
        """.trimIndent()
    }
}
