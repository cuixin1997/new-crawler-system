package com.crawler.executor

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CancellationException
import android.os.Looper

/**
 * 任务执行上下文：暴露给 Python（BaseTask 包装它，脚本不直接触碰）。
 * 参数以 JSON 串传递，避免 Map 跨语言转换的类型歧义。
 */
class RunContext(
    val taskId: Long,
    val bizCode: String,
    private val paramsJson: String,
    private val timeoutSeconds: Int,
    private val capabilities: Set<String>,
    private val onLog: (String) -> Unit,
    private val onSpawn: (String, String, String, Long) -> Long,
    val runCount: Long = 0,
    val level: Int = -1,
    val parentTaskId: Long = 0,
    private val onTaskList: (String, Int, String, Long, Int, TaskCallGuard) -> String = { _, _, _, _, _, _ ->
        error("当前上下文未配置任务云桥")
    },
    private val onDetailCreate: (String, Long, String, String, String, String, TaskCallGuard) -> String = { _, _, _, _, _, _, _ ->
        error("当前上下文未配置任务云桥")
    },
    private val onDataUpload: (String, String, String, String, String, TaskCallGuard) -> String = { _, _, _, _, _, _ ->
        error("当前上下文未配置任务云桥")
    },
    private val beforeAction: () -> Unit = {},
    private val beforeIdentityWrite: () -> Unit = {},
    private val lease: TaskLeaseState? = null,
    private val beforeAppPreparation: (() -> Boolean)? = null,
    private val onProgress: (String, Long, Long) -> Unit = { _, _, _ -> },
    private val onIdentityFailure: (RequestLimitException) -> Unit = {},
) {
    private val active = AtomicBoolean(true)
    @Volatile private var scriptDirectory: File? = null
    private val deadlineNanos = System.nanoTime() + timeoutSeconds.toLong() * 1_000_000_000L

    fun log(line: String) {
        if (!timeoutReached()) onLog(line)
    }

    // val 属性自带 getTaskId()/getBizCode() getter，Python 侧直接可调；
    // private 属性无 getter，显式提供 getParamsJson()/getTimeoutSeconds()
    fun getParamsJson(): String = paramsJson
    fun getTimeoutSeconds(): Int = timeoutSeconds
    fun hasCapability(cap: String): Boolean = capabilities.contains(cap)
    private fun currentDeadlineNanos(): Long = lease?.deadlineNanos() ?: deadlineNanos
    fun timeoutReached(): Boolean = !active.get() || lease?.expired() == true || System.nanoTime() - currentDeadlineNanos() >= 0
    fun remainingSeconds(): Int =
        if (timeoutReached()) 0 else ((currentDeadlineNanos() - System.nanoTime()) / 1_000_000_000L).toInt()

    fun remainingMillis(): Long = if (timeoutReached()) 0 else ((currentDeadlineNanos()-System.nanoTime())/1_000_000L).coerceAtLeast(0)
    fun reportProgress(stage: String, scrolls: Long, records: Long) {
        requireActive()
        lease?.progress(stage,scrolls,records)
        try { onProgress(stage, scrolls, records) } catch (_: Exception) { /* Diagnostics cannot affect scripts or leases. */ }
    }
    fun timeoutDescription(): String = if (lease == null) "执行超时（${timeoutSeconds}s）" else "任务WS确认或有效进展租期已失效"

    fun expire() {
        active.set(false)
    }

    private fun <T> identityRetry(commandDeadlineNanos: Long = Long.MAX_VALUE, check: () -> T): T = IdentityRetry.run(
        active = { !timeoutReached() }, deadline = { minOf(currentDeadlineNanos(), commandDeadlineNanos) },
        mayWait = { Looper.myLooper() != Looper.getMainLooper() },
        waiting = { log("[WARN] 目标账号识别暂不可用，最多等待8秒重新识别；等待计入原操作时限") },
        terminal = { if (IdentityRetry.transient(it.reason)) onIdentityFailure(it) }, check = check,
    )

    /** Used by cached action bridges too, so a quota change cannot be bypassed by caching self.ui. */
    fun actionAllowed(): Boolean {
        if (timeoutReached() || Thread.currentThread().isInterrupted) return false
        while (true) {
            requireActive()
            try {
                identityRetry { beforeAction() }
                return !timeoutReached()
            } catch (limit: RequestLimitException) {
                if (IdentityRetry.transient(limit.reason) && Looper.myLooper() == Looper.getMainLooper()) return false
                if (limit.reason != "COOLDOWN") throw limit
                // The same supplier can be checked by an Android callback: never sleep on its main thread.
                if (Looper.myLooper() == Looper.getMainLooper()) return false
                // Rest belongs to the current task's original budget; it never creates a new deadline.
                val retryAt = maxOf(System.currentTimeMillis() + 1L, limit.retryAt)
                do {
                    requireActive()
                    val remaining = retryAt - System.currentTimeMillis()
                    if (remaining <= 0) break
                    try { Thread.sleep(minOf(100L, remaining)) }
                    catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw CancellationException("请求冷却等待已中断")
                    }
                } while (true)
            }
        }
    }

    /** Restricted to the native target launcher; normal actions still require actionAllowed(). */
    fun appPreparationAllowed(commandDeadlineNanos: Long = Long.MAX_VALUE): Boolean {
        if (timeoutReached() || Thread.currentThread().isInterrupted || System.nanoTime() >= commandDeadlineNanos) return false
        if (beforeAppPreparation == null) return actionAllowed()
        appPreparationState(commandDeadlineNanos) // false is only transient meter staleness; hard policy restrictions throw.
        return !timeoutReached() && System.nanoTime() < commandDeadlineNanos
    }

    fun appPreparationReady(commandDeadlineNanos: Long = Long.MAX_VALUE): Boolean {
        requireActive()
        if (System.nanoTime() >= commandDeadlineNanos) return false
        val ready = appPreparationState(commandDeadlineNanos)
        requireActive()
        return ready && System.nanoTime() < commandDeadlineNanos
    }

    private fun appPreparationState(commandDeadlineNanos: Long): Boolean {
        val preparation = beforeAppPreparation ?: return actionAllowed()
        while (true) {
            requireActive()
            try { return identityRetry(commandDeadlineNanos) { preparation() } }
            catch (limit: RequestLimitException) {
                if (IdentityRetry.transient(limit.reason) && Looper.myLooper() == Looper.getMainLooper()) return false
                if (limit.reason != "COOLDOWN") throw limit
                check(Looper.myLooper() != Looper.getMainLooper()) { "应用启动准备必须在后台线程调用" }
                while (System.currentTimeMillis() < limit.retryAt) {
                    requireActive()
                    if (System.nanoTime() >= commandDeadlineNanos) return false
                    try { Thread.sleep(minOf(100L, (limit.retryAt - System.currentTimeMillis()).coerceAtLeast(1))) }
                    catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw CancellationException("应用启动冷却等待已中断")
                    }
                }
            }
        }
    }

    private fun cloudGuard(): TaskCallGuard = TaskCallGuard({ !timeoutReached() }, currentDeadlineNanos(), { currentDeadlineNanos() })

    fun listTasks(bizCode: String, level: Int, status: String, cursor: Long, limit: Int): String {
        requireActive()
        require(level in -1..2 && cursor >= 0 && limit in 1..100) { "任务筛选范围无效" }
        require(status in setOf("", "pending", "running", "success", "fail")) { "任务状态无效" }
        val business = bizCode.ifBlank { this.bizCode }
        require(business.length in 2..64) { "业务编码长度无效" }
        val result = onTaskList(business, level, status, cursor, limit, cloudGuard())
        requireActive()
        return result
    }

    fun createDetailTask(detailId: String, parentTaskId: Long, bizCode: String, name: String,
                         paramsJson: String, sourceWord: String): String {
        requireCloudWrite()
        require(detailId.isNotBlank() && detailId.length <= 256 && parentTaskId >= 0) { "详情 ID 或上级任务无效" }
        require(name.length <= 128 && sourceWord.length <= 256 && paramsJson.length <= 4000) { "详情参数超过限制" }
        val business = bizCode.trim()
        require(business.isEmpty() || business.length in 2..64) { "业务编码长度无效" }
        val params = JSONObject(paramsJson)
        require(!params.has("detail_id") || params.opt("detail_id") == detailId) { "params.detail_id 与 detail_id 冲突" }
        val result = onDetailCreate(detailId, parentTaskId, business, name, paramsJson, sourceWord, cloudGuard())
        requireActive()
        return result
    }

    @JvmOverloads
    fun uploadTaskData(dataJson: String, resourceId: String, recordKey: String, sourceWord: String, sourceUrl: String = ""): String {
        requireCloudWrite()
        require(resourceId.length <= 256 && recordKey.isNotBlank() && recordKey.length <= 128 && sourceWord.length <= 256) {
            "resource_id/source_word 过长或缺少稳定 record_key"
        }
        require(dataJson.toByteArray(Charsets.UTF_8).size <= 20 * 1024 * 1024) { "上传 JSON 超过 20 MiB" }
        val trimmed = dataJson.trim()
        require(trimmed.startsWith("{") || trimmed.startsWith("[")) { "上传 data 必须是 JSON 对象或数组" }
        validateTaskSourceUrl(sourceUrl)
        val result = onDataUpload(dataJson, resourceId, recordKey, sourceWord, sourceUrl, cloudGuard())
        requireActive()
        return result
    }

    private fun requireCloudWrite() {
        requireActive()
        identityRetry { beforeIdentityWrite() }
        check(taskId > 0 && runCount > 0) { "后端未提供当前任务 runCount，无法安全创建详情任务或上传；请更新后端" }
    }

    internal fun bindScriptDirectory(directory: File) {
        requireActive()
        check(scriptDirectory == null) { "任务脚本目录已经绑定" }
        scriptDirectory = directory.canonicalFile
    }

    fun getScriptDirectory(): String {
        requireActive()
        return (scriptDirectory ?: error("任务尚未绑定脚本目录")).absolutePath
    }

    fun sleepSeconds(seconds: Double) {
        require(seconds.isFinite() && seconds in 0.0..3600.0) { "等待时间须为 0~3600 秒" }
        check(Looper.myLooper() != Looper.getMainLooper()) { "等待须在后台线程调用" }
        val stop = System.nanoTime() + (seconds * 1_000_000_000.0).toLong()
        while (true) {
            if (timeoutReached() || Thread.currentThread().isInterrupted) {
                throw CancellationException("任务已取消或超时，停止等待")
            }
            val remaining = stop - System.nanoTime()
            if (remaining <= 0) return
            try { Thread.sleep(minOf(100L, maxOf(1L, remaining / 1_000_000L))) }
            catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("任务等待已中断")
            }
        }
    }

    private fun requireActive() {
        if (timeoutReached() || Thread.currentThread().isInterrupted)
            throw CancellationException("任务已停止或超时，不能继续调用任务接口或能力对象")
    }

    /** 在父任务仍处于执行期内时，向云端申报一个一级或二级子任务。 */
    fun spawnChild(name: String, bizCode: String, paramsJson: String, intervalSeconds: Long): Long {
        requireActive()
        identityRetry { beforeIdentityWrite() }
        val id = onSpawn(name, bizCode, paramsJson, intervalSeconds)
        requireActive()
        return id
    }

    /** 无障碍能力对象（M3 接入；未声明/未就绪时为 null，BaseTask.ui 会给出可读报错） */
    fun getUi(): Any? {
        requireActive()
        return Capability.ui(this)
    }

    /** HOOK 数据通道（M4 接入） */
    fun getHook(): Any? {
        requireActive()
        return Capability.hook(this)
    }

    /** Built-in native app commands are scoped to this task, including cached bridge instances. */
    fun getApp(): Any {
        requireActive()
        return Capability.app(this) ?: error("APP 原生命令尚未初始化")
    }

    fun getVision(): Any {
        requireActive()
        return Capability.vision(this) ?: error("本地识图尚未初始化")
    }
}

