package com.crawler.executor

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.QueryProbe
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Local collaborators around production pullCandidate, quota storage and cooldown/hint classes. */
internal class CloudClient(private val runtime: (Long) -> JSONObject) {
    var runtimeCalls=0;var pullCalls=0
    var onPull:(()->Unit)?=null
    fun runtimeConfig(id:Long,guard:TaskCallGuard):JSONObject {guard.check();runtimeCalls++;return runtime(id)}
    fun pull(id:Long,device:String,guard:TaskCallGuard):JSONObject {
        guard.check();pullCalls++;onPull?.invoke();guard.check()
        return JSONObject().put("claimed",true).put("task",JSONObject().put("taskId",id).put("runCount",1))
    }
}
internal object ExecutorState {
    data class Ui(val currentTask:String="",val status:String="")
    var ui=Ui();val messages=mutableListOf<String>();var onUpdate:(()->Unit)?=null
    fun update(transform:(Ui)->Ui){ui=transform(ui);onUpdate?.invoke()}
    fun log(line:String){messages.add(line)}
    fun clear(){ui=Ui();messages.clear();onUpdate=null}
}
internal object PyRunner {var busy=false;fun isBusy()=busy}
internal object Capability {fun isReady(context:Context,cap:String)=true to "";fun label(cap:String)=cap}
internal object TargetAccountDetector {fun prepare(app:String){}}
internal object TargetAppPreparation {fun prepare(context:Context,app:String,binding:String,active:()->Boolean):Boolean=active()}

object TaskCooldownIntegrationRegression {
    private var checks=0
    private var sequence=0
    private fun verify(value:Boolean,label:String){check(value){label};checks++}
    private data class Clock(var wall:Long=System.currentTimeMillis(),var elapsed:Long=System.nanoTime()/1_000_000L){
        fun gate()=TaskCooldownGate({wall},{elapsed})
        fun tick(ms:Long){wall+=ms;elapsed+=ms}
    }
    private fun policy(app:String,n:Long=1,rest:Long=60)=JSONObject().put("bizCode","biz.$app").put("targetApp",app)
        .put("requestLimit",n).put("restSeconds",rest).put("dailyLimit",0).put("timezone","Asia/Shanghai")
    private fun ready(app:String)=RequestLimiter.noteMeter(JSONObject().put("app",app).put("process","fixture-main").put("pid",1)
        .put("counterReady",true).put("counterMode","hook-rules-v1").put("counterScopeReady",true)
        .put("counterBinding",RequestLimiter.bindingFor(app)).put("counterPending",0).put("counterDropped",0))
    private fun setup(app:String,cooling:Boolean=true){
        RequestLimiter.applyPolicy(policy(app));RequestLimiter.selectAccount(app,"synthetic-$app");ready(app)
        if(cooling)trigger(app)
    }
    private fun trigger(app:String){
        verify(RequestLimiter.onRequest(app,"fixture-${sequence++}",RequestLimiter.bindingFor(app),System.currentTimeMillis()),"request fixture accepted")
    }
    private fun setExpired(app:String){
        val field=RequestLimiter::class.java.getDeclaredField("helper").apply{isAccessible=true}
        val db=(field.get(null) as SQLiteOpenHelper).writableDatabase
        db.insertWithOnConflict("cycles",null,ContentValues().apply{
            put("app",app);put("account",RequestLimiter.accountFor(app));put("cycle",0L);put("cooldown",System.currentTimeMillis()-1)
        },SQLiteDatabase.CONFLICT_REPLACE)
    }
    private fun scripts(onLoad:()->Unit)=TaskScriptPreflight({true}) {onLoad();JSONObject().put("version",1).put("capabilities",JSONArray())}
    private fun discovery(ids:LongRange,app:String,biz:String="biz.$app",modern:Boolean=true):JSONObject {
        val value=JSONObject().put("bizCodes",JSONArray().put(biz)).put("taskIds",JSONArray(ids.toList()))
        if(modern)value.put("bizTargets",JSONArray().put(JSONObject().put("bizCode",biz).put("targetApp",app)))
            .put("taskHints",JSONArray(ids.map{JSONObject().put("taskId",it).put("bizCode",biz).put("targetApp",app)}))
        return value
    }

