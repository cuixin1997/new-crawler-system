package com.crawler.executor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
        const val ACTION_BOOT_START = "com.crawler.executor.BOOT_START"
        const val ACTION_RECOVER = "com.crawler.executor.RECOVER"
        private const val ACTION_OPTIONS = "com.crawler.executor.OPTIONS"
        const val ACTION_STOP = "com.crawler.executor.STOP"

        @Volatile
        var running = false
            private set

        fun start(context: Context) {
            startService(context, ACTION_START)
        }

        fun startAtBoot(context: Context) {
            startService(context, ACTION_BOOT_START)
        }

        private fun startService(context: Context, action: String) {
            setDesiredRunning(context, true)
            val intent = Intent(context, TaskLoopService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            setDesiredRunning(context, false)
            RootWatchdog.disarm(context.applicationContext)
            ExecutorState.update { it.copy(watchdogStatus = RootWatchdog.status()) }
            context.startService(Intent(context, TaskLoopService::class.java).setAction(ACTION_STOP)
                .putExtra("intentRecorded", true))
        }

        fun refreshOptions(context: Context) {
            if (!Config.load(context.getSharedPreferences("config", Context.MODE_PRIVATE)).rootWatchdog) {
                RootWatchdog.disarm(context.applicationContext)
            }
            if (running) {
                context.startService(Intent(context, TaskLoopService::class.java).setAction(ACTION_OPTIONS))
            }
        }

        private fun setDesiredRunning(context: Context, desired: Boolean) {
            // STOP 必须在发 Intent 前落盘；意外退出后的旧恢复请求也要遵守用户的停止操作。
            context.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit()
                .putBoolean("desiredRunning", desired).commit()
        }

        private fun desiredRunning(context: Context): Boolean =
            context.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("desiredRunning", false)
    }

    private lateinit var store: ScriptStore
    private val mainHandler = Handler(Looper.getMainLooper())
    private val loopFlag = AtomicBoolean(false)
    @Volatile private var loopThread: Thread? = null
    private var restartAfterStop = false
    private var restartPrepareAccessibility = false
    private lateinit var overlay: ExecutorOverlay
    private var overlayVisible = false
    private val statusTick = object : Runnable {
        override fun run() {
            refreshOverlay()
            val status = RootWatchdog.status()
            if (ExecutorState.ui.value.watchdogStatus != status) {
                ExecutorState.update { it.copy(watchdogStatus = status) }
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Capability.init(this)
        store = ScriptStore(this)
        HookRegistry.open(filesDir, HookRegistry.scopeOf(Config.load(getSharedPreferences("config", MODE_PRIVATE))))
        overlay = ExecutorOverlay(this) { ExecutorStartup.stop(this) }
        HookReceiver.start()
        mainHandler.post(statusTick)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // 公开 stop() 已记录意图；不能由排队的旧 STOP 覆盖更晚 start() 写入的 true。
                if (!intent.getBooleanExtra("intentRecorded", false)) setDesiredRunning(this, false)
                RootWatchdog.disarm(applicationContext)
                restartAfterStop = false
                loopFlag.set(false)
                running = false
                loopThread?.interrupt()
                ExecutorState.update {
                    it.copy(running = false, status = if (loopThread != null) "正在停止，等待当前任务退出" else "已停止")
                }
                if (loopThread == null) finishStop()
                return START_NOT_STICKY
            }

            ACTION_OPTIONS -> {
                if (running) {
                    refreshOverlay()
                    val cfg = Config.load(getSharedPreferences("config", MODE_PRIVATE))
                    RootWatchdog.sync(applicationContext, cfg.rootWatchdog)
                } else stopSelf(startId)
                return if (running) START_STICKY else START_NOT_STICKY
            }

            else -> {
                val recoveryToken = intent?.getStringExtra("watchdogToken")
                if (!desiredRunning(this) || (intent?.action == ACTION_RECOVER &&
                        (recoveryToken == null || !RootWatchdog.isArmed(this, recoveryToken)))) {
                    if (!running) stopSelf(startId)
                    return if (running) START_STICKY else START_NOT_STICKY
                }
                // Android 15 不允许 BOOT_COMPLETED 启动 dataSync；自动化执行器使用已声明用途的
                // specialUse，保持用户配置的 UI 自动化/HOOK 通道，较旧系统继续用 dataSync。
                val notification = notify("执行器运行中")
                when {
                    Build.VERSION.SDK_INT >= 34 -> startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    Build.VERSION.SDK_INT >= 29 -> startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    else -> startForeground(NOTIF_ID, notification)
                }
                val prepareAccessibility = intent?.action != ACTION_START &&
                    Config.load(getSharedPreferences("config", MODE_PRIVATE)).autoRootAccessibility
                if (loopThread == null) {
                    startLoop(prepareAccessibility)
                } else if (!loopFlag.get()) {
                    // 停止中的网络请求/脚本可能尚未退出。先等旧循环结束，避免同时登录和领任务。
                    restartAfterStop = true
                    restartPrepareAccessibility = prepareAccessibility
                    ExecutorState.update { it.copy(status = "正在停止，完成后重新启动") }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        restartAfterStop = false
        loopFlag.set(false)
        running = false
        loopThread?.interrupt()
        loopThread = null
        mainHandler.removeCallbacks(statusTick)
        overlay.hide()
        overlayVisible = false
        HookReceiver.stop()
        ExecutorState.update {
            it.copy(running = false, preparing = false,
                status = if (it.status.startsWith("无法启动：")) it.status else "已停止")
        }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay.hide()
        overlayVisible = false
        refreshOverlay()
    }

    private fun refreshOverlay() {
        val show = Config.load(getSharedPreferences("config", MODE_PRIVATE)).showOverlay &&
            (running || ExecutorState.ui.value.preparing)
        if (show && android.provider.Settings.canDrawOverlays(this)) {
            if (!overlayVisible) overlayVisible = overlay.show()
            if (overlayVisible) overlay.update(ExecutorState.ui.value)
        } else if (overlayVisible) {
            overlay.hide()
            overlayVisible = false
        }
    }

    // ---------------- 主循环 ----------------

    private fun startLoop(prepareAccessibility: Boolean = false) {
        restartAfterStop = false
        HookReceiver.start()
        loopFlag.set(true)
        running = true
        ExecutorState.update {
            it.copy(running = true, preparing = prepareAccessibility,
                status = if (prepareAccessibility) "正在恢复无障碍…" else "初始化 Python…")
        }
        loopThread = thread(start = false, name = "task-loop") {
            val worker = Thread.currentThread()
            try {
                loop(prepareAccessibility)
            } finally {
                mainHandler.post {
                    // onDestroy 后退出的旧线程不能覆盖后来创建的服务状态。
                    if (loopThread === worker) {
                        loopThread = null
                        loopFlag.set(false)
                        running = false
                        if (restartAfterStop) startLoop(restartPrepareAccessibility) else finishStop()
                    }
                }
            }
        }.also { it.start() }
    }

    private fun finishStop() {
        HookReceiver.stop()
        ExecutorState.update {
            it.copy(running = false, preparing = false, currentTask = "",
                status = if (it.status.startsWith("无法启动：")) it.status else "已停止")
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun loop(prepareAccessibility: Boolean) {
        try {
            val cfg = Config.load(getSharedPreferences("config", MODE_PRIVATE))
            // The Service can survive a stop/start hand-off while the account or subscription changes.
            store = ScriptStore(this)
            HookRegistry.open(filesDir, HookRegistry.scopeOf(cfg))
            require(cfg.serverUrl.isNotBlank() && cfg.username.isNotBlank() && cfg.taskIdList().isNotEmpty()) {
                "请先填写服务器、账号和跟任务编号"
            }
            if (prepareAccessibility) {
                // 先进入前台服务保持进程，再等待首次 ROOT 授权和真实无障碍连接。
                val result = RootAccessibility.enable(applicationContext)
                if (!loopFlag.get()) return
                ExecutorState.log(result.message)
                ExecutorState.update { it.copy(preparing = false, rootResult = result) }
                check(result.connected) { result.message }
            }
            if (!loopFlag.get()) return
            RootMode.awaitReady(applicationContext)
            if (!loopFlag.get()) return
            RootWatchdog.sync(applicationContext, cfg.rootWatchdog)
            val device = cfg.deviceName.ifBlank { cfg.username }
            val client = CloudClient(cfg.serverUrl)
            ExecutorState.update { it.copy(running = true, status = "初始化 Python…") }
            var failStreak = 0
            while (loopFlag.get()) {
                try {
                    // 前台服务可在 Activity 从未打开时由系统冷重启，必须在工作线程自行初始化。
                    PyRunner.init(applicationContext)
                    if (PyRunner.isBusy()) {
                        ExecutorState.update { it.copy(status = "超时脚本仍在运行，等待退出") }
                        Thread.sleep(1000L)
                        continue
                    }
                    ScriptBootstrap.restore(applicationContext, cfg, store)
                    if (client.token.isEmpty()) {
                        client.login(cfg.username, cfg.password)
                        ExecutorState.log("已登录：${cfg.username}（设备 $device）")
                        ExecutorState.update { it.copy(status = "已连接，等待任务") }
                    }
                    ScriptBootstrap.refresh(client, cfg, store)
                    if (PyRunner.isBusy()) continue
                    var didWork = false
                    for (id in cfg.taskIdList()) {
                        if (!loopFlag.get() || PyRunner.isBusy()) break
                        didWork = pullTree(client, device, id, 0, mutableSetOf()) || didWork
                    }
                    failStreak = 0
                    if (loopFlag.get()) Thread.sleep(if (didWork) 200L else cfg.pollSeconds * 1000L)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    failStreak++
                    val wait = minOf(30_000L, 1000L * (1L shl minOf(failStreak, 5)))
                    ExecutorState.log("出错：${e.message}，${wait / 1000}s 后重试")
                    ExecutorState.update { it.copy(status = "出错：${e.message}") }
                    client.resetToken() // token 过期/服务重启时重新登录
                    if (loopFlag.get()) try {
                        Thread.sleep(wait)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } catch (_: InterruptedException) {
            // 停止或取消开机准备，不作为启动故障报告。
        } catch (e: Exception) {
            if (!loopFlag.get()) return
            setDesiredRunning(this, false)
            RootWatchdog.disarm(applicationContext)
            ExecutorState.log("执行器无法启动：${e.message}")
            ExecutorState.update { it.copy(running = false, status = "无法启动：${e.message}") }
        }
    }

    /** 递归轮询跟任务 → 一级 → 二级；即使上级本轮未到期，也要寻找已登记的下级。 */
    private fun pullTree(client: CloudClient, device: String, taskId: Long, depth: Int,
                         visited: MutableSet<Long>): Boolean {
        if (!loopFlag.get() || PyRunner.isBusy() || !visited.add(taskId)) return false
        val resp = client.pull(taskId, device)
        var worked = false
        if (resp.optBoolean("claimed")) {
            runTask(client, device, resp.getJSONObject("task"))
            worked = true
        }
        if (depth >= 2 || !loopFlag.get() || PyRunner.isBusy()) return worked
        val kids = client.children(taskId)
        for (i in 0 until kids.length()) {
            if (!loopFlag.get() || PyRunner.isBusy()) break
            val childTaskId = kids.getJSONObject(i).getLong("taskId")
            worked = pullTree(client, device, childTaskId, depth + 1, visited) || worked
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
        val buffer = LogBuffer { lines -> client.addLog(taskId, lines, device) }
        var status = "fail"
        var message = ""
        try {
            val meta = ensureScript(client, bizCode)
                ?: error("业务 $bizCode 没有可用的脚本包（云端 Script.Pull 失败）")
            ScriptBootstrap.prepare(store, bizCode)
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
            val ctx = RunContext(
                taskId, bizCode, paramsJson, timeout, caps,
                onLog = { line ->
                    ExecutorState.log(line)
                    buffer.add(line)
                },
                onSpawn = { childName, childBiz, childParams, interval ->
                    client.spawn(taskId, device, childName, childBiz, childParams, interval)
                },
            )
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
        val report = runCatching { client.report(taskId, status, message, device) }
        report.onFailure {
            ExecutorState.log("任务 #$taskId 结果上报失败：${it.message}（云端可能按超时处理）")
            client.resetToken()
        }
        ExecutorState.log("任务结束：#$taskId $status${if (message.isNotEmpty()) " — ${message.take(150)}" else ""}")
        ExecutorState.update {
            it.copy(
                currentTask = "",
                status = if (loopFlag.get()) "空闲，等待任务" else "已停止",
                taskOk = it.taskOk + if (status == "success") 1 else 0,
                taskFail = it.taskFail + if (status != "success") 1 else 0,
            )
        }
    }

    /** 确保脚本包为云端最新（热更新），meta 变更（能力声明等）无版本也刷新；返回本地 meta */
    private fun ensureScript(client: CloudClient, bizCode: String): JSONObject? {
        return ScriptBootstrap.pull(client, store, bizCode)
    }

    // ---------------- 杂项 ----------------

    private fun JSONArray.toSet(): Set<String> =
        (0 until length()).map { getString(it) }.toSet()

    private fun notify(text: String): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "执行器", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
            else Notification.Builder(this)
        return builder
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
        } catch (e: Exception) {
            ExecutorState.log("${lines.size} 条任务日志上报失败：${e.message}")
        }
    }
}
