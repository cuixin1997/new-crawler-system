package com.crawler.executor

data class Config(val serverUrl: String = "server", val username: String = "worker", val taskIds: String = "1") {
    fun taskIdList(): List<Long> = taskIds.split(',').mapNotNull { it.toLongOrNull() }
}

object ExecutorState {
    fun log(message: String) { }
}
