package com.crawler.executor

import android.content.SharedPreferences

/** 执行器连接与保活配置；执行范围由云端业务绑定管理。 */
data class Config(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val deviceName: String = "",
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
            .remove("taskIds")
            .putInt("pollSeconds", pollSeconds)
            .putBoolean("autoStartOnOpen", autoStartOnOpen)
            .putBoolean("autoStartOnBoot", autoStartOnBoot)
            .putBoolean("autoRootAccessibility", autoRootAccessibility)
            .putBoolean("showOverlay", showOverlay)
            .putBoolean("rootWatchdog", rootWatchdog)
            .apply()
    }

    companion object {
        fun load(prefs: SharedPreferences): Config = Config(
            serverUrl = prefs.getString("serverUrl", "").orEmpty(),
            username = prefs.getString("username", "").orEmpty(),
            password = prefs.getString("password", "").orEmpty(),
            deviceName = prefs.getString("deviceName", "").orEmpty(),
            pollSeconds = prefs.getInt("pollSeconds", 3).coerceIn(2, 60),
            autoStartOnOpen = prefs.getBoolean("autoStartOnOpen", true),
            autoStartOnBoot = prefs.getBoolean("autoStartOnBoot", true),
            autoRootAccessibility = prefs.getBoolean("autoRootAccessibility", true),
            showOverlay = prefs.getBoolean("showOverlay", true),
            rootWatchdog = prefs.getBoolean("rootWatchdog", true),
        )
    }
}
