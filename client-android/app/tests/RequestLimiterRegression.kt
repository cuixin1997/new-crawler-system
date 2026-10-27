package com.crawler.executor

import org.json.JSONObject
import java.util.concurrent.CancellationException
import android.database.sqlite.SQLiteOpenHelper
import java.time.LocalDateTime
import java.time.ZoneId

private const val APP="com.example.target"
private fun policy(app:String=APP,n:Long=3,rest:Long=10,q:Long=5)=JSONObject().put("targetApp",app)
    .put("requestLimit",n).put("restSeconds",rest).put("dailyLimit",q).put("timezone","Asia/Shanghai")
private fun binding(app:String=APP)=RequestLimiter.counterConfig(app).getString("binding")
private fun ready(app:String=APP,pending:Long=0,dropped:Long=0,mode:String?="hook-rules-v1",scopeReady:Boolean=true,
    counterReady:Boolean=true,process:String="",pid:Long=0)=RequestLimiter.noteMeter(JSONObject()
    .put("app",app).put("counterReady",counterReady).put("counterBinding",binding(app)).put("counterPending",pending).put("counterDropped",dropped)
    .put("counterScopeReady",scopeReady).put("process",process).put("pid",pid)
    .also{if(mode!=null)it.put("counterMode",mode)})
private fun denied(reason:String) {
    try {RequestLimiter.checkAllowed(APP);error("expected $reason")}
    catch(error:RequestLimitException){check(error.reason==reason){"${error.reason} != $reason"}}
}
private fun preparationDenied(reason:String) {
    try {RequestLimiter.checkAppPreparation(APP);error("preparation bypassed $reason")}
    catch(error:RequestLimitException){check(error.reason==reason){"${error.reason} != $reason"}}
}

/** Direct production arithmetic: a cooling request may count daily without renewing the same rest. */
private fun fixedCooldownArithmetic() {
    var assertions=0
    fun verify(value:Boolean,message:String) {check(value){message};assertions++}
    fun advance(state:LongArray,at:Long)=RequestLimitMath.advance(state[0],state[1],state[2],3,10,at)
    var state=longArrayOf(0,0,0)
    for(at in longArrayOf(1000,1001,1002))state=advance(state,at)
    verify(state.contentEquals(longArrayOf(3,0,11002)),"threshold starts exactly one rest window")
    val deadline=state[2]
    for(at in longArrayOf(2000,3000,4000,5000,6000,7000,8000,9000,11001)) {
        val beforeUsed=state[0]
        state=advance(state,at)
        verify(state[0]==beforeUsed+1&&state[1]==0L&&state[2]==deadline,
            "each request before the fixed deadline counts daily without advancing cycle/rest at $at")
    }
    verify(RequestLimitMath.reason(true,true,true,state[0],0,deadline,deadline-1)=="COOLDOWN","rest applies until the millisecond before cutoff")
    verify(RequestLimitMath.reason(true,true,true,state[0],0,deadline,deadline).isEmpty(),"rest ends exactly at cutoff")
    state=advance(state,deadline)
    verify(state[1]==1L&&state[2]==deadline,"request exactly at cutoff starts the next cycle")
    val afterCutoff=state.clone()
    state=advance(state,5000)
    verify(state[0]==afterCutoff[0]+1&&state[1]==afterCutoff[1]&&state[2]==deadline,
        "delayed cooling event must neither advance nor erase an already started next cycle")
    state=advance(state,deadline+1)
    verify(state[1]==2L&&state[2]==deadline,"next request after cutoff continues the fresh cycle")
    state=advance(state,deadline+2)
    verify(state[1]==0L&&state[2]==deadline+10002,"only the next full cycle starts a new rest")
    val oldDeadline=state[2]
    state=advance(state,deadline-1)
    verify(state[1]==0L&&state[2]==oldDeadline,"old outbox events cannot push a later rest backward or forward")
    val carried=advance(longArrayOf(99,2,oldDeadline),deadline+10)
    verify(carried.contentEquals(longArrayOf(100,2,oldDeadline)),"an in-rest observation preserves existing cycle state instead of adding or erasing it")
    val saturated=RequestLimitMath.advance(Long.MAX_VALUE,0,oldDeadline,3,10,deadline+10)
    verify(saturated[0]==Long.MAX_VALUE&&saturated[1]==0L&&saturated[2]==oldDeadline,"daily saturation remains stable while cooling")
    val dailyOnly=RequestLimitMath.advance(0,0,0,0,0,1000)
    verify(dailyOnly[0]==1L&&dailyOnly[2]==0L,"disabled cyclic rest still records daily usage")
    println("PASS: $assertions production cooldown arithmetic checks: fixed rest, exact cutoff, multiple groups and delayed order")
}

