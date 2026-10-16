package com.crawler.executor

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** 打开 APP、保存配置和手动按钮共用的启动准备，生命周期变化不会重复申请 ROOT。 */
object ExecutorStartup {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private var appOpened = false
    private var generation = 0L
    private var pending: Preparation? = null

    private class Preparation(
        val generation: Long,
        val startAfter: Boolean,
        val prepareAccessibility: Boolean,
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

    /** false 表示已有启动准备或执行器正在运行，不创建第二个准备线程。 */
    fun requestStart(context: Context, prepareAccessibility: Boolean = true): Boolean {
        val app = context.applicationContext
        val config = Config.load(app.getSharedPreferences("config", Context.MODE_PRIVATE))
        if (config.serverUrl.isBlank() || config.username.isBlank() ||
            config.taskIdList().none { it > 0 }
        ) {
            ExecutorState.update {
                if (it.running || it.preparing) it
                else it.copy(status = "请先填写服务器、账号和有效的跟任务编号")
            }
            return false
        }
        return prepare(app, startAfter = true, prepareAccessibility = prepareAccessibility)
    }

    /** 手动恢复无障碍也走同一准备入口，成功后不自动启动执行器。回调在主线程执行。 */
    fun enableRootOnly(
        context: Context,
        onResult: (RootAccessibility.Result) -> Unit = {},
    ): Boolean = prepare(context.applicationContext, false, true, onResult)

    private fun prepare(
        app: Context,
        startAfter: Boolean,
        prepareAccessibility: Boolean,
        onResult: (RootAccessibility.Result) -> Unit = {},
    ): Boolean {
        val operation: Preparation
        synchronized(lock) {
            if (pending != null || (startAfter &&
                    (TaskLoopService.running || ExecutorState.ui.value.running))) return false
            operation = Preparation(++generation, startAfter, prepareAccessibility, onResult)
            pending = operation
            ExecutorState.update {
                it.copy(
                    preparing = true,
                    rootResult = if (prepareAccessibility) null else it.rootResult,
                    status = if (it.running) it.status
                    else if (prepareAccessibility) "正在恢复无障碍…" else "正在启动执行器…",
                )
            }
            operation.worker = thread(start = false, name = "executor-startup") {
                val result = try {
                    if (prepareAccessibility) RootAccessibility.enable(app)
                    else RootAccessibility.Result(true, "无需准备无障碍，正在启动执行器")
                } catch (_: InterruptedException) {
                    RootAccessibility.Result(false, "启动准备已取消")
                } catch (_: Exception) {
                    RootAccessibility.Result(false, "ROOT 开启过程失败，请检查 ROOT 管理器和系统无障碍设置")
                }
                main.post { finish(app, operation, result) }
            }
            operation.worker!!.start()
        }
        return true
    }

    private fun finish(app: Context, operation: Preparation, result: RootAccessibility.Result) {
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
                if (operation.prepareAccessibility) {
                    ExecutorState.log(result.message)
                }
                if (operation.startAfter && result.connected) {
                    // 先交接运行态，服务收到 Intent 前的短暂窗口内也不会接受第二次启动。
                    ExecutorState.update {
                        it.copy(
                            preparing = false,
                            running = true,
                            rootResult = if (operation.prepareAccessibility) result else it.rootResult,
                            status = "正在启动执行器…",
                        )
                    }
                    try {
                        TaskLoopService.start(app)
                    } catch (_: Exception) {
                        ExecutorState.update {
                            it.copy(running = false, status = "无法启动执行器，请保持 APP 在前台后重试")
                        }
                        ExecutorState.log("无法启动执行器，请保持 APP 在前台后重试")
                    }
                } else {
                    ExecutorState.update {
                        it.copy(
                            preparing = false,
                            rootResult = if (operation.prepareAccessibility) result else it.rootResult,
                            status = if (it.running) it.status
                            else if (!result.connected) "启动准备失败：${result.message}"
                            else result.message,
                        )
                    }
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
                    rootResult = if (pending?.prepareAccessibility == true)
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
