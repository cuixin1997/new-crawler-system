package com.crawler.executor

/** One process-wide owner for task claiming and remote device writes. No network under this lock. */
internal object DeviceOperationArbiter {
    private var taskOwner: Any? = null
    private var taskId = 0L
    private var runCount = 0L
    private var leaseId = ""
    private var expiresAt = 0L
    private var writes = 0

    @Synchronized private fun expire(now: Long = System.currentTimeMillis()) {
        if (expiresAt <= now) { leaseId = ""; expiresAt = 0 }
    }
    @Synchronized fun beginTask(): Any? {
        expire()
        if (taskOwner != null || leaseId.isNotEmpty() || writes > 0) return null
        return Any().also { taskOwner = it }
    }
    @Synchronized fun taskStarted(owner: Any, id: Long, round: Long) {
        check(taskOwner === owner)
        taskId = id; runCount = round
    }
    @Synchronized fun endTask(owner: Any) {
        if (taskOwner === owner) { taskOwner = null; taskId = 0; runCount = 0 }
    }
    @Synchronized fun acquire(id: String, until: Long) {
        expire()
        require(id.matches(Regex("[A-Za-z0-9_-]{16,128}"))) { "INVALID_LEASE" }
        require(until > System.currentTimeMillis() && until <= System.currentTimeMillis() + 300_000) { "INVALID_LEASE_EXPIRY" }
        check(taskOwner == null && writes == 0) { "DEVICE_BUSY" }
        check(leaseId.isEmpty() || leaseId == id) { "DEVICE_BUSY" }
        leaseId = id; expiresAt = until
    }
    @Synchronized fun valid(id: String): Boolean { expire(); return id.isNotEmpty() && leaseId == id }
    @Synchronized fun release(id: String) {
        if (id.isNotEmpty() && leaseId == id) { leaseId = ""; expiresAt = 0 }
    }
    @Synchronized fun disconnect() { leaseId = ""; expiresAt = 0 }
    @Synchronized fun beginWrite(id: String): AutoCloseable {
        check(valid(id) && taskOwner == null) { "DEBUG_LEASE_REQUIRED" }
        writes++
        return object : AutoCloseable {
            private var closed = false
            override fun close() = synchronized(this@DeviceOperationArbiter) {
                if (!closed) { closed = true; writes-- }
            }
        }
    }
    @Synchronized fun state(): Map<String, Any> {
        expire()
        return mapOf("taskRunning" to (taskOwner != null), "taskId" to taskId, "runCount" to runCount,
            "debugLeaseActive" to leaseId.isNotEmpty(), "debugLeaseExpiresAt" to expiresAt,
            "deviceWriteRunning" to (writes > 0))
    }
}
