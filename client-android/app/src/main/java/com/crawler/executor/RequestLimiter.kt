package com.crawler.executor

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CancellationException

class RequestLimitException(
    val app: String, val reason: String, val retryAt: Long = 0L,
    val account: String = "", val used: Long = 0L, val limit: Long = 0L,
    val notifyKey: String = "",
    val uncertain: Boolean = false,
) : IllegalStateException(when (reason) {
    "ACCOUNT_REQUIRED" -> "请先在执行器中手动选择目标 APP 的真实账号"
    "DAILY_LIMIT" -> "目标账号今日额度已耗尽，请人工换号"
    "COOLDOWN" -> "目标 APP 请求冷却中，稍后自动检查"
    else -> if (uncertain) "原账号当日计量有丢失，请人工换号或等待次日；重新同步不会清除未知请求量"
        else "请求计数尚未可靠同步，请手动打开目标 APP 并等待 HOOK 计数通道"
})

/** Local metadata only: no URL, body, authentication header or target account credential. */
object RequestLimiter {
    private var helper: Store? = null
    private val packages = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")
    private const val FRESH_MS = 12_000L

    private class Store(context: Context) : SQLiteOpenHelper(context, "request-limits.db", null, 2) {
        override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE policies (source TEXT PRIMARY KEY,app TEXT NOT NULL,n INTEGER NOT NULL,rest INTEGER NOT NULL,q INTEGER NOT NULL,zone TEXT NOT NULL)")
            db.execSQL("CREATE INDEX policy_app ON policies(app)")
            db.execSQL("CREATE TABLE selected (app TEXT PRIMARY KEY,account TEXT NOT NULL,binding TEXT NOT NULL)")
            db.execSQL("CREATE TABLE bindings (binding TEXT PRIMARY KEY,app TEXT NOT NULL,account TEXT NOT NULL)")
            db.execSQL("CREATE TABLE counts (app TEXT NOT NULL,account TEXT NOT NULL,day TEXT NOT NULL,used INTEGER NOT NULL,PRIMARY KEY(app,account,day))")
            db.execSQL("CREATE TABLE cycles (app TEXT NOT NULL,account TEXT NOT NULL,cycle INTEGER NOT NULL,cooldown INTEGER NOT NULL,PRIMARY KEY(app,account))")
            db.execSQL("CREATE TABLE events (id TEXT PRIMARY KEY,app TEXT NOT NULL,binding TEXT NOT NULL,at INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE meters (app TEXT NOT NULL,process TEXT NOT NULL,binding TEXT NOT NULL,seen INTEGER NOT NULL,ready INTEGER NOT NULL,pending INTEGER NOT NULL,dropped INTEGER NOT NULL,PRIMARY KEY(app,process))")
            db.execSQL("CREATE TABLE IF NOT EXISTS uncertain (app TEXT NOT NULL,account TEXT NOT NULL,day TEXT NOT NULL,PRIMARY KEY(app,account,day))")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) db.execSQL("CREATE TABLE IF NOT EXISTS uncertain (app TEXT NOT NULL,account TEXT NOT NULL,day TEXT NOT NULL,PRIMARY KEY(app,account,day))")
        }
    }

    @Synchronized fun init(context: Context) {
        if (helper != null) return
        helper = Store(context.applicationContext).apply { setWriteAheadLoggingEnabled(true); writableDatabase }
    }
    private fun db(): SQLiteDatabase = helper?.writableDatabase ?: error("本地限流数据库未初始化")
    private fun cell(sql: String, vararg args: String): String? = db().rawQuery(sql, args).use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    private fun replace(table: String, values: ContentValues) {
        check(db().insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "本地计量写入失败" }
    }

    /** The backend supplies one shared policy per target app, independent of the current business. */
    @Synchronized fun applyPolicy(value: JSONObject) {
        val app = value.optString("targetApp").trim()
        if (app.isEmpty()) return
        require(packages.matches(app)) { "targetApp 必须是 Android 包名" }
        val n = value.optLong("requestLimit", 0)
        val rest = value.optLong("restSeconds", 0)
        val q = value.optLong("dailyLimit", 0)
        require(n in 0..100_000_000L && rest in 0..86400L && q in 0..100_000_000L) { "限流数值超出范围" }
        val zone = value.optString("timezone", "Asia/Shanghai").ifBlank { "Asia/Shanghai" }
        RequestLimitMath.day(System.currentTimeMillis(), zone)
        val source = app // Backend has one policy per target app; switching business never forks a bucket.
        require(source.length <= 200) { "业务标识过长" }
        replace("policies", ContentValues().apply {
            put("source", source); put("app", app); put("n", n); put("rest", rest); put("q", q); put("zone", zone)
        })
    }

    private fun policy(app: String): JSONObject? {
        var count = 0
        var n = 0L; var rest = 0L; var q = 0L; var zone = "Asia/Shanghai"
        db().rawQuery("SELECT n,rest,q,zone FROM policies WHERE app = ? ORDER BY source", arrayOf(app)).use { cursor ->
            while (cursor.moveToNext()) {
                val nextN = cursor.getLong(0); val nextRest = cursor.getLong(1); val nextQ = cursor.getLong(2)
                if (nextN > 0 && nextRest > 0) n = if (n == 0L) nextN else minOf(n, nextN)
                rest = maxOf(rest, nextRest)
                if (nextQ > 0) q = if (q == 0L) nextQ else minOf(q, nextQ)
                if (count++ == 0) zone = cursor.getString(3)
                else require(zone == cursor.getString(3)) { "同一目标 APP 的统计时区配置冲突" }
            }
        }
        return if (count == 0) null else JSONObject().put("app", app).put("requestLimit", n)
            .put("restSeconds", rest).put("dailyLimit", q).put("timezone", zone)
    }

    @Synchronized fun selectAccount(app: String, account: String) {
        require(packages.matches(app)) { "目标 APP 包名无效" }
        val normalized = account.trim()
        require(normalized.isNotEmpty() && normalized.length <= 128 && normalized.none { it.isISOControl() }) { "请输入真实目标账号的稳定标识，最多128字" }
        if (cell("SELECT account FROM selected WHERE app = ?", app) == normalized) return
        val binding = UUID.randomUUID().toString()
        val database = db()
        database.beginTransaction()
        try {
            database.insertOrThrow("bindings", null, ContentValues().apply { put("binding", binding); put("app", app); put("account", normalized) })
            replace("selected", ContentValues().apply { put("app", app); put("account", normalized); put("binding", binding) })
            database.delete("meters", "app = ?", arrayOf(app))
            database.setTransactionSuccessful()
        } finally { database.endTransaction() }
    }

    @Synchronized fun accountFor(app: String): String =
        if (helper == null) "" else cell("SELECT account FROM selected WHERE app = ?", app).orEmpty()

    /** Opaque binding prevents delayed old-account events from being charged to the new account. */
    @Synchronized fun counterConfig(app: String): JSONObject {
        if (helper == null || !packages.matches(app)) return JSONObject().put("enabled", false)
        val configured = policy(app) != null
        return JSONObject().put("enabled", configured).put("binding", cell("SELECT binding FROM selected WHERE app = ?", app).orEmpty())
            .put("timezone", policy(app)?.getString("timezone") ?: "Asia/Shanghai")
    }

    @Synchronized fun noteMeter(message: JSONObject) {
        if (helper == null || !message.has("counterReady")) return
        val app = message.optString("app")
        if (!packages.matches(app)) return
        replace("meters", ContentValues().apply {
            put("app", app); put("process", "${message.optString("process")}:${message.optLong("pid")}")
            put("binding", message.optString("counterBinding")); put("seen", System.currentTimeMillis())
            put("ready", if (message.optBoolean("counterReady")) 1 else 0)
            put("pending", message.optLong("counterPending").coerceAtLeast(0)); put("dropped", message.optLong("counterDropped").coerceAtLeast(0))
        })
    }

    /** Unknown exchanges are attributed to their original binding and occurrence day, not the sync day. */
    @Synchronized fun onLoss(app: String, eventId: String, binding: String, at: Long): Boolean {
        if (helper == null || !packages.matches(app) || !eventId.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) return false
        val p = policy(app) ?: return true
        val account = cell("SELECT account FROM bindings WHERE binding = ? AND app = ?", binding, app) ?: return false
        if (at <= 0 || at > System.currentTimeMillis() + 60_000L) return false
        val day = RequestLimitMath.day(at, p.getString("timezone"))
        if (cell("SELECT day FROM uncertain WHERE app = ? AND account = ? AND day = ?", app, account, day) == null) {
            db().insertOrThrow("uncertain", null, ContentValues().apply {
                put("app", app); put("account", account); put("day", day)
            })
        }
        return true
    }

    /** Returns true for both a new event and an acknowledged duplicate. */
    @Synchronized fun onRequest(app: String, eventId: String, binding: String, at: Long): Boolean {
        if (helper == null || !packages.matches(app) || !eventId.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) return false
        val p = policy(app) ?: return true
        val account = cell("SELECT account FROM bindings WHERE binding = ? AND app = ?", binding, app) ?: return false
        val now = System.currentTimeMillis()
        if (at <= 0 || at > now + 60_000L) return false
        val day = RequestLimitMath.day(at, p.getString("timezone"))
        val database = db()
        database.beginTransaction()
        try {
            if (cell("SELECT id FROM events WHERE id = ?", eventId) == null) {
                database.insertOrThrow("events", null, ContentValues().apply {
                    put("id", eventId); put("app", app); put("binding", binding); put("at", at)
                })
                val used = cell("SELECT used FROM counts WHERE app = ? AND account = ? AND day = ?", app, account, day)?.toLong() ?: 0L
                var cycle = 0L; var cooldown = 0L
                database.rawQuery("SELECT cycle,cooldown FROM cycles WHERE app = ? AND account = ?", arrayOf(app, account)).use {
                    if (it.moveToFirst()) { cycle = it.getLong(0); cooldown = it.getLong(1) }
                }
                val next = RequestLimitMath.advance(used, cycle, cooldown, p.getLong("requestLimit"), p.getLong("restSeconds"), at)
                replace("counts", ContentValues().apply { put("app", app); put("account", account); put("day", day); put("used", next[0]) })
                replace("cycles", ContentValues().apply { put("app", app); put("account", account); put("cycle", next[1]); put("cooldown", next[2]) })
            }
            database.setTransactionSuccessful()
            return true
        } finally { database.endTransaction() }
    }

    @Synchronized fun status(app: String): JSONObject {
        val p = policy(app) ?: return JSONObject().put("app", app).put("enabled", false).put("reason", "").put("account", "")
        val now = System.currentTimeMillis(); val day = RequestLimitMath.day(now, p.getString("timezone"))
        val account = cell("SELECT account FROM selected WHERE app = ?", app).orEmpty()
        val binding = cell("SELECT binding FROM selected WHERE app = ?", app).orEmpty()
        val used = cell("SELECT used FROM counts WHERE app = ? AND account = ? AND day = ?", app, account, day)?.toLong() ?: 0L
        val cooldown = cell("SELECT cooldown FROM cycles WHERE app = ? AND account = ?", app, account)?.toLong() ?: 0L
        var meterReady = false; var pending = 0L; var dropped = 0L; var mismatched = false
        db().rawQuery("SELECT binding,seen,ready,pending,dropped FROM meters WHERE app = ?", arrayOf(app)).use {
            while (it.moveToNext()) {
                if (now - it.getLong(1) >= FRESH_MS) continue
                pending = maxOf(pending, it.getLong(3)); dropped = maxOf(dropped, it.getLong(4))
                mismatched = mismatched || it.getString(0) != binding
                meterReady = meterReady || it.getString(0) == binding && it.getInt(2) == 1
            }
        }
        val uncertain = cell("SELECT day FROM uncertain WHERE app = ? AND account = ? AND day = ?", app, account, day) != null
        if (uncertain) dropped = maxOf(dropped, 1L)
        meterReady = meterReady && !mismatched && pending == 0L && dropped == 0L
        val enabled = p.getLong("requestLimit") > 0L && p.getLong("restSeconds") > 0L || p.getLong("dailyLimit") > 0L
        val reason = RequestLimitMath.reason(enabled, account.isNotEmpty(), meterReady, used, p.getLong("dailyLimit"), cooldown, now)
        return p.put("enabled", enabled).put("account", account).put("day", day).put("used", used)
            .put("cooldownUntil", cooldown).put("reason", reason).put("meterReady", meterReady).put("pending", pending).put("dropped", dropped).put("uncertain", uncertain)
    }

    fun checkAllowed(app: String) {
        if (app.isBlank()) return
        val state = synchronized(this) { if (helper == null) null else status(app) }
            ?: throw RequestLimitException(app, "COUNTER_NOT_READY")
        val reason = state.optString("reason")
        if (reason.isNotEmpty()) throw RequestLimitException(app, reason, state.optLong("cooldownUntil"),
            state.optString("account"), state.optLong("used"), state.optLong("dailyLimit"),
            "$app:${state.optString("account")}:${state.optString("day")}:$reason", state.optBoolean("uncertain"))
    }
    fun gateTask(app: String, active: () -> Boolean) {
        if (!active() || Thread.currentThread().isInterrupted) throw CancellationException("任务循环已停止")
        checkAllowed(app)
        if (!active()) throw CancellationException("任务循环已停止")
    }
    @Synchronized fun snapshot(): JSONArray = JSONArray().apply {
        if (helper == null) return@apply
        db().rawQuery("SELECT DISTINCT app FROM policies ORDER BY app", emptyArray()).use {
            while (it.moveToNext()) put(status(it.getString(0)))
        }
    }
}
