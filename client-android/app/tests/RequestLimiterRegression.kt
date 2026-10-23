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
private fun preparationDenied(reason:String) {
    try {RequestLimiter.checkAppPreparation(APP);error("preparation bypassed $reason")}
    catch(error:RequestLimitException){check(error.reason==reason){"${error.reason} != $reason"}}
}
fun main() {
    val context=android.content.Context()
    RequestLimiter.init(context)
    RequestLimiter.applyPolicy(policy())
    denied("ACCOUNT_REQUIRED")
    preparationDenied("ACCOUNT_REQUIRED")
    RequestLimiter.selectAccount(APP,"target-account-A")
    val old=binding()
    denied("COUNTER_NOT_READY")
    check(!RequestLimiter.checkAppPreparation(APP)) // Stale/no meter can only prepare the target, not ordinary actions.
    ready();RequestLimiter.checkAllowed(APP)
    check(RequestLimiter.checkAppPreparation(APP))
    val earlier=System.currentTimeMillis()-20_000
    repeat(3){check(RequestLimiter.onRequest(APP,"same-event-$it",old,earlier))}
    check(RequestLimiter.status(APP).getLong("used")==3L)
    check(RequestLimiter.onRequest(APP,"same-event-0",old,earlier))
    check(RequestLimiter.status(APP).getLong("used")==3L) // Mirror/transport retries cannot double count.
    RequestLimiter.checkAllowed(APP) // Historical cooldown has already ended.
    check(RequestLimiter.onRequest(APP,"fourth",old,System.currentTimeMillis()))
    check(RequestLimiter.onRequest(APP,"fifth",old,System.currentTimeMillis()))
    denied("DAILY_LIMIT")
    preparationDenied("DAILY_LIMIT")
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
    preparationDenied("COOLDOWN")
    RequestLimiter.selectAccount(APP,"target-account-C")
    ready(pending=1);denied("COUNTER_NOT_READY")
    try { RequestLimiter.checkAppPreparation(APP); error("preparation bypassed pending events") } catch (_:RequestLimitException) {}
    ready(dropped=1);denied("COUNTER_NOT_READY")
    try { RequestLimiter.checkAppPreparation(APP); error("preparation bypassed dropped events") } catch (_:RequestLimitException) {}
    RequestLimiter.noteMeter(JSONObject().put("app",APP).put("counterReady",true).put("counterBinding","wrong-binding"))
    try { RequestLimiter.checkAppPreparation(APP); error("preparation bypassed mismatched binding") } catch (_:RequestLimitException) {}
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
    try { RequestLimiter.checkAppPreparation(APP); error("preparation bypassed unknown loss") } catch (e:RequestLimitException) {check(e.uncertain)}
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
    val xhs="com.xingin.xhs"
    val uidA="111111111111111111111111";val uidB="222222222222222222222222"
    RequestLimiter.applyPolicy(policy(xhs,0,0,5))
    RequestLimiter.requireAutoAccount(xhs)
    fun identityDenied(reason:String, expected:String=binding(xhs)) {
        try{RequestLimiter.checkIdentity(xhs,expected);error("expected identity $reason")}
        catch(e:RequestLimitException){check(e.reason==reason)}
    }
    identityDenied("ACCOUNT_DETECTING")
    RequestLimiter.detectAccount(xhs,uidA,"昵称A","123")
    val autoBinding=binding(xhs)
    ready(xhs);check(RequestLimiter.status(xhs).getString("nickname")=="昵称A")
    RequestLimiter.onRequest(xhs,"auto-A",autoBinding,System.currentTimeMillis())
    RequestLimiter.detectAccount(xhs,uidA,"昵称更新","123")
    check(binding(xhs)==autoBinding&&RequestLimiter.status(xhs).getLong("used")==1L)
    RequestLimiter.autoAccountUnavailable(xhs,"LOGGED_OUT");identityDenied("ACCOUNT_LOGGED_OUT")
    RequestLimiter.autoAccountUnavailable(xhs,"UNAVAILABLE");identityDenied("ACCOUNT_UNAVAILABLE")
    check(RequestLimiter.accountFor(xhs)==uidA) // Late old events retain attribution; cannot authorize actions.
    RequestLimiter.detectAccount(xhs,uidB,"昵称B","456")
    identityDenied("ACCOUNT_CHANGED",autoBinding)
    check(RequestLimiter.status(xhs).getLong("used")==0L)
    RequestLimiter.onRequest(xhs,"late-auto-A",autoBinding,System.currentTimeMillis())
    check(RequestLimiter.status(xhs).getLong("used")==0L)
    RequestLimiter.detectAccount(xhs,uidA,"昵称A","123")
    check(RequestLimiter.status(xhs).getLong("used")==2L)
    val profileBinding=binding(xhs)
    helper.set(null,null);RequestLimiter.init(context)
    check(RequestLimiter.status(xhs).getString("nickname")=="昵称A"&&binding(xhs)==profileBinding)
    // A new app process requires a fresh proof, even though display metadata survives.
    val identities=RequestLimiter::class.java.getDeclaredField("identities").apply{isAccessible=true}
    @Suppress("UNCHECKED_CAST") val identityMap=identities.get(null) as MutableMap<String,Any>
    val proof=identityMap.getValue(xhs)
    proof.javaClass.getDeclaredField("checkedNanos").apply{isAccessible=true}
        .setLong(proof,System.nanoTime()-13_000_000_000L)
    identityDenied("ACCOUNT_UNAVAILABLE")
    check(RequestLimiter.status(xhs).getString("reason")=="ACCOUNT_UNAVAILABLE")
    identityMap.clear()
    RequestLimiter.requireAutoAccount(xhs);identityDenied("ACCOUNT_DETECTING")
    RequestLimiter.detectAccount(xhs,uidA,"昵称A","123")
    check(RequestLimiter.status(xhs).getLong("used")==2L&&binding(xhs)==profileBinding)
    RequestLimiter.selectAccount(xhs,"manually-overridden")
    identityDenied("ACCOUNT_UNAVAILABLE")
    RequestLimiter.detectAccount(xhs,uidA,"昵称A","123")
    check(RequestLimiter.status(xhs).getLong("used")==2L)
    println("PASS: production RequestLimiter policy/account/SQLite seam, event dedup, old-account delivery, persisted quota/cooldown, loss-day/account isolation and restart retention, meter readiness, cancellation and timezone")
}
