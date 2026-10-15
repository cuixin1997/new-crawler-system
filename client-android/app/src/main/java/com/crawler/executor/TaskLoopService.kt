package com.crawler.executor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 拉模式主循环（前台服务常驻）：登录 → 轮询 Task.Pull 认领跟任务 → 顺带拉其下级任务 →
 * 确保脚本包最新（Script.Pull 热更新）→ 能力就绪检查 → Python 执行 → 日志/结果回报。
 */
class TaskLoopService : Service() {

    companion object {
        private const val CHANNEL_ID = "executor"
        private const val NOTIF_ID = 1
        const val ACTION_START = "com.crawler.executor.START"
        const val ACTION_STOP = "com.crawler.executor.STOP"

        @Volatile
        var running = false
            private set

        fun start(context: Context) {
            context.startForegroundService(Intent(context, TaskLoopService::class.java).setAction(ACTION_START))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TaskLoopService::class.java).setAction(ACTION_STOP))
        }
    }

    private lateinit var store: ScriptStore
    private val loopFlag = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        Capability.init(this)
        store = ScriptStore(this)
        HookReceiver.start()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                loopFlag.set(false)
                running = false
                HookReceiver.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            else -> {
                startForeground(NOTIF_ID, notify("执行器运行中"))
                if (loopFlag.compareAndSet(false, true)) {
                    thread(name = "task-loop") { loop() }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        loopFlag.set(false)
        running = false
        HookReceiver.stop()
        super.onDestroy()
    }

    // ---------------- 主循环 ----------------

    private fun loop() {
        running = true
        val cfg = Config.load(getSharedPreferences("config", MODE_PRIVATE))
        val device = cfg.deviceName.ifBlank { cfg.username }
        val client = CloudClient(cfg.serverUrl)
        ExecutorState.update { it.copy(running = true, status = "登录中…") }
        var failStreak = 0
        while (loopFlag.get()) {
            try {
                if (client.token.isEmpty()) {
                    client.login(cfg.username, cfg.password)
                    ExecutorState.log("已登录：${cfg.username}（设备 $device）")
                    ExecutorState.update { it.copy(status = "已连接，等待任务") }
                }
                var didWork = false
                for (id in cfg.taskIdList()) {
                    if (!loopFlag.get()) break
                    didWork = didWork or pullAndRun(client, device, id)
                }
                failStreak = 0
                if (loopFlag.get()) {
                    Thread.sleep(if (didWork) 200L else cfg.pollSeconds * 1000L)
                }
            } catch (e: Exception) {
                failStreak++
                val wait = minOf(30_000L, 1000L * (1L shl minOf(failStreak, 5)))
                ExecutorState.log("出错：${e.message}，${wait / 1000}s 后重试")
                ExecutorState.update { it.copy(status = "出错：${e.message}") }
                client.resetToken() // 触发重新登录（token 过期/服务重启都会走这里）
                if (loopFlag.get()) Thread.sleep(wait)
            }
        }
    }

    /** 认领一个任务并执行；跟任务跑完顺带轮询它名下可执行的下级任务。返回是否干了活 */
    private fun pullAndRun(client: CloudClient, device: String, taskId: Long): Boolean {
        val resp = client.pull(taskId, device)
        var worked = false
        if (resp.optBoolean("claimed")) {
            runTask(client, device, resp.getJSONObject("task"))
            worked = true
        }
        val kids = runCatching { client.children(taskId) }.getOrNull() ?: return worked
        for (i in 0 until kids.length()) {
            if (!loopFlag.get()) break
            val childTaskId = kids.getJSONObject(i).getLong("taskId")
            val r2 = client.pull(childTaskId, device)
            if (r2.optBoolean("claimed")) {
                runTask(client, device, r2.getJSONObject("task"))
                worked = true
            }
        }
        return worked
    }

    // ---------------- 单任务执行 ----------------

    private fun runTask(client: CloudClient, device: String, task: JSONObject) {
        val taskId = task.getLong("taskId")
        val bizCode = task.optString("bizCode")
        val name = task.optString("name", "")
        val timeout = task.optInt("timeoutSeconds", 600)
        ExecutorState.update { it.copy(currentTask = "#$taskId $name", status = "执行中") }
        ExecutorState.log("开始任务：#$taskId $name（业务 $bizCode，超时 ${timeout}s）")
        val buffer = LogBuffer { lines -> runCatching { client.addLog(taskId, lines, device) } }
        var status = "fail"
        var message = ""
        try {
            val meta = ensureScript(client, bizCode)
                ?: error("业务 $bizCode 没有可用的脚本包（云端 Script.Pull 失败）")
            val versionLine = "脚本版本：$bizCode v${meta.optInt("version")}"
            ExecutorState.log(versionLine)
            buffer.add(versionLine)
            val language = meta.optString("language", "python")
            if (language != "python") error("暂不支持的语言：$language")
            val caps = meta.optJSONArray("capabilities")?.toSet() ?: emptySet()
            for (cap in caps) {
                val (ready, reason) = Capability.isReady(this, cap)
                if (!ready) error("能力「${Capability.label(cap)}」未就绪：$reason（脚本包声明：$caps）")
            }
            val paramsJson = task.optJSONObject("params")?.toString() ?: "{}"
            val ctx = RunContext(taskId, bizCode, paramsJson, timeout, caps) { line ->
                ExecutorState.log(line)
                buffer.add(line)
            }
            val r = PyRunner.runTask(store.scriptDir(bizCode), store.rootDir(), meta.optString("entry", "main.py"), ctx, timeout)
            if (r.optBoolean("ok")) {
                status = "success"
                message = r.optString("result").take(900)
            } else {
                message = r.optString("error").take(900)
            }
        } catch (e: Exception) {
            message = (e.message ?: e.toString()).take(900)
        } finally {
            buffer.flush()
        }
        runCatching { client.report(taskId, status, message, device) }
        ExecutorState.log("任务结束：#$taskId $status${if (message.isNotEmpty()) " — ${message.take(150)}" else ""}")
        ExecutorState.update {
            it.copy(
                currentTask = "",
                status = "空闲，等待任务",
                taskOk = it.taskOk + if (status == "success") 1 else 0,
                taskFail = it.taskFail + if (status != "success") 1 else 0,
            )
        }
    }

    /** 确保脚本包为云端最新（热更新），meta 变更（能力声明等）无版本也刷新；返回本地 meta */
    private fun ensureScript(client: CloudClient, bizCode: String): JSONObject? {
        val resp = client.scriptPull(bizCode, store.versionOf(bizCode))
        if (resp.optBoolean("updated")) store.save(bizCode, resp.getJSONObject("script"))
        else store.refreshMeta(bizCode, resp)
        return store.meta(bizCode)
    }

    // ---------------- 杂项 ----------------

    private fun JSONArray.toSet(): Set<String> =
        (0 until length()).map { getString(it) }.toSet()

    private fun notify(text: String): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "执行器", NotificationManager.IMPORTANCE_LOW),
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("爬虫执行器")
            .setContentText(text)
            .setOngoing(true)
            .build()
    }
}

/** 脚本日志缓冲：攒批上报 Task.AddLog（服务端单次上限 100 条，这里 50 条/批，1.5s 或满批冲刷） */
class LogBuffer(private val flusher: (List<String>) -> Unit) {

    private val buf = mutableListOf<String>()
    private var lastFlush = System.currentTimeMillis()

    @Synchronized
    fun add(line: String) {
        buf.add(line.take(2000))
        if (buf.size >= 50 || System.currentTimeMillis() - lastFlush >= 1500) flushLocked()
    }

    @Synchronized
    fun flush() = flushLocked()

    private fun flushLocked() {
        if (buf.isEmpty()) return
        val lines = buf.toList()
        buf.clear()
        lastFlush = System.currentTimeMillis()
        try {
            flusher(lines)
        } catch (_: Exception) {
            // 云端日志失败不影响任务执行
        }
    }
}
