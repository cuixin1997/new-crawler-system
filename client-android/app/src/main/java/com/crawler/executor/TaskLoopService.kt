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
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * 前台服务常驻：独立登录/心跳 → 同步云端业务范围 → 逐项认领到期任务 →
 * 确保脚本包最新（Script.Pull 热更新）→ 能力就绪检查 → Python 执行 → 日志/结果回报。
 */
class TaskLoopService : Service() {

    private val gateLogKeys = mutableMapOf<Long, String>()
    private val capabilityWaits = mutableMapOf<String, String>()
    private val targetPreparationRetryAt = mutableMapOf<String, Long>()
    private val notificationKeys = ConcurrentHashMap.newKeySet<String>()
    private val cooldowns = TaskCooldownGate()
    private val cooldownProbeAt = mutableMapOf<String, Long>()
    private val admissionBindings = mutableMapOf<String, String>()
    private var admissionBindingGeneration = -1L
    private var allBoundTargets: Set<String>? = null
    private var lastDiscoveryNanos = 0L
    private val cooldownRefreshMillis = 15_000L
    private var pageHadCooldown = false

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

        fun start(context: Context, prepareAccessibility: Boolean = true) {
            startService(context, ACTION_START, prepareAccessibility)
        }

        fun startAtBoot(context: Context) {
            startService(context, ACTION_BOOT_START)
        }

