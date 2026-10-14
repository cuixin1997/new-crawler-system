package com.crawler.executor

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
) {
    fun log(line: String) = onLog(line)

    // val 属性自带 getTaskId()/getBizCode() getter，Python 侧直接可调；
    // private 属性无 getter，显式提供 getParamsJson()/getTimeoutSeconds()
    fun getParamsJson(): String = paramsJson
    fun getTimeoutSeconds(): Int = timeoutSeconds
    fun hasCapability(cap: String): Boolean = capabilities.contains(cap)

    /** 无障碍能力对象（M3 接入；未声明/未就绪时为 null，BaseTask.ui 会给出可读报错） */
    fun getUi(): Any? = Capability.ui(this)

    /** HOOK 数据通道（M4 接入） */
    fun getHook(): Any? = Capability.hook(this)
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
        if (AccessibilityBridge.instance() != null) UiBridge(appContext!!) else null

    fun hook(ctx: RunContext): Any? =
        if (HookReceiver.started) HookBridge() else null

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

    /** 初始化一次：启动解释器、释放 runtime、把 runtime 目录挂进 sys.path（base_task 常驻缓存） */
    fun init(context: Context) {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        python = Python.getInstance()
        val dir = File(context.filesDir, "runtime").apply { mkdirs() }
        for (name in listOf("base_task.py", "pyrunner.py")) {
            File(dir, name).outputStream().use { out ->
                context.assets.open("python/$name").use { it.copyTo(out) }
            }
        }
        val path = dir.absolutePath.replace("\\", "\\\\").replace("'", "\\'")
        val sys = python.getModule("sys")
        sys.get("path")!!.callAttr("insert", 0, path)
    }

    /**
     * 执行脚本包：返回 {ok, result|error}。
     * purgeRoot = 脚本落盘根目录（热更新换版本目录、跨业务同名模块的缓存清理靠它）。
     * 超时由本方法看护（脚本线程无法强杀，只能放弃等待——脚本内应自查 timeout_reached 主动让出）。
     */
    fun runTask(scriptDir: File, purgeRoot: File, entry: String, ctx: RunContext, timeoutSeconds: Int): JSONObject {
        val future = CompletableFuture.supplyAsync {
            python.getModule("pyrunner").callAttr("run_task", scriptDir.absolutePath, purgeRoot.absolutePath, entry, ctx).toString()
        }
        return try {
            JSONObject(future.get(timeoutSeconds.toLong(), TimeUnit.SECONDS))
        } catch (e: TimeoutException) {
            future.cancel(true)
            JSONObject()
                .put("ok", false)
                .put("error", "执行超时（${timeoutSeconds}s）：脚本未在期限内结束（脚本内应用 timeout_reached() 自查让出）")
        } catch (e: Exception) {
            val cause = (e.cause ?: e).message ?: e.toString()
            JSONObject().put("ok", false).put("error", cause)
        }
    }
}
