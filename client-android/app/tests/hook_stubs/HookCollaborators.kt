package com.crawler.executor

data class Config(val serverUrl: String = "server", val username: String = "worker", val taskIds: String = "1") {
    fun taskIdList(): List<Long> = taskIds.split(',').mapNotNull { it.toLongOrNull() }
}

object ExecutorState {
    fun log(message: String) { }
}

object RequestLimiter {
    fun counterConfig(app: String) = org.json.JSONObject().put("enabled", false)
    fun noteMeter(message: org.json.JSONObject) { }
    fun onRequest(app: String, id: String, binding: String, at: Long) = true
    fun onLoss(app: String, id: String, binding: String, at: Long) = true
}
