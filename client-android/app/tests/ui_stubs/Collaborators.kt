package com.crawler.executor
object ExecutorState {fun log(value:String){}}
object HookReceiver {var started=true}
object HookRegistry {fun ready(pkg:String)=true}

/** Records the production UiBridge's delegation without issuing app operations. */
class AppCommands(
    private val context: android.content.Context,
    private val active: () -> Boolean,
    private val logger: (String) -> Unit,
    private val hookTarget: String?,
    private val preparation: LaunchPreparation? = null,
) {
    interface LaunchPreparation { fun allowed(): Boolean; fun ready(): Boolean }
    data class Call(val method: String, val pkg: String, val url: String?, val context: android.content.Context,
                    val hookTarget: String?, val active: () -> Boolean)
    companion object {
        val calls = mutableListOf<Call>()
        var result = "{\"ok\":true}"
        var failure: RuntimeException? = null
        var beforeResult: (() -> Unit)? = null
        var inCommand = false
    }
    fun openApp(pkg: String): String = call("openApp", pkg, null)
    fun openUrl(pkg: String, url: String): String = call("openUrl", pkg, url)
    private fun call(method: String, pkg: String, url: String?): String {
        inCommand = true
        try {
            if (!(if (method == "openApp" && pkg == hookTarget && preparation != null) preparation.allowed() else active())) throw java.util.concurrent.CancellationException("command expired")
            calls.add(Call(method, pkg, url, context, hookTarget, active))
            failure?.let { throw it }
            beforeResult?.invoke()
            logger("应用命令 $method $pkg：${org.json.JSONObject(result).optString("code")}")
            return result
        } finally { inCommand = false }
    }
}
