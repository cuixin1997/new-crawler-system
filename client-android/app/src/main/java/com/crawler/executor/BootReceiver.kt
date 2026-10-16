package com.crawler.executor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** 首次解锁后的开机广播：这里只交接前台服务，ROOT 准备由服务的后台线程处理。 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        try {
            val app = context.applicationContext
            val config = Config.load(app.getSharedPreferences("config", Context.MODE_PRIVATE))
            if (!config.autoStartOnBoot) return
            if (config.serverUrl.isBlank() || config.username.isBlank() ||
                config.taskIdList().none { it > 0 }
            ) {
                ExecutorState.update {
                    it.copy(status = "开机自动启动未执行：请先填写服务器、账号和有效的跟任务编号")
                }
                ExecutorState.log("开机自动启动未执行：配置不完整")
                Log.i(TAG, "开机自动启动未执行：配置不完整")
                return
            }

            ExecutorState.log("收到开机完成广播，正在启动执行器")
            Log.i(TAG, "收到开机完成广播，正在启动执行器")
            TaskLoopService.startAtBoot(app)
        } catch (error: Exception) {
            val message = "开机启动执行器失败：${error.javaClass.simpleName}，请打开 APP 检查自启动权限和配置"
            ExecutorState.update { it.copy(running = false, preparing = false, status = message) }
            ExecutorState.log(message)
            Log.e(TAG, "开机启动执行器失败", error)
        }
    }

    private companion object {
        const val TAG = "CxBoot"
    }
}
