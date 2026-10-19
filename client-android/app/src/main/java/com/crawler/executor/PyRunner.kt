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
    fun timeoutReached(): Boolean = !active.get() || System.nanoTime() - deadlineNanos >= 0
    fun remainingSeconds(): Int =
        if (timeoutReached()) 0 else ((deadlineNanos - System.nanoTime()) / 1_000_000_000L).toInt()

    fun expire() {
        active.set(false)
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
        check(!timeoutReached()) { "任务已停止或超时，不能继续派生子任务或获取能力对象" }
    }

    /** 在父任务仍处于执行期内时，向云端申报一个一级或二级子任务。 */
    fun spawnChild(name: String, bizCode: String, paramsJson: String, intervalSeconds: Long): Long {
        requireActive()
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
        if (active.get()) ExecutorState.log("初始化 $bizCode：${line.take(300)}")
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
            appContext?.let { UiBridge(it, HookRegistry.targetFor(ctx.bizCode), { !ctx.timeoutReached() }) } else null

    fun hook(ctx: RunContext): Any? =
        if (ctx.hasCapability("hook") && HookReceiver.started) HookBridge(HookRegistry.targetFor(ctx.bizCode), { !ctx.timeoutReached() }) else null

    fun app(ctx: RunContext): AppCommands? = appContext?.let {
        AppCommands(it, { !ctx.timeoutReached() }, { line -> ctx.log(line) }, HookRegistry.targetFor(ctx.bizCode))
    }

    fun vision(ctx: RunContext): NativeVision? = appContext?.let { context ->
        NativeVision(context, { !ctx.timeoutReached() }, {
            check(ctx.hasCapability("accessibility")) { "屏幕识别需声明 accessibility 能力" }
            check(!ctx.timeoutReached()) { "任务已停止或超时" }
            UiBridge(context, HookRegistry.targetFor(ctx.bizCode), { !ctx.timeoutReached() }).screenshot()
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
        val builtins = listOf("native_app", "native_ui", "native_hook", "native_vision", "base_task")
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
                        scriptDir.absolutePath, purgeRoot.absolutePath, ctx).toString()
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
    fun runTask(scriptDir: File, purgeRoot: File, entry: String, ctx: RunContext, timeoutSeconds: Int): JSONObject {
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
                        .toString()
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
            JSONObject(future.get(timeoutSeconds.toLong(), TimeUnit.SECONDS))
        } catch (e: TimeoutException) {
            ctx.expire()
            JSONObject()
                .put("ok", false)
                .put("error", "执行超时（${timeoutSeconds}s）：等待脚本自行结束后才会领取下一任务")
        } catch (e: InterruptedException) {
            ctx.expire()
            JSONObject().put("ok", false).put("error", "执行器已停止，任务中断")
        } catch (e: Exception) {
            val cause = (e.cause ?: e).message ?: e.toString()
            JSONObject().put("ok", false).put("error", cause)
        }
    }
}