/** Same persistent RequestLimiter storage seam as the app; restarting the helper never resets deadlines. */
private fun fixedCooldownPersistence(context:android.content.Context) {
    var assertions=0
    fun verify(value:Boolean,message:String) {check(value){message};assertions++}
    val helper=RequestLimiter::class.java.getDeclaredField("helper").apply{isAccessible=true}
    fun restart() {helper.set(null,null);RequestLimiter.init(context)}
    fun stored(table:String,column:String,app:String,account:String,day:String?=null):Long {
        val db=(helper.get(null) as SQLiteOpenHelper).writableDatabase
        val sql="SELECT $column FROM $table WHERE app = ? AND account = ?"+(if(day==null)"" else " AND day = ?")
        val args=if(day==null)arrayOf(app,account)else arrayOf(app,account,day)
        return db.rawQuery(sql,args).use{if(it.moveToFirst())it.getLong(0)else 0L}
    }
    val live="com.example.cooldown.live"
    RequestLimiter.applyPolicy(policy(live,n=3,rest=60,q=0));RequestLimiter.selectAccount(live,"live-account");ready(live)
    val token=binding(live);val now=System.currentTimeMillis()-500
    val liveDay=RequestLimitMath.day(now,"Asia/Shanghai")
    repeat(3){verify(RequestLimiter.onRequest(live,"live-start-$it",token,now),"initial request accepted")}
    val started=RequestLimiter.status(live)
    val deadline=started.getLong("cooldownUntil")
    verify(deadline==now+60_000&&started.getString("reason")=="COOLDOWN","persisted initial rest uses the request occurrence timestamp")
    restart()
    val resumed=RequestLimiter.status(live)
    verify(resumed.getLong("cooldownUntil")==deadline&&resumed.getString("reason")=="COOLDOWN","immediate stop/start retains the original absolute cutoff")
    verify(stored("counts","used",live,"live-account",liveDay)==3L,"restart itself creates no request charge")
    repeat(9){verify(RequestLimiter.onRequest(live,"live-cooling-$it",token,now),"cooling request accepted for daily accounting")}
    val cooling=RequestLimiter.status(live)
    verify(cooling.getLong("cooldownUntil")==deadline&&stored("counts","used",live,"live-account",liveDay)==12L,"multiple background groups do not renew persisted rest")
    verify(stored("cycles","cycle",live,"live-account")==0L,"cooling requests do not consume the next group")
    verify(RequestLimiter.onRequest(live,"live-cooling-0",token,now),"duplicate delivery acknowledged")
    verify(stored("counts","used",live,"live-account",liveDay)==12L&&RequestLimiter.status(live).getLong("cooldownUntil")==deadline,
        "duplicate transport delivery changes neither daily usage nor rest")
    restart()
    verify(RequestLimiter.status(live).getLong("cooldownUntil")==deadline,"a later restart still preserves the same cutoff")
    val expired="com.example.cooldown.expired"
    RequestLimiter.applyPolicy(policy(expired,n=2,rest=1,q=0));RequestLimiter.selectAccount(expired,"expired-account");ready(expired)
    val expiredToken=binding(expired);val earlier=System.currentTimeMillis()-30_000
    verify(RequestLimiter.onRequest(expired,"expired-a",expiredToken,earlier),"old event a accepted")
    verify(RequestLimiter.onRequest(expired,"expired-b",expiredToken,earlier+1),"old event b accepted")
    val expiredDeadline=RequestLimiter.status(expired).getLong("cooldownUntil")
    restart();ready(expired)
    verify(RequestLimiter.status(expired).getLong("cooldownUntil")==expiredDeadline&&RequestLimiter.status(expired).getString("reason").isEmpty(),
        "restart after expiry does not create another rest window")
    RequestLimiter.checkAllowed(expired)
    verify(RequestLimiter.onRequest(expired,"expired-delayed",expiredToken,earlier+200),"late event inside the old rest accepted")
    verify(RequestLimiter.status(expired).getString("reason").isEmpty()&&stored("cycles","cycle",expired,"expired-account")==0L,
        "flushing a delayed cooling event after restart does not begin or renew rest")
    val dayApp="com.example.cooldown.day";val account="day-account"
    RequestLimiter.applyPolicy(policy(dayApp,n=2,rest=10,q=0));RequestLimiter.selectAccount(dayApp,account)
    val dayToken=binding(dayApp)
    val threshold=LocalDateTime.of(2024,1,1,23,59,59).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
    verify(RequestLimiter.onRequest(dayApp,"day-before",dayToken,threshold-1),"cross-day first event accepted")
    verify(RequestLimiter.onRequest(dayApp,"day-threshold",dayToken,threshold),"cross-day threshold accepted")
    val crossDeadline=threshold+10_000
    verify(RequestLimiter.onRequest(dayApp,"day-cooling",dayToken,threshold+2000),"next-day cooling event accepted")
    verify(stored("counts","used",dayApp,account,"2024-01-01")==2L&&stored("counts","used",dayApp,account,"2024-01-02")==1L,
        "daily accounting follows occurrence date across midnight during rest")
    verify(stored("cycles","cooldown",dayApp,account)==crossDeadline&&stored("cycles","cycle",dayApp,account)==0L,
        "midnight does not renew the fixed cross-day rest")
    verify(RequestLimiter.onRequest(dayApp,"day-next-cycle",dayToken,crossDeadline),"exact cross-day cutoff event accepted")
    verify(RequestLimiter.onRequest(dayApp,"day-late-cooling",dayToken,threshold+1000),"out-of-order cross-day cooling event accepted")
    verify(stored("counts","used",dayApp,account,"2024-01-02")==3L&&stored("cycles","cycle",dayApp,account)==1L,
        "late cooling delivery counts on its own day without erasing the next cycle")
    restart()
    verify(stored("cycles","cooldown",dayApp,account)==crossDeadline&&stored("cycles","cycle",dayApp,account)==1L,
        "out-of-order accounting and cycle state survive restart")
    println("PASS: $assertions production persistent cooldown checks: immediate/expired restart, background groups, duplicate/late and cross-day events")
}

