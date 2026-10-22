package com.crawler.executor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Remote debugging can stay online while automatic task collection is explicitly stopped. */
class DeviceControlService : Service() {
    companion object {
        const val ACTION_START = "com.crawler.executor.DEBUG_START"
        const val ACTION_STOP = "com.crawler.executor.DEBUG_STOP"
        @Volatile var running = false; private set
        @Volatile var connected = false; private set
        @Volatile var connectionStatus = "远程调试未开启"; private set
        fun start(context: Context) {
            val intent = Intent(context, DeviceControlService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }
        fun stop(context: Context) { context.stopService(Intent(context, DeviceControlService::class.java)) }
    }
    private val live = AtomicBoolean(false)
    private var worker: Thread? = null
    @Volatile private var channel: DeviceControlChannel? = null
    @Volatile private var presence: DevicePresence? = null
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (!live.compareAndSet(false, true)) return START_NOT_STICKY
        running = true
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel("device-debug", "远程调试", NotificationManager.IMPORTANCE_LOW))
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "device-debug") else Notification.Builder(this)
        val notification = builder.setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle("执行器远程调试")
            .setContentText("等待平台调试命令；自动采集独立控制").setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(3, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(3, notification)
        worker = thread(name = "device-debug-service", isDaemon = true) {
            val engine = DeviceDebugEngine(applicationContext)
            try {
                val cfg = Config.load(getSharedPreferences("config", MODE_PRIVATE))
                require(cfg.serverUrl.isNotBlank() && cfg.username.isNotBlank()) { "请先填写服务器和账号" }
                Capability.init(applicationContext)
                HookRegistry.open(filesDir, HookRegistry.scopeOf(cfg))
                HookReceiver.start()
                val client = ExecutorSession.client(cfg)
                val device = cfg.deviceName.ifBlank { cfg.username }
                fun sameIdentity(): Boolean {
                    val latest = Config.load(getSharedPreferences("config", MODE_PRIVATE))
                    return latest.serverUrl == cfg.serverUrl && latest.username == cfg.username && latest.password == cfg.password && latest.deviceName == cfg.deviceName
                }
                val current = { live.get() && sameIdentity() }
                val connection = DevicePresence(client, cfg.username, cfg.password, device, current,
                    { online, _ -> if (!online) connectionStatus = "远程调试正在连接平台" })
                presence = connection; connection.start()
                while (current()) {
                    if (!connection.isOnline()) { Thread.sleep(200); continue }
                    if (channel == null) {
                        try {
                            val info = client.deviceControlInfo(device, TaskCallGuard(current, System.nanoTime()+10_000_000_000))
                            require(info.getInt("protocolVersion") == 1)
                            channel = DeviceControlChannel(cfg.serverUrl, info.getInt("controlWsPort"), client, device,
                                current, {engine.state()}, {engine.capabilities()}, {engine.execute(it)},
                                { online -> connected = online; connectionStatus = if(online) "远程调试已连接" else "远程调试正在重连" },
                                {engine.close()}).also {it.start()}
                        } catch (_: Exception) { connectionStatus = "远程调试通道暂不可用"; Thread.sleep(1000) }
                    }
                    engine.purgeExpired()
                    Thread.sleep(1000)
                }
                if (live.get() && !sameIdentity()) connectionStatus = "连接身份已变更；请重新开启远程调试"
            } catch (_: InterruptedException) { /* User stopped debugging. */ }
            catch (_: Exception) { connectionStatus = "远程调试启动失败，请检查连接配置" }
            finally {
                channel?.close(); channel = null; presence?.close(); presence = null; engine.close()
                connected = false; running = false
                if (!TaskLoopService.running) HookReceiver.stop()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        live.set(false); connected = false; running = false; connectionStatus = "远程调试未开启"
        channel?.close(); presence?.close(); worker?.interrupt(); DeviceOperationArbiter.disconnect()
        super.onDestroy()
    }
}
