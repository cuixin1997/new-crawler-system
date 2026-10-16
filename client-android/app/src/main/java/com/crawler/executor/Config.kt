package com.crawler.executor

import android.content.SharedPreferences

/** 执行器配置（与 /ui/ 接入二维码内容同构：服务器地址 + 账号 + 关注的跟任务编号） */
data class Config(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val deviceName: String = "",
    val taskIds: String = "",
    val pollSeconds: Int = 3,
    val autoStartOnOpen: Boolean = true,
    val autoStartOnBoot: Boolean = true,
    val autoRootAccessibility: Boolean = true,
    val showOverlay: Boolean = true,
    val rootWatchdog: Boolean = true,
) {
    fun save(prefs: SharedPreferences) {
        prefs.edit()
            .putString("serverUrl", serverUrl.trim().trimEnd('/'))
            .putString("username", username.trim())
            .putString("password", password)
            .putString("deviceName", deviceName.trim())
            .putString("taskIds", taskIds.trim())
            .putInt("pollSeconds", pollSeconds)
            .putBoolean("autoStartOnOpen", autoStartOnOpen)
            .putBoolean("autoStartOnBoot", autoStartOnBoot)
            .putBoolean("autoRootAccessibility", autoRootAccessibility)
            .putBoolean("showOverlay", showOverlay)
            .putBoolean("rootWatchdog", rootWatchdog)
            .apply()
    }

    /** 要轮询的跟任务编号列表 */
    fun taskIdList(): List<Long> =
        taskIds.split(',').mapNotNull { it.trim().toLongOrNull() }

    companion object {
        fun load(prefs: SharedPreferences): Config = Config(
            serverUrl = prefs.getString("serverUrl", "").orEmpty(),
            username = prefs.getString("username", "").orEmpty(),
            password = prefs.getString("password", "").orEmpty(),
            deviceName = prefs.getString("deviceName", "").orEmpty(),
            taskIds = prefs.getString("taskIds", "").orEmpty(),
            pollSeconds = prefs.getInt("pollSeconds", 3).coerceIn(2, 60),
            autoStartOnOpen = prefs.getBoolean("autoStartOnOpen", true),
            autoStartOnBoot = prefs.getBoolean("autoStartOnBoot", true),
            autoRootAccessibility = prefs.getBoolean("autoRootAccessibility", true),
            showOverlay = prefs.getBoolean("showOverlay", true),
            rootWatchdog = prefs.getBoolean("rootWatchdog", true),
        )
    }
}
