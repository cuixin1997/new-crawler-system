package com.crawler.executor

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Connection ownership is independent of ROOT preparation, Python and task execution. */
internal class DevicePresence(
    private val client: CloudClient,
    private val username: String,
    private val password: String,
    private val device: String,
    private val active: () -> Boolean,
    private val notify: (Boolean, String) -> Unit,
    private val onHeartbeat: (TaskCallGuard) -> Unit = {},
    private val intervalMillis: Long = 15_000,
    private val timeoutMillis: Long = 10_000,
) : AutoCloseable {
    private val live = AtomicBoolean(false)
    private val lock = Any()
    private var worker: Thread? = null
    @Volatile private var confirmedAt = 0L
    @Volatile var rejected = false
        private set

    fun isOnline(): Boolean = live.get() && active() && client.token.isNotEmpty() && confirmedAt != 0L &&
        System.nanoTime() - confirmedAt < 45_000_000_000L

    private fun publish(online: Boolean, message: String) = synchronized(lock) {
        if (live.get() && active()) {
            confirmedAt = if (online) System.nanoTime() else 0L
            notify(online, message)
        }
    }

    fun start() {
        check(live.compareAndSet(false, true)) { "Device presence already started" }
        worker = thread(name = "device-presence", isDaemon = true) {
            var failures = 0
            while (live.get() && active()) {
                try {
                    val guard = TaskCallGuard({ live.get() && active() },
                        System.nanoTime() + timeoutMillis * 1_000_000)
                    if (client.token.isEmpty()) {
                        publish(false, "正在登录平台…")
                        client.login(username, password, guard)
                    }
                    guard.check()
                    client.deviceSync(device, guard = guard)
                    guard.check()
                    rejected = false
                    publish(true, "已登录，设备在线")
                    // Optional metadata work must schedule independently and never change connection success.
                    runCatching { onHeartbeat(guard) }
                    failures = 0
                } catch (_: InterruptedException) { break }
                catch (failure: Exception) {
                    if (!live.get() || !active()) break
                    rejected = failure is CloudApiException && failure.code in setOf(400, 403)
                    publish(false, when {
                        failure is CloudApiException && failure.code == 401 -> "登录失效，正在重新登录"
                        failure is CloudApiException && failure.code == 403 -> "设备接入被拒绝，请检查云端设备状态"
                        failure is CloudApiException && failure.code == 400 -> "登录或设备配置有误，请检查账号和设备配置"
                        else -> "平台连接失败，正在重试"
                    })
                    failures++
                }
                try { Thread.sleep(if (failures == 0) intervalMillis else minOf(intervalMillis, 1000L * minOf(failures, 5))) }
                catch (_: InterruptedException) { break }
            }
        }
    }

    override fun close() {
        synchronized(lock) { live.set(false); confirmedAt = 0L }
        worker?.interrupt()
    }
}
