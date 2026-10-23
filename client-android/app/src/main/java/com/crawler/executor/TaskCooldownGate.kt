package com.crawler.executor

/** Discovery optimization only. The caller must recheck the authoritative quota before claiming. */
internal class TaskCooldownGate(
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Wait(val app: String, val binding: String, val retryAtMillis: Long, val remainingMillis: Long)
    data class Resumed(val app: String, val binding: String, val retryAtMillis: Long)
    private data class Entry(val binding: String, val retryAt: Long, val started: Long, val minimumDelay: Long)
    private val waiting = linkedMapOf<String, Entry>()
    private val resumed = linkedMapOf<String, Resumed>()

    /** True only for entering a new wait, never for every candidate or repeated deadline observation. */
    @Synchronized
    fun defer(app: String, binding: String, retryAtMillis: Long): Boolean {
        require(app.isNotBlank() && binding.isNotBlank()) { "冷却等待必须固定目标与账号绑定" }
        val nowWall = wallMillis()
        val nowElapsed = elapsedMillis()
        val existing = entry(app, binding, nowWall, nowElapsed)
        val delay = positiveDifference(retryAtMillis, nowWall)
        if (delay == 0L) return false
        // Re-reading one fixed cutoff must not recreate its monotonic budget.
        if (existing != null && existing.retryAt == retryAtMillis) return false
        waiting[app] = Entry(binding, retryAtMillis, nowElapsed, delay)
        // A newly observed wait supersedes an undelivered recovery notice for this app.
        resumed.remove(app)
        return existing == null
    }

    /** Binding changes invalidate the old account's pause rather than inheriting its cutoff. */
    @Synchronized
    fun blocked(app: String, binding: String): Wait? {
        val nowWall = wallMillis()
        val nowElapsed = elapsedMillis()
        val item = entry(app, binding, nowWall, nowElapsed) ?: return null
        return Wait(app, binding, item.retryAt, remaining(item, nowWall, nowElapsed))
    }

    /** Expiry is announced once, including waits which had no later candidate on the current page. */
    @Synchronized
    fun drainResumed(): List<Resumed> {
        val nowWall = wallMillis()
        val nowElapsed = elapsedMillis()
        for ((app, item) in waiting.toMap()) entry(app, item.binding, nowWall, nowElapsed)
        return resumed.values.toList().also { resumed.clear() }
    }

    /** A policy/account change is not a completed cooldown and must not emit a recovery notice. */
    @Synchronized
    fun invalidate(app: String): Boolean {
        val hadWait = waiting.remove(app) != null
        val hadNotice = resumed.remove(app) != null
        return hadWait || hadNotice
    }

    @Synchronized
    fun retainApps(apps: Set<String>) { waiting.keys.retainAll(apps); resumed.keys.retainAll(apps) }

    @Synchronized
    fun clear() { waiting.clear(); resumed.clear() }

    private fun entry(app: String, binding: String, nowWall: Long, nowElapsed: Long): Entry? {
        if (resumed[app]?.binding?.let { it != binding } == true) resumed.remove(app)
        val item = waiting[app] ?: return null
        if (item.binding != binding) { invalidate(app); return null }
        if (remaining(item, nowWall, nowElapsed) > 0) return item
        waiting.remove(app)
        resumed[app] = Resumed(app, item.binding, item.retryAt)
        return null
    }

    private fun remaining(item: Entry, nowWall: Long, nowElapsed: Long): Long {
        val elapsed = positiveDifference(nowElapsed, item.started).coerceAtMost(item.minimumDelay)
        // Both clocks must have elapsed. A wall-clock jump cannot release early;
        // a rollback conservatively keeps the persisted absolute cutoff in force.
        return maxOf(positiveDifference(item.retryAt, nowWall), item.minimumDelay - elapsed)
    }

    private fun positiveDifference(later: Long, earlier: Long): Long = when {
        later <= earlier -> 0
        earlier < 0 && later > Long.MAX_VALUE + earlier -> Long.MAX_VALUE
        else -> later - earlier
    }
}