/** Startup code cannot claim/complete tasks or use UI automation. */
class ScriptInitContext(private val bizCode: String) {
    private val active = AtomicBoolean(true)
    fun getBizCode(): String = bizCode
    fun log(line: String) {
        if (active.get()) ExecutorState.log("初始化 $bizCode：$line")
    }
    fun expire() { active.set(false) }
}

/** 能力服务注册表：M3 无障碍 / M4 HOOK 在此接入，未接入的能力返回 null 并说明原因 */
object Capability {

    @Volatile
    private var appContext: Context? = null

    /** TaskLoopService / MainActivity 启动时调用 */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun label(cap: String) = when (cap) {
        "accessibility" -> "无障碍"
        "hook" -> "HOOK"
        else -> cap
    }

    /** @return null=该版本尚未提供此能力 */
    fun ui(ctx: RunContext): Any? =
        if (ctx.hasCapability("accessibility") && AccessibilityBridge.instance() != null)
            appContext?.let { UiBridge(it, HookRegistry.targetFor(ctx.bizCode), { ctx.actionAllowed() }, { ctx.log(it) }, launchPreparation(ctx)) } else null

    fun hook(ctx: RunContext): Any? =
        if (ctx.hasCapability("hook") && HookReceiver.started) HookBridge(HookRegistry.targetFor(ctx.bizCode), { !ctx.timeoutReached() }) else null

