package com.crawler.executor

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Enumerate only launcher-visible applications; no QUERY_ALL_PACKAGES or app-private data. */
internal class InstalledAppCatalog(private val context: Context, private val client: CloudClient, private val device: String) {
    private val busy = AtomicBoolean(false)
    @Volatile private var uploadedAt = 0L
    @Volatile private var failureLogged = false
    private var successLogged = false

    fun schedule(guard: TaskCallGuard) {
        if (uploadedAt != 0L && System.nanoTime() - uploadedAt < 60_000_000_000L) return
        if (!busy.compareAndSet(false, true)) return
        thread(name = "device-app-catalog", isDaemon = true) {
            try {
                guard.check()
                val pm = context.packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val unique = linkedMapOf<String, String>()
                for (entry in pm.queryIntentActivities(intent, 0)) {
                    guard.check()
                    val activity = entry.activityInfo ?: continue
                    val pkg = activity.packageName
                    val label = pm.getApplicationLabel(activity.applicationInfo).toString().filterNot { it.isISOControl() }.trim().take(128).ifBlank { pkg.take(128) }
                    unique.putIfAbsent(pkg, label)
                }
                check(unique.size <= 1000) { "应用列表超出上限" }
                val apps = JSONArray()
                unique.toSortedMap().forEach { (pkg, label) -> apps.put(JSONObject().put("packageName", pkg).put("label", label)) }
                val payload = apps.toString()
                check(payload.toByteArray(Charsets.UTF_8).size <= 262144) { "应用列表超出256 KiB" }
                guard.check()
                val saved = client.reportApps(device, payload, guard)
                uploadedAt = System.nanoTime()
                failureLogged = false
                if (!successLogged) {
                    successLogged = true
                    ExecutorState.log("手机应用列表已同步：${saved.optInt("count", unique.size)} 个")
                }
            } catch (_: Exception) {
                if (guard.isActive() && !failureLogged) {
                    failureLogged = true
                    ExecutorState.log("应用列表同步失败，将在下次心跳重试；不影响设备在线")
                }
            } finally { busy.set(false) }
        }
    }
}
