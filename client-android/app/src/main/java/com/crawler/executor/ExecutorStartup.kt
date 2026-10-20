package com.crawler.executor

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Open/save starts the connection immediately; optional ROOT recovery runs independently. */
object ExecutorStartup {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private var appOpened = false
    private var generation = 0L
    private var pending: Preparation? = null

    private class Preparation(
        val generation: Long,
        val onResult: (RootAccessibility.Result) -> Unit,
    ) {
        val cancelled = AtomicBoolean(false)
        var worker: Thread? = null
    }

    /** 每个 APP 进程只自动尝试一次；旋转屏幕和 Activity 重建不会撤销用户的停止操作。 */
    fun onAppOpened(context: Context) {
        synchronized(lock) {
            if (appOpened) return
            appOpened = true
        }
        startIfConfigured(context)
    }

    /** 保存配置是明确的新请求，可在首次配置不完整或上一次准备失败后重新尝试。 */
    fun onConfigSaved(context: Context) {
        startIfConfigured(context)
    }

    private fun startIfConfigured(context: Context) {
        val config = Config.load(context.getSharedPreferences("config", Context.MODE_PRIVATE))
        if (config.autoStartOnOpen) {
            requestStart(context, config.autoRootAccessibility)
        }
    }

    /** false 表示执行器正在运行或配置不完整，不创建第二个连接循环。 */
    fun requestStart(context: Context, prepareAccessibility: Boolean = true): Boolean {
        val app = context.applicationContext
        val config = Config.load(app.getSharedPreferences("config", Context.MODE_PRIVATE))
        if (config.serverUrl.isBlank() || config.username.isBlank()) {
            ExecutorState.update {
                if (it.running || it.preparing) it
                else it.copy(status = "请先填写服务器和账号")
            }
            return false
        }
        synchronized(lock) {
            if (TaskLoopService.running || ExecutorState.ui.value.running) return false
            ExecutorState.update { it.copy(running = true, status = "正在登录平台…") }
            try {
                // Start the connection immediately; the service prepares capabilities after going online.
                TaskLoopService.start(app, prepareAccessibility)
            } catch (_: Exception) {
                ExecutorState.update { it.copy(running = false, status = "无法启动执行器，请保持 APP 在前台后重试") }
                ExecutorState.log("无法启动执行器，请保持 APP 在前台后重试")
                return false
            }
            return true
        }
    }

    /** 手动恢复无障碍也走同一准备入口，成功后不自动启动执行器。回调在主线程执行。 */
    fun enableRootOnly(
        context: Context,
        onResult: (RootAccessibility.Result) -> Unit = {},
    ): Boolean = prepare(context.applicationContext, onResult)

    private fun prepare(
        app: Context,
        onResult: (RootAccessibility.Result) -> Unit = {},
    ): Boolean {
        val operation: Preparation
        synchronized(lock) {
            if (pending != null) return false
            operation = Preparation(++generation, onResult)
            pending = operation
            ExecutorState.update {
                it.copy(
                    preparing = true,
                    rootResult = null,
                    status = if (it.running) it.status else "正在恢复无障碍…",
                )
            }
            operation.worker = thread(start = false, name = "executor-startup") {
                val result = try {
                    RootAccessibility.enable(app)
                } catch (_: InterruptedException) {
                    RootAccessibility.Result(false, "启动准备已取消")
                } catch (_: Exception) {
                    RootAccessibility.Result(false, "ROOT 开启过程失败，请检查 ROOT 管理器和系统无障碍设置")
                }
                main.post { finish(operation, result) }
            }
            operation.worker!!.start()
        }
        return true
    }

    private fun finish(operation: Preparation, result: RootAccessibility.Result) {
        var callbackResult = result
        synchronized(lock) {
            if (pending !== operation) return
            pending = null
            if (operation.cancelled.get() || operation.generation != generation) {
                callbackResult = RootAccessibility.Result(false, "启动准备已取消")
                ExecutorState.update {
                    it.copy(preparing = false, status = if (it.running) it.status else "已停止")
                }
            } else {
                ExecutorState.log(result.message)
                ExecutorState.update {
                    it.copy(
                        preparing = false,
                        rootResult = result,
                        status = if (it.running) it.status
                        else if (!result.connected) "启动准备失败：${result.message}"
                        else result.message,
                    )
                }
            }
        }
        operation.onResult(callbackResult)
    }

    /** 令旧准备代次失效；即使 su 稍后完成，旧结果也不能重新启动执行器。 */
    fun cancelPending() {
        synchronized(lock) {
            generation++
            pending?.let {
                it.cancelled.set(true)
                it.worker?.interrupt()
            }
            ExecutorState.update {
                it.copy(
                    preparing = pending != null,
                    status = if (it.running) it.status
                    else if (pending != null) "正在取消启动准备…" else "已停止",
                    rootResult = if (pending != null)
                        RootAccessibility.Result(false, "启动准备已取消") else it.rootResult,
                )
            }
        }
    }

    fun stop(context: Context) {
        cancelPending()
        TaskLoopService.stop(context.applicationContext)
    }
}