private fun scopedMeterProofs(context:android.content.Context) {
    var assertions=0
    fun verify(value:Boolean,message:String) {check(value){message};assertions++}
    val app="com.example.scope.meter"
    RequestLimiter.applyPolicy(policy(app,n=3,rest=10,q=50));RequestLimiter.selectAccount(app,"scope-account")
    fun blocked(message:String) {verify(RequestLimiter.status(app).getString("reason")=="COUNTER_NOT_READY",message)}
    fun allowed(message:String) {verify(RequestLimiter.status(app).getString("reason").isEmpty(),message);RequestLimiter.checkAllowed(app)}
    ready(app,process="main",pid=1);allowed("one scoped injected process establishes fresh proof")
    ready(app,mode=null,process="legacy",pid=2)
    blocked("a fresh legacy process blocks even alongside a correctly scoped process")
    ready(app,process="legacy",pid=2)
    allowed("same process replacing its legacy report with scoped proof recovers readiness")
    ready(app,scopeReady=false,process="worker",pid=3)
    blocked("rule inspection failure in any fresh process invalidates the shared scope proof")
    ready(app,counterReady=false,process="worker",pid=3)
    allowed("scope-ready idle child without an installed interceptor does not invalidate active proof")
    ready(app,counterReady=false,process="legacy",pid=2)
    allowed("another idle scoped child also leaves the active main process usable")
    ready(app,counterReady=false,process="main",pid=1)
    blocked("idle reports alone cannot stand in for an installed scoped interceptor")
    ready(app,process="main",pid=1);allowed("fresh main injection restores readiness")
    ready(app,mode="all-traffic",counterReady=false,process="worker",pid=3)
    blocked("an idle legacy-mode report still proves the process scope is incompatible")
    ready(app,counterReady=false,process="worker",pid=3);allowed("same idle process recovers when scope inspection is valid")
    val token=binding(app)
    verify(RequestLimiter.onRequest(app,"scope-retained-event",token,System.currentTimeMillis()),"pre-restart scoped event accepted")
    val before=RequestLimiter.status(app)
    val helper=RequestLimiter::class.java.getDeclaredField("helper").apply{isAccessible=true}
    helper.set(null,null);RequestLimiter.init(context)
    blocked("new executor process must not trust old ready=1 rows persisted on disk")
    val after=RequestLimiter.status(app)
    verify(binding(app)==token&&after.getLong("used")==before.getLong("used")&&after.getLong("cooldownUntil")==before.getLong("cooldownUntil"),
        "clearing transient meter proof preserves binding, daily usage and cooldown")
    ready(app,process="main",pid=1);allowed("fresh report after restart establishes proof again")
    verify(RequestLimiter.onRequest(app,"scope-retained-event",token,System.currentTimeMillis()),"duplicate event after meter reset acknowledged")
    verify(RequestLimiter.status(app).getLong("used")==before.getLong("used"),"meter reset preserves durable event deduplication")
    println("PASS: $assertions scoped meter checks: mixed processes, inspection failure, idle injection and restart proof invalidation")
}
fun main() {
    val context=android.content.Context()
    RequestLimiter.init(context)
    RequestLimiter.applyPolicy(policy())
    denied("ACCOUNT_REQUIRED")
    preparationDenied("ACCOUNT_REQUIRED")
    val firstBindingGeneration=RequestLimiter.bindingGeneration()
    RequestLimiter.selectAccount(APP,"target-account-A")
    check(RequestLimiter.bindingGeneration()==firstBindingGeneration+1)
    RequestLimiter.selectAccount(APP,"target-account-A")
    check(RequestLimiter.bindingGeneration()==firstBindingGeneration+1) // Repeated identity checks do not invalidate admission caches.
    val old=binding()
    check(RequestLimiter.bindingForAccount(APP,"target-account-A")==old)
    check(RequestLimiter.bindingForAccount(APP,"other-account")==null)
    check(RequestLimiter.bindingForAccount(APP,"")==null)
    denied("COUNTER_NOT_READY")
    check(!RequestLimiter.checkAppPreparation(APP)) // Stale/no meter can only prepare the target, not ordinary actions.
    ready(mode=null);denied("COUNTER_NOT_READY") // Old full-traffic modules cannot prove scoped accounting.
    ready(mode="all-traffic");denied("COUNTER_NOT_READY")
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
    RequestLimiter.noteMeter(JSONObject().put("app",APP).put("counterReady",true).put("counterBinding","wrong-binding")
        .put("counterMode","hook-rules-v1").put("counterScopeReady",true))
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
    RequestLimiter.autoAccountUnavailable(xhs,"SWITCHING");identityDenied("ACCOUNT_SWITCHING")
    RequestLimiter.autoAccountUnavailable(xhs,"UNAVAILABLE")
    check(RequestLimiter.accountFor(xhs)==uidA) // Late old events retain attribution; cannot authorize actions.
    RequestLimiter.detectAccount(xhs,uidB,"昵称B","456")
    identityDenied("ACCOUNT_CHANGED",autoBinding)
    check(RequestLimiter.status(xhs).getLong("used")==0L)
    RequestLimiter.onRequest(xhs,"late-auto-A",autoBinding,System.currentTimeMillis())
    check(RequestLimiter.status(xhs).getLong("used")==0L)
    RequestLimiter.detectAccount(xhs,uidA,"昵称A","123")
    check(RequestLimiter.status(xhs).getLong("used")==2L)
    fixedCooldownArithmetic()
    fixedCooldownPersistence(context)
    scopedMeterProofs(context)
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