        private fun startService(context: Context, action: String, prepareAccessibility: Boolean? = null) {
            setDesiredRunning(context, true)
            val intent = Intent(context, TaskLoopService::class.java).setAction(action)
            if (prepareAccessibility != null) intent.putExtra("prepareAccessibility", prepareAccessibility)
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
    @Volatile private var connectionConfig: Config? = null
    private var restartAfterStop = false
    private var restartPrepareAccessibility = false
    private lateinit var overlay: ExecutorOverlay
    private var overlayVisible = false
    @Volatile private var diagnosticTarget = ""
    @Volatile private var diagnosticCloudLog: AsyncTaskLog? = null
    private var diagnosticsSampler: ExecutorDiagnosticsSampler? = null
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
        diagnosticsSampler = ExecutorDiagnosticsSampler(this, { diagnosticTarget }, { ExecutorState.ui.value.taskRuntime }, { diagnosticCloudLog?.pendingLines() }) { sample, source ->
            // Gate at publication too: even the same app may now belong to a different task/run.
            ExecutorState.update {
                val current = it.taskRuntime
                if (sample.targetApp == diagnosticTarget && current?.taskId == source?.taskId && current?.runCount == source?.runCount)
                    it.copy(diagnostics = sample) else it
            }
        }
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
                    it.copy(running = false, connected = false, connectionStatus = "已停止",
                        status = if (loopThread != null) "正在停止，等待当前任务退出" else "已停止")
                }
                if (loopThread == null) finishStop()
                return START_NOT_STICKY
            }

            ACTION_OPTIONS -> {
                if (running) {
                    refreshOverlay()
                    val cfg = Config.load(getSharedPreferences("config", MODE_PRIVATE))
                    val old = connectionConfig
                    if (old != null && listOf(old.serverUrl, old.username, old.password, old.deviceName) !=
                        listOf(cfg.serverUrl, cfg.username, cfg.password, cfg.deviceName)) {
                        // Wait for the old task/connection loop to exit before logging in with new credentials.
                        restartAfterStop = true
                        restartPrepareAccessibility = cfg.autoRootAccessibility
                        loopFlag.set(false)
                        loopThread?.interrupt()
                        ExecutorState.update { it.copy(connected = false, connectionStatus = "连接配置已更新，正在重新登录",
                            status = "等待当前任务退出后重新连接") }
                    } else RootWatchdog.sync(applicationContext, cfg.rootWatchdog)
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
                val prepareAccessibility = intent?.getBooleanExtra("prepareAccessibility",
                    Config.load(getSharedPreferences("config", MODE_PRIVATE)).autoRootAccessibility)
                    ?: Config.load(getSharedPreferences("config", MODE_PRIVATE)).autoRootAccessibility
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
        diagnosticsSampler?.close()
        diagnosticsSampler = null
        diagnosticCloudLog = null
        diagnosticTarget = ""
        overlay.hide()
        overlayVisible = false
        if (!DeviceControlService.running) HookReceiver.stop()
        ExecutorState.update {
            it.copy(running = false, preparing = false, connected = false, connectionStatus = "已停止", taskRuntime = null,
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
            it.copy(running = true, preparing = false, connected = false, taskRuntime = null,
                connectionStatus = "正在登录平台…", status = "正在登录平台…")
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
        if (!DeviceControlService.running) HookReceiver.stop()
        ExecutorState.update {
            it.copy(running = false, preparing = false, connected = false, connectionStatus = "已停止", currentTask = "", taskRuntime = null,
                status = if (it.status.startsWith("无法启动：")) it.status else "已停止")
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun loop(prepareAccessibility: Boolean) {
        var presence: DevicePresence? = null
        try {
            resetAdmission()
            val cfg = Config.load(getSharedPreferences("config", MODE_PRIVATE))
            connectionConfig = cfg
            // The Service can survive a stop/start hand-off while the account or device changes.
            store = ScriptStore(this)
            HookRegistry.open(filesDir, HookRegistry.scopeOf(cfg))
            require(cfg.serverUrl.isNotBlank() && cfg.username.isNotBlank()) {
                "请先填写服务器和账号"
            }
            val device = cfg.deviceName.ifBlank { cfg.username }
            val client = ExecutorSession.client(cfg)
            DeviceControlService.start(applicationContext)
            val catalog = InstalledAppCatalog(applicationContext, client, device)
            val connection = DevicePresence(client, cfg.username, cfg.password, device, { loopFlag.get() },
                { online, message -> ExecutorState.update { it.copy(connected = online, connectionStatus = message) } },
                onHeartbeat = { catalog.schedule(it) })
            presence = connection
            connection.start()
            // ROOT/Python must never prevent authenticated registration and independent heartbeats.
            while (loopFlag.get() && !connection.isOnline()) {
                if (connection.rejected) ScriptBootstrap.revoke(applicationContext, cfg)
                Thread.sleep(200L)
            }
            if (!loopFlag.get()) return
            ExecutorState.log("设备已登录在线：$device")
            if (prepareAccessibility) ExecutorStartup.enableRootOnly(applicationContext)
            RootMode.awaitReady(applicationContext)
            if (!loopFlag.get()) return
            TargetAccountDetector.start(applicationContext)
            RootWatchdog.sync(applicationContext, cfg.rootWatchdog)
            RequestLimiter.init(applicationContext)
            ExecutorState.update { it.copy(running = true, status = "初始化 Python…") }
            var failStreak = 0
            var afterAt = 0L
            var afterId = 0L
            while (loopFlag.get()) {
                try {
                    if (!connection.isOnline()) {
                        if (connection.rejected) ScriptBootstrap.revoke(applicationContext, cfg)
                        ExecutorState.update { it.copy(connected = false, status = "等待平台连接恢复") }
                        Thread.sleep(500L)
                        continue
                    }
                    // 前台服务可在 Activity 从未打开时由系统冷重启，必须在工作线程自行初始化。
                    PyRunner.init(applicationContext)
                    if (PyRunner.isBusy()) {
                        ExecutorState.update { it.copy(status = "超时脚本仍在运行，等待退出") }
                        Thread.sleep(1000L)
                        continue
                    }
                    waitForCoolingTargets()
                    if (!loopFlag.get()) break
                    ScriptBootstrap.restore(applicationContext, cfg, store)
                    val sync = ScriptBootstrap.refresh(client, cfg, store, afterAt, afterId)
                    lastDiscoveryNanos = System.nanoTime()
                    val hints = TaskDiscoveryHints.parse(sync)
                    allBoundTargets = hints.allBoundTargets
                    allBoundTargets?.let {
                        cooldowns.retainApps(it)
                        cooldownProbeAt.keys.retainAll(it)
                        admissionBindings.keys.retainAll(it)
                    }
                    val bound = sync.getJSONArray("bizCodes").toSet()
                    capabilityWaits.keys.retainAll(bound)
                    afterAt = sync.optLong("afterAt")
                    afterId = sync.optLong("afterId")
                    if (PyRunner.isBusy()) continue
                    val ids = sync.getJSONArray("taskIds")
                    pageHadCooldown = false
                    allBoundTargets?.firstNotNullOfOrNull { app -> cooldowns.blocked(app, admissionBinding(app)) }
                        ?.let { showCooldown(it.app, it.remainingMillis) }
                    announceResumedCooldowns()
                    val scripts = TaskScriptPreflight({ loopFlag.get() && !PyRunner.isBusy() }) { business ->
                        ScriptBootstrap.prepareForTask(client, store, business,
                            TaskCallGuard({ loopFlag.get() }, System.nanoTime() + 30_000_000_000L))
                    }
                    val candidates = TaskCandidates.run(ids.length(), { ids.getLong(it) },
                        { loopFlag.get() && !PyRunner.isBusy() },
                        { pullCandidate(client, device, it, scripts, hints.targetsByTask[it]) }) { id, failure ->
                        if (failure is java.io.IOException || (failure is CloudApiException && failure.code == 401)) throw failure
                        ExecutorState.error("任务 $id 暂不可执行：${failure.message?.take(250)}；继续检查其他任务", failure)
                        ExecutorState.update { it.copy(status = "任务 $id 暂不可执行，继续检查其他任务") }
                    }
                    val didWork = candidates.didWork
                    if (sync.getJSONArray("bizCodes").length() == 0) {
                        diagnosticTarget = ""
                        ExecutorState.update { it.copy(status = "未绑定业务，等待云端绑定") }
                    }
                    else if (!didWork && !pageHadCooldown && candidates.failures == 0 && gateLogKeys.isEmpty() && capabilityWaits.isEmpty())
                        ExecutorState.update { it.copy(status = "已连接，等待绑定业务的到期任务") }
                    failStreak = 0
                    if (loopFlag.get()) {
                        var waitMillis = if (didWork || sync.optBoolean("hasMore") && !pageHadCooldown)
                            200L else cfg.pollSeconds * 1000L
                        if (pageHadCooldown) waitMillis = minOf(waitMillis, cooldownRefreshMillis)
                        Thread.sleep(waitMillis)
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    failStreak++
                    val wait = minOf(30_000L, 1000L * (1L shl minOf(failStreak, 5)))
                    ExecutorState.error("出错：${e.message}，${wait / 1000}s 后重试", e)
                    ExecutorState.update { it.copy(status = "出错：${e.message}") }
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
            ExecutorState.error("执行器无法启动：${e.message}", e)
            ExecutorState.update { it.copy(running = false, status = "无法启动：${e.message}") }
        } finally {
            resetAdmission()
            presence?.close()
        }
    }

    private fun resetAdmission() {
        cooldowns.clear()
        cooldownProbeAt.clear()
        admissionBindings.clear()
        allBoundTargets = null
        lastDiscoveryNanos = 0L
        pageHadCooldown = false
        admissionBindingGeneration = RequestLimiter.bindingGeneration()
        gateLogKeys.clear()
    }

    private fun admissionBinding(targetApp: String): String {
        val generation = RequestLimiter.bindingGeneration()
        if (generation != admissionBindingGeneration) {
            admissionBindings.clear()
            cooldowns.clear()
            cooldownProbeAt.clear()
            admissionBindingGeneration = generation
        }
        return admissionBindings.getOrPut(targetApp) { RequestLimiter.bindingFor(targetApp) }
    }

    private fun announceResumedCooldowns() {
        for (resumed in cooldowns.drainResumed()) {
            cooldownProbeAt.remove(resumed.app)
            ExecutorState.log("目标 APP ${resumed.app} 冷却已结束，恢复候选检查")
        }
    }

    private fun showCooldown(targetApp: String, remainingMillis: Long) {
        pageHadCooldown = true
        diagnosticTarget = targetApp
        val seconds = ((remainingMillis + 999L) / 1000L).coerceAtLeast(0)
        ExecutorState.update {
            if (it.currentTask.isEmpty()) it.copy(status = "请求冷却：剩余 ${seconds} 秒，暂停检查 $targetApp") else it
        }
    }

    /** A hint only skips work during a known wait; it never authorizes a claim. */
    private fun skipCachedCooldown(targetApp: String?): Boolean {
        if (targetApp.isNullOrBlank()) return false
        val wait = cooldowns.blocked(targetApp, admissionBinding(targetApp))
        announceResumedCooldowns()
        if (wait == null) return false
        val now = System.nanoTime()
        // One authoritative runtime/policy probe per target per refresh window.
        if (now >= (cooldownProbeAt[targetApp] ?: Long.MIN_VALUE)) {
            cooldownProbeAt[targetApp] = now + cooldownRefreshMillis * 1_000_000L
            return false
        }
        showCooldown(targetApp, wait.remainingMillis)
        return true
    }

    private fun deferCandidate(taskId: Long, limit: RequestLimitException) {
        if (limit.reason == "COOLDOWN" && limit.app.isNotBlank() && limit.retryAt > System.currentTimeMillis()) {
            // The account may have changed between throwing and observing the
            // limit. Never attach the previous account's cutoff to its replacement.
            val binding = RequestLimiter.bindingForAccount(limit.app, limit.account) ?: return
            if (binding.isNotBlank()) {
                if (cooldowns.defer(limit.app, binding, limit.retryAt)) {
                    val until = android.text.format.DateFormat.format("HH:mm:ss", limit.retryAt)
                    ExecutorState.log("目标 APP ${limit.app} 请求冷却，暂停候选检查至 $until；设备心跳继续")
                }
                cooldownProbeAt[limit.app] = System.nanoTime() + cooldownRefreshMillis * 1_000_000L
                cooldowns.blocked(limit.app, binding)?.let { showCooldown(limit.app, it.remainingMillis) }
                return
            }
        }
        val key = limit.notifyKey.ifBlank { "${limit.app}:${limit.reason}:${limit.retryAt}" }
        if (gateLogKeys.put(taskId, key) != key) ExecutorState.log("任务 #$taskId 暂缓领取：${limit.message}")
        ExecutorState.update { it.copy(status = "任务受限：${limit.reason}，继续检查其他任务") }
    }

    /** Fully cooling bound targets need no discovery pages until a bounded refresh or expiry. */
    private fun waitForCoolingTargets() {
        val targets = allBoundTargets?.takeIf { it.isNotEmpty() } ?: return
        while (loopFlag.get() && !Thread.currentThread().isInterrupted) {
            val waits = targets.map { app -> cooldowns.blocked(app, admissionBinding(app)) }
            announceResumedCooldowns()
            if (waits.any { it == null }) return
            val now = System.nanoTime()
            val refreshLeft = cooldownRefreshMillis - (now - lastDiscoveryNanos) / 1_000_000L
            val probeLeft = targets.minOf { ((cooldownProbeAt[it] ?: now) - now) / 1_000_000L }
            val remaining = minOf(refreshLeft, probeLeft, waits.filterNotNull().minOf { it.remainingMillis })
            if (remaining <= 0L) return
            val first = waits.first()!!
            showCooldown(first.app, first.remainingMillis)
            Thread.sleep(minOf(100L, remaining))
        }
    }

    /** Candidates are selected by the cloud using each task's own business binding. */
    private fun pullCandidate(client: CloudClient, device: String, taskId: Long, scripts: TaskScriptPreflight,
                              hintedTargetApp: String? = null): Boolean {
        if (!loopFlag.get() || PyRunner.isBusy()) return false
        // Missing/invalid/legacy hints always use the authoritative runtime path.
        if (skipCachedCooldown(hintedTargetApp)) return false
        val runtime = client.runtimeConfig(taskId,
            TaskCallGuard({ loopFlag.get() }, System.nanoTime() + 30_000_000_000L))
        if (!loopFlag.get()) return false
        val bizCode = runtime.getString("bizCode")
        diagnosticTarget = runtime.optString("targetApp")
        val meta = scripts.prepare(bizCode)
        val missing = meta.optJSONArray("capabilities")?.toSet().orEmpty().mapNotNull { cap ->
            val (ready, reason) = Capability.isReady(this, cap)
            if (ready) null else "${Capability.label(cap)}：$reason"
        }.joinToString("；")
        if (missing.isNotEmpty()) {
            if (capabilityWaits.put(bizCode, missing) != missing) ExecutorState.log("业务 $bizCode 等待能力：$missing")
            ExecutorState.update { it.copy(status = "设备在线，等待能力就绪：$missing") }
            return false
        }
        capabilityWaits.remove(bizCode)
        RequestLimiter.applyPolicy(runtime)
        val targetApp = runtime.optString("targetApp")
        TargetAccountDetector.prepare(targetApp)
        var mayPull = true
        var prepareTarget = false
        try {
            RequestLimiter.gateTask(targetApp) { loopFlag.get() }
            if (cooldowns.invalidate(targetApp)) {
                cooldownProbeAt.remove(targetApp)
                ExecutorState.log("目标 APP $targetApp 限制已解除，恢复候选检查")
            }
            if (gateLogKeys.remove(taskId) != null) ExecutorState.update {
                if (it.currentTask.isEmpty()) it.copy(status = "已连接，等待任务") else it
            }
        } catch (limit: RequestLimitException) {
            mayPull = false
            if (limit.reason == "COUNTER_NOT_READY" && targetApp.isNotBlank() &&
                System.nanoTime() >= (targetPreparationRetryAt[targetApp] ?: Long.MIN_VALUE)) {
                prepareTarget = try { !RequestLimiter.checkAppPreparation(targetApp) }
                    catch (_: RequestLimitException) { false }
                mayPull = prepareTarget
            }
            if (!mayPull) {
                deferCandidate(taskId, limit)
            }
        }
        if (!loopFlag.get()) return false
        var worked = false
        if (mayPull) {
            val deviceOwner = DeviceOperationArbiter.beginTask() ?: return false
            try {
            val accountBinding = RequestLimiter.bindingFor(targetApp)
            if (prepareTarget) {
                // One bounded attempt per target during backoff, under the same device exclusion as a task.
                targetPreparationRetryAt[targetApp] = System.nanoTime() + 30_000_000_000L
                ExecutorState.update { it.copy(status = "领取前等待目标应用与计量重新同步") }
                if (!TargetAppPreparation.prepare(this, targetApp, accountBinding) { loopFlag.get() }) return false
                RequestLimiter.gateTask(targetApp) { loopFlag.get() }
                targetPreparationRetryAt.remove(targetApp)
                gateLogKeys.remove(taskId)
            }
            // Recheck immediately before HTTP admission. Do not put quota into
            // the HTTP guard: a changed quota must not discard a successful claim response.
            try {
                RequestLimiter.gateTask(targetApp) { loopFlag.get() }
                RequestLimiter.checkIdentity(targetApp, accountBinding)
                if (RequestLimiter.bindingFor(targetApp) != accountBinding)
                    throw RequestLimitException(targetApp, "ACCOUNT_CHANGED")
            } catch (limit: RequestLimitException) {
                deferCandidate(taskId, limit)
                return false
            }
            val resp = client.pull(taskId, device, TaskCallGuard({ loopFlag.get() }, System.nanoTime() + 30_000_000_000L))
            if (resp.optBoolean("claimed")) {
                val claimedTask = resp.getJSONObject("task")
                DeviceOperationArbiter.taskStarted(deviceOwner, claimedTask.getLong("taskId"), claimedTask.optLong("runCount"))
                scripts.afterClaim()
                runTask(client, device, resp.getJSONObject("task"), targetApp, accountBinding, meta)
                worked = true
            }
            } finally { DeviceOperationArbiter.endTask(deviceOwner) }
        }
        return worked
    }

    // ---------------- 单任务执行 ----------------

    private fun runTask(client: CloudClient, device: String, task: JSONObject, targetApp: String, accountBinding: String, meta: JSONObject) {
        val taskId = task.getLong("taskId")
        val bizCode = task.optString("bizCode")
        val name = task.optString("name", "")
        val timeout = task.optInt("timeoutSeconds", 600)
        val runCount = task.optLong("runCount", 0)
        val taskLevel = task.optInt("level", -1)
        val parentTaskId = task.optLong("parentTaskId", 0)
        val limitFailure = AtomicReference<RequestLimitException?>(null)
        val resting = AtomicBoolean(false)
        val previousPhase = AtomicReference("preparing")
        val lease = if (task.optInt("progressWsPort") in 1..65535) TaskLeaseState(timeout) else null
        diagnosticTarget = targetApp
        ExecutorState.update {
            it.copy(currentTask = "#$taskId $name", status = "执行中", taskRuntime = TaskRuntimeSnapshot(
                taskId, name, bizCode, runCount, taskLevel, meta.optInt("version"), targetApp,
                startedNanos = System.nanoTime(), statusChannel = if (lease == null) "disabled" else "connecting",
            ))
        }
        ExecutorState.log("开始任务：#$taskId $name（业务 $bizCode，超时 ${timeout}s）")
        val buffer = AsyncTaskLog("$taskId-$runCount", { loopFlag.get() }, { lines, guard ->
            client.addLog(taskId, lines, device, runCount, guard)
        })
        diagnosticCloudLog = buffer
        fun taskLog(line: String) { ExecutorState.logTask(taskId, runCount, line); buffer.add(line) }
        val progress = TaskRunProgress(timeout, ::taskLog, leaseRemaining = lease?.let { { it.remainingMillis() } }, observe = { snapshot ->
            ExecutorState.updateTaskRuntime(taskId, runCount) {
                it.copy(stage = snapshot.stage, scrolls = snapshot.scrolls, records = snapshot.records,
                    confirmedUploads = snapshot.confirmedUploads, skippedUploads = snapshot.skippedUploads,
                    detailsCreated = snapshot.detailsCreated, detailsReused = snapshot.detailsReused,
                    lastAdvancedNanos = snapshot.lastAdvancedNanos)
            }
        })
        taskLog("[INFO] 执行开始：第 $runCount 次，级别 $taskLevel，超时 ${timeout}s")
        var status = "fail"
        var message = ""
        var statusChannel: TaskStatusChannel? = null
        try {
            if (lease != null) {
                val config = connectionConfig ?: error("执行器配置不可用")
                statusChannel = TaskStatusChannel(config.serverUrl, task.getInt("progressWsPort"), client, device, taskId, runCount, lease,
                    active = { loopFlag.get() }, onStatus = { channel, deadline ->
                        ExecutorState.updateTaskRuntime(taskId, runCount) { it.copy(statusChannel = channel, leaseDeadlineNanos = deadline) }
                    })
                statusChannel.start()
                check(statusChannel.awaitReady()) { "任务WS状态通道未就绪，未启动脚本" }
                taskLog("[INFO] 任务状态通道已就绪：每5秒回复执行阶段；按有效进展续期")
            }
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
            fun checkTaskIdentity() {
                try { RequestLimiter.checkIdentity(targetApp, accountBinding) }
                catch (failure: RequestLimitException) {
                    if (!IdentityRetry.transient(failure.reason)) limitFailure.set(failure)
                    throw failure
                }
            }
            fun awaitTaskIdentity() = IdentityRetry.run(
                active = { loopFlag.get() && lease?.expired() != true },
                deadline = { lease?.deadlineNanos() ?: Long.MAX_VALUE },
                waiting = { taskLog("[WARN] 目标账号识别暂不可用，等待同账号重新识别，最多8秒") },
                terminal = { limitFailure.set(it) }, check = ::checkTaskIdentity,
            )
            awaitTaskIdentity()
            val paramsJson = task.optJSONObject("params")?.toString() ?: "{}"
            val ctx = RunContext(
                taskId, bizCode, paramsJson, timeout, caps,
                onLog = { line ->
                    progress.activity()
                    taskLog(line)
                },
                onSpawn = { childName, childBiz, childParams, interval ->
                    client.spawn(taskId, device, childName, childBiz, childParams, interval, runCount)
                        .also { progress.detail(true); lease?.detail() }
                },
                runCount = runCount,
                level = taskLevel,
                parentTaskId = parentTaskId,
                onTaskList = { business, level, state, cursor, limit, guard ->
                    client.queryTasks(business, level, state, cursor, limit, guard).toString()
                },
                onDetailCreate = { detailId, parent, business, childName, params, sourceWord, guard ->
                    progress.phase("details")
                    lease?.progress("details",0,0)
                    client.createDetail(taskId, runCount, device, detailId, parent, business,
                        childName, params, sourceWord, guard).also { receipt ->
                            if (receipt.optLong("taskId") > 0) { progress.detail(receipt.optBoolean("created")); lease?.detail() }
                        }.toString()
                },
                onDataUpload = { data, resourceId, recordKey, sourceWord, sourceUrl, guard ->
                    progress.phase("uploading")
                    lease?.progress("uploading",0,0)
                    val uploadStart = System.nanoTime()
                    taskLog("[INFO] 正在上传采集结果：本批 ${data.length} 字符")
                    try {
                        client.uploadData(taskId, runCount, device, resourceId, recordKey, data, sourceWord, guard, sourceUrl).also { receipt ->
                            val confirmed = receipt.optBoolean("confirmed")
                            val skipped = receipt.optBoolean("skipped") && receipt.optString("reason") == "already_collected"
                            progress.upload(confirmed, skipped, recordKey)
                            if (confirmed || skipped) lease?.uploaded(recordKey)
                            val elapsed = (System.nanoTime() - uploadStart) / 1_000_000
                            taskLog(if (confirmed) "[SUCCESS] 上传确认：消息队列已确认，用时 ${elapsed}ms"
                                else if (skipped) "[INFO] 上传复用：资源已采集，用时 ${elapsed}ms"
                                else "[WARN] 上传返回未确认，请等待业务脚本重试")
                        }.toString()
                    } catch (failure: Exception) {
                        ExecutorState.error("任务 #$taskId 第 $runCount 次采集结果上传失败", failure)
                        taskLog("[ERROR] 采集结果上传失败：${failure.javaClass.simpleName}")
                        if (guard.isActive()) notifyFailure(client, taskId, runCount, device, "upload_failure", targetApp, "")
                        throw failure
                    }
                },
                beforeAction = {
                    try {
                        checkTaskIdentity()
                        RequestLimiter.checkAllowed(targetApp)
                        if (resting.getAndSet(false)) {
                            progress.phase(previousPhase.get())
                            ExecutorState.update { it.copy(status = "执行中") }
                        }
                    }
                    catch (failure: RequestLimitException) {
                        if (failure.reason == "COOLDOWN") {
                            if (!resting.getAndSet(true)) {
                                previousPhase.set(progress.snapshot().stage)
                                progress.phase("cooldown")
                                ExecutorState.log("任务 #$taskId 请求冷却，休息后继续；休息计入任务超时")
                                ExecutorState.update { it.copy(status = "请求冷却，休息后继续") }
                            }
                            val key = failure.notifyKey.ifBlank { "${failure.app}:COOLDOWN:${failure.retryAt}" }
                            if (notificationKeys.add(key)) thread(name = "task-cooldown-notify", isDaemon = true) {
                                notifyFailure(client, taskId, runCount, device, "cooldown", failure.app, failure.account)
                            }
                        } else if (!IdentityRetry.transient(failure.reason)) limitFailure.set(failure)
                        throw failure
                    }
                },
                beforeIdentityWrite = { checkTaskIdentity() },
                lease = lease,
                onProgress = { stage, scrolls, records -> progress.report(stage, scrolls, records) },
                beforeAppPreparation = {
                    try {
                        checkTaskIdentity()
                        RequestLimiter.checkAppPreparation(targetApp)
                    } catch (failure: RequestLimitException) {
                        if (failure.reason != "COOLDOWN" && !IdentityRetry.transient(failure.reason)) limitFailure.set(failure)
                        throw failure
                    }
                },
                onIdentityFailure = { limitFailure.set(it) },
            )
            taskLog("[INFO] 运行环境就绪，开始执行 Python 脚本")
            val r = PyRunner.runTask(store.scriptDir(bizCode), store.rootDir(), meta.optString("entry", "main.py"), ctx, timeout,
                onProgress = { progress.pulse() })
            awaitTaskIdentity()
            check(lease == null || !lease.expired()) { "任务WS确认或进展租期已失效" }
            if (r.optBoolean("ok")) {
                status = "success"
                message = r.optString("result").take(900)
            } else {
                val detail = r.optString("error")
                // Full traceback is already stored by the Python worker; retain the cloud transport budget.
                detail.takeLast(16_000).lineSequence().filter { it.isNotBlank() }.forEach { taskLog("[ERROR] $it") }
                message = detail.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty().take(900)
            }
        } catch (e: Exception) {
            ExecutorState.error("任务 #$taskId 第 $runCount 次执行异常", e)
            message = (e.message ?: e.toString()).take(900)
            taskLog("[ERROR] 执行异常：$message")
        }
        progress.phase("finishing")
        lease?.finish()
        val limited = limitFailure.get()
        if (limited != null) {
            // A script may catch a bridge exception; that cannot turn a quota-stopped run into success.
            status = "fail"
            message = (limited.message ?: "任务受限：${limited.reason}").take(900)
            val event = if (limited.reason == "DAILY_LIMIT") "quota" else "task_failure"
            val key = limited.notifyKey.ifBlank { "${limited.app}:${limited.reason}:${limited.retryAt}" }
            if (notificationKeys.add(key))
                notifyFailure(client, taskId, runCount, device, event, limited.app, limited.account)
        } else if (status == "fail") {
            notifyFailure(client, taskId, runCount, device, "task_failure", targetApp, "")
        }
        taskLog(progress.summary())
        buffer.finish()
        if (diagnosticCloudLog === buffer) diagnosticCloudLog = null
        val report = runCatching { client.report(taskId, status, message, device, runCount) }
        statusChannel?.close()
        report.onFailure {
            ExecutorState.error("任务 #$taskId 第 $runCount 次结果上报失败：${it.message}（云端可能按超时处理）", it)
        }
        ExecutorState.log("任务结束：#$taskId $status${if (message.isNotEmpty()) " — ${message.take(150)}" else ""}")
        ExecutorState.update {
            it.copy(
                currentTask = "",
                taskRuntime = null,
                lastTaskResult = "#$taskId · 第 $runCount 次 · ${if (status == "success") "成功" else "失败"}${if (report.isFailure) " · 回报未确认" else ""}",
                diagnostics = it.diagnostics.copy(cloudLogPending = null),
                status = if (loopFlag.get()) "空闲，等待任务" else "已停止",
                taskOk = it.taskOk + if (status == "success") 1 else 0,
                taskFail = it.taskFail + if (status != "success") 1 else 0,
            )
        }
    }

    /** Notification delivery failure never replaces the task result or prevents its terminal report. */
    private fun notifyFailure(client: CloudClient, taskId: Long, runCount: Long, device: String,
                              event: String, targetApp: String, account: String) {
        if (runCount <= 0 || !loopFlag.get()) return
        runCatching {
            client.notifyTask(taskId, runCount, device, event, targetApp, account.ifBlank { RequestLimiter.accountFor(targetApp) },
                TaskCallGuard({ loopFlag.get() }, System.nanoTime() + 3_000_000_000L))
        }.onFailure { ExecutorState.log("任务 #$taskId 的 $event 通知未送达") }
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