    @JvmStatic fun main(args:Array<String>){
        RequestLimiter.init(Context())
        val a="com.fixture.cooling";val b="com.fixture.runnable"
        setup(a);setup(b,false)
        ExecutorState.clear()
        val clock=Clock();val harness=AdmissionHarness(clock.gate())
        val client=CloudClient{policy(a)}
        var loads=0
        val initialReads=QueryProbe.reads
        var afterFirstReads=0
        repeat(5){page->
            val loader=scripts{loads++}
            val ids=(page*100+1).toLong()..((page+1)*100).toLong()
            val result=harness.page(discovery(ids,a),client,loader)
            verify(!result.didWork&&result.failures==0,"cooling page does not claim or fail candidates")
            if(page==0)afterFirstReads=QueryProbe.reads
        }
        verify(client.runtimeCalls==1&&loads==1&&client.pullCalls==0&&harness.ran.isEmpty(),"500 new hinted candidates need one RuntimeConfig/preflight and zero claims")
        verify(QueryProbe.reads==afterFirstReads,"later four cooling pages perform no local SQLite query either")
        verify(ExecutorState.messages.count{"暂停候选检查至" in it}==1,"500 blocked candidates produce one wait log")
        verify(ExecutorState.ui.status.contains("暂停检查"),"cached wait state remains explicit")
        val bClient=CloudClient{policy(b)}
        verify(harness.attempt(bClient,501,scripts{},b),"another target can claim while A cools")
        verify(bClient.runtimeCalls==1&&bClient.pullCalls==1&&harness.ran==listOf(501L),"runnable target performs authoritative admission")

        setExpired(a);clock.tick(60_100)
        verify(harness.attempt(client,502,scripts{loads++},a),"expiry resumes candidate admission")
        verify(ExecutorState.messages.count{"冷却已结束" in it}==1,"expiry emits one recovery log")
        verify(harness.attempt(client,503,scripts{loads++},a),"next eligible candidate remains runnable")
        verify(ExecutorState.messages.count{"冷却已结束" in it}==1,"later candidates do not repeat recovery log")

        val legacy="com.fixture.legacy";setup(legacy)
        val legacyHarness=AdmissionHarness(Clock().gate());val legacyClient=CloudClient{policy(legacy)}
        verify(!legacyHarness.attempt(legacyClient,600,scripts{}),"legacy discovery still checks an unknown task's authoritative target")
        verify(!legacyHarness.attempt(legacyClient,600,scripts{}),"legacy discovery rechecks a repeated task without trusting cached target metadata")
        verify(legacyClient.runtimeCalls==2&&legacyClient.pullCalls==0,"old server fallback remains safe with authoritative task metadata")
        verify(!legacyHarness.attempt(legacyClient,601,scripts{}),"legacy unknown ID is not inferred from a different task")
        verify(legacyClient.runtimeCalls==3,"unknown old-protocol candidate receives runtime check")
        val malformed=discovery(600L..600L,legacy).put("taskHints",JSONArray())
        legacyHarness.page(malformed,legacyClient,scripts{})
        verify(legacyClient.runtimeCalls==4&&legacyClient.pullCalls==0,"present but invalid/new hint does not hide behind old target cache")

        val probe="com.fixture.probe";setup(probe)
        val probeHarness=AdmissionHarness(Clock().gate());var disabled=false
        val probeClient=CloudClient{policy(probe,if(disabled)0 else 1,if(disabled)0 else 60)}
        verify(!probeHarness.attempt(probeClient,700,scripts{},probe),"initial probe caches real cooldown")
        disabled=true;probeHarness.probeNow(probe)
        verify(probeHarness.attempt(probeClient,701,scripts{},probe),"bounded authoritative probe observes policy removal")
        verify(probeClient.runtimeCalls==2&&probeClient.pullCalls==1,"policy recheck runs once rather than every cooling candidate")
        verify(ExecutorState.messages.count{"$probe 限制已解除" in it}==1,"policy removal is announced separately from natural expiry")

        val raced="com.fixture.raced";setup(raced,false)
        val raceBinding=RequestLimiter.bindingFor(raced)
        val raceHarness=AdmissionHarness(Clock().gate());val raceClient=CloudClient{policy(raced)}
        var injected=false
        QueryProbe.onRead={sql,_->
            if(!injected&&sql.startsWith("SELECT binding FROM selected")&&DeviceOperationArbiter.state()["taskRunning"]==true){
                injected=true;QueryProbe.onRead=null
                verify(RequestLimiter.onRequest(raced,"race-boundary",raceBinding,System.currentTimeMillis()),"race request persisted at final admission boundary")
            }
        }
        try{verify(!raceHarness.attempt(raceClient,800,scripts{},raced),"quota entered after first gate prevents final Task.Pull")}
        finally{QueryProbe.onRead=null}
        verify(injected&&raceClient.runtimeCalls==1&&raceClient.pullCalls==0&&raceHarness.ran.isEmpty(),"final gate closes the observed metadata-to-claim race")
        verify(DeviceOperationArbiter.state()["taskRunning"]==false,"rejected final gate releases device owner")

        val response="com.fixture.response";setup(response,false)
        val responseHarness=AdmissionHarness(Clock().gate());val responseClient=CloudClient{policy(response)}
        responseClient.onPull={trigger(response)}
        verify(responseHarness.attempt(responseClient,900,scripts{},response),"a quota change during HTTP does not discard an already claimed response")
        verify(responseClient.pullCalls==1&&responseHarness.ran==listOf(900L),"accepted claim is dispatched exactly once")

        val changed="com.fixture.changed";setup(changed)
        val changedHarness=AdmissionHarness(Clock().gate());val changedClient=CloudClient{policy(changed)}
        verify(!changedHarness.attempt(changedClient,1000,scripts{},changed),"original binding is cooling")
        RequestLimiter.selectAccount(changed,"replacement-account");ready(changed)
        verify(changedHarness.attempt(changedClient,1001,scripts{},changed),"binding epoch invalidates old account cache without inheriting rest")

        val waiting="com.fixture.waiting";setup(waiting)
        val waitHarness=AdmissionHarness(Clock().gate());val waitClient=CloudClient{policy(waiting)}
        verify(!waitHarness.attempt(waitClient,1100,scripts{},waiting),"wait fixture enters cooldown")
        waitHarness.knownTargets(discovery(1101L..1101L,waiting))
        val entered=CountDownLatch(1);ExecutorState.onUpdate={entered.countDown()}
        val beforeWait=QueryProbe.reads
        val waitFailure=AtomicReference<Throwable?>()
        val worker=Thread{try{waitHarness.waitForTargets()}catch(error:Throwable){waitFailure.set(error)}};worker.start()
        verify(entered.await(1,TimeUnit.SECONDS),"all-bound cooling state enters wait before discovering again")
        waitHarness.stop();worker.join(500)
        ExecutorState.onUpdate=null
        verify(!worker.isAlive&&waitFailure.get()==null&&QueryProbe.reads==beforeWait,"wait is promptly cancellable and does not poll SQLite per sleep slice")
        waitHarness.running(true);waitHarness.discoveryOverdue()
        val started=System.nanoTime();waitHarness.waitForTargets()
        verify(System.nanoTime()-started<200_000_000,"15 second refresh budget returns to discovery promptly")
        waitHarness.knownTargets(discovery(1101L..1101L,waiting,modern=false))
        val unknownStarted=System.nanoTime();waitHarness.waitForTargets()
        verify(System.nanoTime()-unknownStarted<200_000_000,"unknown old-server bound targets cannot pause discovery globally")

        val cancellationReads=QueryProbe.reads
        waitHarness.stop()
        verify(!waitHarness.attempt(waitClient,1200,scripts{},waiting)&&QueryProbe.reads==cancellationReads,"stop prevents all runtime or SQLite admission reads")
        PyRunner.busy=true
        try{verify(!harness.attempt(client,1300,scripts{},a),"busy Python worker prevents admission")}finally{PyRunner.busy=false}
        println("PASS: $checks extracted production admission checks; 500 cooling candidates RuntimeConfig=1, script preflight=1, Task.Pull=0; local SQLite first page reads=${afterFirstReads-initialReads}, later cooling pages=0")
    }
}