    fun app(ctx: RunContext): AppCommands? = appContext?.let {
        AppCommands(it, { ctx.actionAllowed() }, { line -> ctx.log(line) }, HookRegistry.targetFor(ctx.bizCode), launchPreparation(ctx))
    }

    private fun launchPreparation(ctx: RunContext) = object : AppCommands.LaunchPreparation {
        override fun allowed() = ctx.appPreparationAllowed()
        override fun ready() = ctx.appPreparationReady()
        override fun allowed(deadlineNanos: Long) = ctx.appPreparationAllowed(deadlineNanos)
        override fun ready(deadlineNanos: Long) = ctx.appPreparationReady(deadlineNanos)
    }

    fun vision(ctx: RunContext): NativeVision? = appContext?.let { context ->
        NativeVision(context, { ctx.actionAllowed() }, {
            check(ctx.hasCapability("accessibility")) { "屏幕识别需声明 accessibility 能力" }
            check(!ctx.timeoutReached()) { "任务已停止或超时" }
            UiBridge(context, HookRegistry.targetFor(ctx.bizCode), { ctx.actionAllowed() }).screenshot()
        })
    }

    /** 运行前就绪检查：first=是否就绪，second=未就绪原因 */
    fun isReady(context: Context, cap: String): Pair<Boolean, String> = when (cap) {
        "accessibility" -> AccessibilityBridge.ready(context)
        "hook" -> if (HookReceiver.started) true to ""
        else false to "HOOK 数据通道未启动（执行器服务未运行）"
        else -> false to "未知能力 $cap"
    }
}

