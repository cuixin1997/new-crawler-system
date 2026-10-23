package com.crawler.executor

import android.content.Context
import java.util.concurrent.CancellationException

/** Called only while the caller owns the device task slot. Does not claim a task or change any counter. */
object TargetAppPreparation {
    fun prepare(context: Context, targetApp: String, binding: String, active: () -> Boolean): Boolean =
        prepareWithin(context, targetApp, binding, active, 15_000L)

    internal fun prepareWithin(context: Context, targetApp: String, binding: String, active: () -> Boolean,
                               timeoutMillis: Long, now: () -> Long = System::nanoTime): Boolean {
        require(timeoutMillis in 1..15_000L)
        if (targetApp.isBlank()) return true
        if (binding.isBlank()) throw RequestLimitException(targetApp, "ACCOUNT_REQUIRED")
        val deadline = now() + timeoutMillis * 1_000_000L
        class PreparationTimeout : RuntimeException()
        fun checkLifecycle() {
            if (!active() || Thread.currentThread().isInterrupted)
                throw CancellationException("执行器已停止，取消目标应用准备")
            if (now() >= deadline) throw PreparationTimeout()
        }
        fun checkPinnedState(): Boolean {
            checkLifecycle()
            if (RequestLimiter.bindingFor(targetApp) != binding)
                throw RequestLimitException(targetApp, "ACCOUNT_CHANGED")
            RequestLimiter.checkIdentity(targetApp, binding)
            val ready = RequestLimiter.checkAppPreparation(targetApp)
            checkLifecycle()
            return ready
        }
        fun completeCheck() {
            checkPinnedState()
            RequestLimiter.checkAllowed(targetApp)
            checkLifecycle()
        }
        return try {
            if (checkPinnedState()) {
                completeCheck()
                true
            } else {
                ExecutorState.log("目标应用计量已过期，领取任务前准备启动并重新同步：$targetApp")
                val preparation = object : AppCommands.LaunchPreparation {
                    override fun allowed(): Boolean { checkPinnedState(); return true }
                    override fun ready() = checkPinnedState()
                }
                val commands = AppCommands(context, { completeCheck(); true },
                    { line -> ExecutorState.log(line) }, targetApp, preparation)
                val result = org.json.JSONObject(commands.openApp(targetApp, 15))
                checkLifecycle()
                if (!result.optBoolean("ok")) {
                    ExecutorState.log("目标应用准备未完成：$targetApp；${result.optString("code")}")
                    false
                } else {
                    completeCheck()
                    ExecutorState.log("目标应用计量已可靠同步，可继续领取任务：$targetApp")
                    true
                }
            }
        } catch (_: PreparationTimeout) {
            ExecutorState.log("目标应用启动或计量同步等待超时，本轮暂不领取任务：$targetApp")
            false
        }
    }
}
