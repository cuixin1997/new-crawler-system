package com.crawler.executor

import org.json.JSONObject
import java.util.concurrent.CancellationException

private const val APP="com.example.target"
private fun policy(app:String=APP,n:Long=3,rest:Long=10,q:Long=5)=JSONObject().put("targetApp",app)
    .put("requestLimit",n).put("restSeconds",rest).put("dailyLimit",q).put("timezone","Asia/Shanghai")
private fun binding(app:String=APP)=RequestLimiter.counterConfig(app).getString("binding")
private fun ready(app:String=APP,pending:Long=0,dropped:Long=0)=RequestLimiter.noteMeter(JSONObject()
    .put("app",app).put("counterReady",true).put("counterBinding",binding(app)).put("counterPending",pending).put("counterDropped",dropped))
private fun denied(reason:String) {
    try {RequestLimiter.checkAllowed(APP);error("expected $reason")}
    catch(error:RequestLimitException){check(error.reason==reason){"${error.reason} != $reason"}}
}
fun main() {
    val context=android.content.Context()
    RequestLimiter.init(context)
    RequestLimiter.applyPolicy(policy())
    denied("ACCOUNT_REQUIRED")
    RequestLimiter.selectAccount(APP,"target-account-A")
    val old=binding()
    denied("COUNTER_NOT_READY")
    ready();RequestLimiter.checkAllowed(APP)
    val earlier=System.currentTimeMillis()-20_000
    repeat(3){check(RequestLimiter.onRequest(APP,"same-event-$it",old,earlier))}
    check(RequestLimiter.status(APP).getLong("used")==3L)
    check(RequestLimiter.onRequest(APP,"same-event-0",old,earlier))
    check(RequestLimiter.status(APP).getLong("used")==3L) // Mirror/transport retries cannot double count.
    RequestLimiter.checkAllowed(APP) // Historical cooldown has already ended.
    check(RequestLimiter.onRequest(APP,"fourth",old,System.currentTimeMillis()))
    check(RequestLimiter.onRequest(APP,"fifth",old,System.currentTimeMillis()))
    denied("DAILY_LIMIT")
    RequestLimiter.selectAccount(APP,"target-account-B")
    check(RequestLimiter.accountFor(APP)=="target-account-B" && RequestLimiter.status(APP).getLong("used")==0L)
    ready();RequestLimiter.checkAllowed(APP)
    check(RequestLimiter.onRequest(APP,"late-old-account",old,System.currentTimeMillis()))
    check(RequestLimiter.status(APP).getLong("used")==0L) // Old outbox keeps its original binding.
    RequestLimiter.selectAccount(APP,"target-account-A")
    check(binding()!=old && RequestLimiter.status(APP).getLong("used")==6L)
    denied("DAILY_LIMIT") // Switching back never grants a fresh bucket.
    RequestLimiter.applyPolicy(policy().put("bizCode","another_business"))
    check(RequestLimiter.status(APP).getLong("used")==6L)
    val helper=RequestLimiter::class.java.getDeclaredField("helper").apply{isAccessible=true}
    helper.set(null,null);RequestLimiter.init(context)
    check(RequestLimiter.accountFor(APP)=="target-account-A" && RequestLimiter.status(APP).getLong("used")==6L)
    RequestLimiter.applyPolicy(policy(q=100))
    denied("COOLDOWN") // The sixth request crossed the next cooldown boundary.
    RequestLimiter.selectAccount(APP,"target-account-C")
    ready(pending=1);denied("COUNTER_NOT_READY")
    ready(dropped=1);denied("COUNTER_NOT_READY")
    ready();RequestLimiter.checkAllowed(APP)
    // A late loss report belongs to its occurrence day and original account, not the sync day/account.
    val lossBinding=binding()
    check(RequestLimiter.onLoss(APP,"old-day-loss",lossBinding,System.currentTimeMillis()-86_400_000))
    ready();RequestLimiter.checkAllowed(APP)
    RequestLimiter.selectAccount(APP,"target-account-D")
    check(RequestLimiter.onLoss(APP,"today-loss",lossBinding,System.currentTimeMillis()))
    ready();RequestLimiter.checkAllowed(APP)
    RequestLimiter.selectAccount(APP,"target-account-C")
    ready();denied("COUNTER_NOT_READY")
    check(RequestLimiter.status(APP).getBoolean("uncertain"))
    check(RequestLimiter.onLoss(APP,"today-loss",lossBinding,System.currentTimeMillis()))
    ready();denied("COUNTER_NOT_READY") // Sync/reselection must never erase an unknown same-day count.
    helper.set(null,null);RequestLimiter.init(context)
    ready();denied("COUNTER_NOT_READY")
    RequestLimiter.selectAccount(APP,"target-account-D")
    ready();RequestLimiter.checkAllowed(APP)
    try {RequestLimiter.gateTask(APP){false};error("cancel was ignored")}catch(_:CancellationException){}
    RequestLimiter.applyPolicy(policy("com.example.other",0,0,0))
    RequestLimiter.checkAllowed("com.example.other") // Defaults disabled, no account demanded.
    check(RequestLimitMath.day(1_700_006_400_000L,"Asia/Shanghai")!=RequestLimitMath.day(1_700_006_400_000L,"America/Los_Angeles"))
    val next=RequestLimitMath.advance(99,2,0,3,60,123_000)
    check(next.contentEquals(longArrayOf(100,0,183_000)))
    try {RequestLimiter.applyPolicy(policy().put("timezone","Not/AZone"));error("bad zone accepted")}catch(_:IllegalArgumentException){}
    check(RequestLimiter.snapshot().length()==2)
    println("PASS: production RequestLimiter policy/account/SQLite seam, event dedup, old-account delivery, persisted quota/cooldown, loss-day/account isolation and restart retention, meter readiness, cancellation and timezone")
}