/** Chaquopy Python 执行器：assets 的 runtime 释放到 filesDir，动态加载脚本包入口的 TaskClass */
object PyRunner {

    private lateinit var python: Python
    @Volatile private var initialized = false
    private val busy = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { job ->
        Thread(job, "python-task").apply { isDaemon = true }
    }

    /** 初始化一次：启动解释器、释放 runtime、把 runtime 目录挂进 sys.path（base_task 常驻缓存） */
    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        python = Python.getInstance()
        val dir = File(context.filesDir, "runtime").apply { mkdirs() }
        val builtins = listOf("native_app", "native_ui", "native_hook", "native_vision", "native_tasks", "base_task")
        for (name in builtins.map { "$it.py" } + "pyrunner.py") {
            File(dir, name).outputStream().use { out ->
                context.assets.open("python/$name").use { it.copyTo(out) }
            }
        }
        val path = dir.absolutePath.replace("\\", "\\\\").replace("'", "\\'")
        val sys = python.getModule("sys")
        sys.get("path")!!.callAttr("insert", 0, path)
        // Resolve built-ins before any business package is placed first on sys.path.
        for (name in builtins) python.getModule(name)
        initialized = true
    }

    /** 超时的 Python 线程不能强杀；在它真正退出前禁止领取下一任务。 */
    fun isBusy(): Boolean = busy.get()

    fun initializeScript(scriptDir: File, purgeRoot: File, bizCode: String): JSONObject {
        check(initialized) { "Python 运行时未初始化" }
        check(busy.compareAndSet(false, true)) { "Python 脚本仍在运行，暂不能初始化" }
        val ctx = ScriptInitContext(bizCode)
        val future = try {
            worker.submit<String> {
                try {
                    python.getModule("pyrunner").callAttr("initialize_script",
                        scriptDir.absolutePath, purgeRoot.absolutePath, ctx).toString().also { result ->
                            val parsed = JSONObject(result)
                            if (!parsed.optBoolean("ok")) ExecutorFileLog.append("[ERROR] 业务 $bizCode 初始化异常\n${parsed.optString("error")}")
                        }
                } catch (failure: Exception) {
                    ExecutorFileLog.append("[ERROR] 业务 $bizCode Python 初始化桥异常\n${failure.stackTraceToString()}")
                    throw failure
                } finally {
                    ctx.expire()
                    busy.set(false)
                }
            }
        } catch (e: Exception) {
            ctx.expire()
            busy.set(false)
            throw e
        }
        return try {
            JSONObject(future.get(15, TimeUnit.SECONDS))
        } catch (_: TimeoutException) {
            ctx.expire()
            error("init.py 初始化超过 15 秒，等待脚本自行退出；初始化函数不能运行抓取循环")
        } catch (e: InterruptedException) {
            ctx.expire()
            throw e
        } catch (e: Exception) {
            ctx.expire()
            throw e
        }
    }

    /**
     * 执行脚本包：返回 {ok, result|error}。
     * purgeRoot = 脚本落盘根目录（热更新换版本目录、跨业务同名模块的缓存清理靠它）。
     * 超时由本方法看护（脚本线程无法强杀，只能放弃等待——脚本内应自查 timeout_reached 主动让出）。
     */
    fun runTask(scriptDir: File, purgeRoot: File, entry: String, ctx: RunContext, timeoutSeconds: Int,
                onProgress: () -> Unit = {}): JSONObject {
        check(initialized) { "Python 运行时未初始化" }
        if (!busy.compareAndSet(false, true)) {
            return JSONObject().put("ok", false).put("error", "上一个 Python 脚本仍在运行")
        }
        try { ctx.bindScriptDirectory(scriptDir) }
        catch (error: Exception) {
            ctx.expire()
            busy.set(false)
            throw error
        }
        val future = try {
            worker.submit<String> {
                try {
                    python.getModule("pyrunner")
                        .callAttr("run_task", scriptDir.absolutePath, purgeRoot.absolutePath, entry, ctx)
                        .toString().also { result ->
                            val parsed = JSONObject(result)
                            if (!parsed.optBoolean("ok")) ExecutorFileLog.append(
                                "[ERROR] [task=${ctx.taskId} run=${ctx.runCount}] Python 执行异常\n${parsed.optString("error")}")
                        }
                } catch (failure: Exception) {
                    ExecutorFileLog.append("[ERROR] [task=${ctx.taskId} run=${ctx.runCount}] Python 执行桥异常\n${failure.stackTraceToString()}")
                    throw failure
                } finally {
                    ctx.expire()
                    busy.set(false)
                }
            }
        } catch (e: Exception) {
            ctx.expire()
            busy.set(false)
            throw e
        }
        return try {
            JSONObject(TaskAwait.await(future, timeoutSeconds.toLong() * 1000, onProgress, remainingMillis = { ctx.remainingMillis() }))
        } catch (e: TimeoutException) {
            ctx.expire()
            JSONObject()
                .put("ok", false)
                .put("error", "${ctx.timeoutDescription()}：等待脚本自行结束后才会领取下一任务")
        } catch (e: InterruptedException) {
            ctx.expire()
            JSONObject().put("ok", false).put("error", "执行器已停止，任务中断")
        } catch (e: Exception) {
            val cause = (e.cause ?: e).message ?: e.toString()
            JSONObject().put("ok", false).put("error", cause)
        }
    }
}
