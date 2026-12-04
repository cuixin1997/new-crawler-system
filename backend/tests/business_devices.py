"""Production binding, discovery, claim and finish logic against in-memory SQLite.

The Db class is shadowed before production classes on the JVM classpath. No
backend is started, no MySQL config is read, and no device or network is used.
Run: python -X utf8 backend/tests/business_devices.py
"""
from pathlib import Path
import os
import shutil
import subprocess
import sys
import tempfile
import collection_builtins as fixtures


TEST = r'''
package api;
import framework.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;

public final class BusinessDevicesTest {
    static int checks;
    static synchronized void check(boolean value, String label) { checks++; if (!value) throw new AssertionError(label); }
    static long n(Object value) { return ((Number)value).longValue(); }
    static class Request extends Task {
        Request(String user,Object... values) {
            token=user+"-token";session=AuthManager.session(token);
            for(int i=0;i<values.length;i+=2)params.put((String)values[i],values[i+1]);
        }
    }
    static class Business extends Biz {
        Business(String user,long id,String ids) {
            token=user+"-token";session=AuthManager.session(token);params.put("id",id);params.put("deviceIds",ids);
        }
    }
    @SuppressWarnings("unchecked") static Map<String,Object> sync(String user,String device,long at,long id) {
        return (Map<String,Object>)new Request(user,"device",device,"afterAt",at,"afterId",id).deviceSync();
    }
    @SuppressWarnings("unchecked") static List<Object> ids(Map<String,Object> sync) { return (List<Object>)sync.get("taskIds"); }
    @SuppressWarnings("unchecked") static List<Map<String,Object>> hints(Map<String,Object> sync) { return (List<Map<String,Object>>)sync.get("taskHints"); }
    @SuppressWarnings("unchecked") static List<Map<String,Object>> targets(Map<String,Object> sync) { return (List<Map<String,Object>>)sync.get("bizTargets"); }
    static Set<Long> numbers(List<?> list) { Set<Long> result=new HashSet<>();for(Object v:list)result.add(n(v));return result; }
    static void denied(int code,Runnable call) {
        try {call.run();throw new AssertionError("Expected denial "+code);}
        catch(ApiException e) {check(e.ret==code,"denial code: "+e.getMessage());}
    }
    static long device(String name,String user) {
        sync(user,name,0,0);return n(Db.cell("SELECT id FROM crawler_device WHERE name=?",name));
    }
    static void task(long id,long parent,String biz,String owner,String state,String params) {
        Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,parent_id,level,status,params) VALUES(?,?,?,?,?,?,?,?)",
                id,"task-"+id,biz,owner,parent,parent==0?0:1,state,params);
    }
    static String tasks() {return Json.write(Db.query("SELECT * FROM crawler_task ORDER BY id"));}
    @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception {
        // Fail closed if the shadow fixture is ever absent or its classpath order changes.
        check("isolated-fixture".equals(Db.info().get("database")),"not isolated SQLite");
        check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"production Db loaded");
        Field uf=AuthManager.class.getDeclaredField("users");uf.setAccessible(true);
        List<AuthManager.User> users=(List<AuthManager.User>)uf.get(null);
        Field sf=AuthManager.class.getDeclaredField("sessions");sf.setAccessible(true);
        Map<String,AuthManager.Session> sessions=(Map<String,AuthManager.Session>)sf.get(null);
        for(String name:List.of("alice","worker","bob","admin")) {
            AuthManager.User user=new AuthManager.User();user.username=name;user.group=name.equals("admin")?"admin":"worker";users.add(user);
            AuthManager.Session s=new AuthManager.Session();s.username=name;s.token=name+"-token";s.expireAt=System.currentTimeMillis()/1000+3600;sessions.put(s.token,s);
        }
        CollectionStore.ensure();
        var wsClaim=TaskManager.class.getDeclaredMethod("claimTask",long.class,String.class,int.class);wsClaim.setAccessible(true);
        Db.execute("INSERT INTO crawler_business(id,code,name) VALUES(1,'search','Search'),(2,'detail','Detail'),(3,'other','Other')");
        long phone=device("phone","worker"),second=device("second","worker"),detailPhone=device("detail-phone","worker"),admin=device("admin-phone","admin");
        task(1,0,"search","alice","pending","{}");task(2,1,"detail","alice","pending","{}");
        task(3,0,"search","alice","success","{}");task(4,0,"search","alice","pending","{}");
        task(5,0,"search","bob","pending","{}");task(6,0,"search","alice","pending","{}");
        task(7,0,"search","alice","pending","{}");
        task(8,1,"detail","alice","pending","{\"_wait_task_id\":1,\"_wait_run_count\":1}");
        Db.execute("UPDATE crawler_task SET enabled=0 WHERE id=4");
        Db.execute("UPDATE crawler_task SET next_run_at=? WHERE id=6",System.currentTimeMillis()/1000+3600);
        Db.execute("INSERT INTO crawler_task_executor(task_id,username) VALUES(1,'worker'),(3,'worker'),(4,'worker'),(6,'worker'),(7,'worker')");
        String before=tasks();
        check(ids(sync("worker","phone",0,0)).isEmpty(),"unbound device received tasks");
        check(!TaskManager.deviceReadyForTask("worker",1,"phone"),"legacy Pull can bypass unbound device");
        check(Boolean.FALSE.equals(wsClaim.invoke(null,1L,"phone",0)),"WS claim bypassed unbound device");
        check(Boolean.FALSE.equals(new Request("worker","taskId",1,"device","phone").pull() instanceof Map<?,?> m?m.get("claimed"):null),"API bypassed binding");
        check(before.equals(tasks()),"unbound discovery changed real task state");
        denied(403,()->new Business("worker",1,"[]").setDevices());
        for(String bad:List.of("", "{}", "[0]", "[-1]", "[1.5]", "[true]", "[\"1\"]")) denied(400,()->new Business("admin",1,bad).setDevices());
        new Business("admin",1,"["+phone+","+second+","+phone+"]").setDevices();
        new Business("admin",2,"["+detailPhone+"]").setDevices();
        check(TaskManager.bizDevices(1).size()==2,"many-to-many binding/deduplication");
        Db.execute("INSERT INTO crawler_business(id,code,name,enabled) VALUES(77,'retired','Retired',0)");
        new Business("admin",77,"["+phone+"]").setDevices();
        Db.execute("UPDATE crawler_device SET types=? WHERE id=?", "search,worker_only", phone);
        int beforeList=Db.statements;
        List<Map<String,Object>> listed=(List<Map<String,Object>>)new Device().list();
        check(Db.statements-beforeList<=2,"Device.List queried assignments per device");
        Map<Long,Map<String,Object>> listedById=new HashMap<>();
        for(Map<String,Object> row:listed)listedById.put(n(row.get("id")),row);
        var searchBusiness=Map.of("id",1L,"code","search","name","Search","enabled",true);
        var retiredBusiness=Map.of("id",77L,"code","retired","name","Retired","enabled",false);
        check(listedById.get(phone).get("boundBusinesses").equals(List.of(searchBusiness,retiredBusiness)),
                "bound businesses must include disabled entries and their current status");
        check(listedById.get(second).get("boundBusinesses").equals(List.of(searchBusiness)),
                "two devices sharing an account must list their own bindings");
        check(listedById.get(admin).get("boundBusinesses").equals(List.of()),"unbound device must return []");
        check(listedById.get(phone).get("types").equals(List.of("search","worker_only")),
                "WS capabilities must be returned independently of the binding list");
        check(numbers(ids(sync("worker","phone",0,0))).equals(Set.of(1L,5L,7L)),"binding grants other submitters' due tasks; pause/time/complete filters remain");
        check(numbers(ids(sync("worker","detail-phone",0,0))).equals(Set.of(2L)),"child must use own business binding");
        Db.execute("INSERT INTO crawler_collection_policy(biz_code,target_app,resource_type,dedupe_mode,updated_at) VALUES('search','com.example.first','detail','none',0)");
        int plainStatementBefore=Db.statements;
        Map<String,Object> hinted=sync("worker","phone",0,0);
        int plainStatements=Db.statements-plainStatementBefore;
        check(plainStatements==6,"Hinted discovery added queries to registration/binding/busy/page scan");
        check(numbers(hints(hinted).stream().map(row->row.get("taskId")).toList()).equals(numbers(ids(hinted))),"task hints do not match executable IDs");
        for(Map<String,Object> hint:hints(hinted)) {
            check(hint.keySet().equals(Set.of("taskId","bizCode","targetApp")),"hint leaked parameters or runtime policy");
            var runtime=CollectionStore.runtimeConfig("worker","worker-token",n(hint.get("taskId")));
            check(runtime.get("bizCode").equals(hint.get("bizCode"))&&runtime.get("targetApp").equals(hint.get("targetApp")),"hint disagrees with authoritative runtime source");
        }
        check(targets(hinted).equals(List.of(Map.of("bizCode","search","targetApp","com.example.first"))),"bound target list disagrees with policy source");
        Map<String,Object> missingPolicy=sync("worker","detail-phone",0,0);
        check(hints(missingPolicy).equals(List.of(Map.of("taskId",2L,"bizCode","detail","targetApp",""))),"missing policy lost legacy candidate or inferred a target");
        check(targets(missingPolicy).equals(List.of(Map.of("bizCode","detail","targetApp",""))),"missing business policy must stay explicitly unknown");
        Db.execute("UPDATE crawler_collection_policy SET target_app='com.example.changed' WHERE biz_code='search'");
        check(hints(sync("worker","phone",0,0)).stream().allMatch(hint->"com.example.changed".equals(hint.get("targetApp"))),"discovery cached an outdated policy target");
        check(ids(sync("admin","admin-phone",0,0)).isEmpty(),"admin bypassed device binding");
        denied(403,()->sync("bob","phone",0,0));
        new Business("admin",1,"["+phone+","+second+","+admin+"]").setDevices();
        String bindings=Json.write(TaskManager.bizDevices(1));
        denied(400,()->new Business("admin",1,"[999999]").setDevices());
        check(bindings.equals(Json.write(TaskManager.bizDevices(1))),"invalid device partially changed bindings");
        Db.failSql="INSERT INTO crawler_business_device";
        denied(500,()->new Business("admin",1,"["+phone+"]").setDevices());
        check(bindings.equals(Json.write(TaskManager.bizDevices(1))),"transaction rollback lost bindings");
        check(TaskManager.pullTask("worker",1,"phone").get("claimed").equals(true),"bound authorized device cannot claim");
        check(TaskManager.pullTask("worker",7,"phone").get("claimed").equals(false),"same device ran two tasks concurrently");
        check(Boolean.FALSE.equals(wsClaim.invoke(null,7L,"phone",0)),"WS claim bypassed per-device serial execution");
        check(TaskManager.pullTask("worker",1,"second").get("claimed").equals(false),"same task claimed twice");
        check(ids(sync("worker","phone",0,0)).isEmpty(),"busy device discovery returned work");
        check(hints(sync("worker","phone",0,0)).isEmpty(),"busy device leaked executable hints");
        new Business("admin",1,"["+second+","+admin+"]").setDevices();
        check(ids(sync("worker","phone",0,0)).isEmpty(),"unbinding not applied");
        check(TaskManager.pullTask("worker",7,"phone").get("claimed").equals(false),"stale candidate bypassed unbinding");
        check(Boolean.FALSE.equals(wsClaim.invoke(null,7L,"phone",0)),"WS stale candidate bypassed unbinding");
        TaskManager.reportTask("phone","worker",1,"success","finished after unbinding",1);
        check("success".equals(Db.cell("SELECT status FROM crawler_task WHERE id=1")),"unbinding interrupted current round/report");
        check(numbers(ids(sync("worker","detail-phone",0,0))).equals(Set.of(2L,8L)),"producer completion did not release dependent detail on another device");
        Db.execute("UPDATE crawler_business SET enabled=0 WHERE id=2");
        check(((List<?>)sync("worker","detail-phone",0,0).get("bizCodes")).isEmpty(),"disabled business initialized");
        check(!TaskManager.deviceReadyForTask("worker",2,"detail-phone"),"disabled business claimed");
        Db.execute("UPDATE crawler_business SET enabled=1 WHERE id=2");
        Db.execute("UPDATE crawler_device SET enabled=0 WHERE id=?",detailPhone);
        denied(400,()->sync("worker","detail-phone",0,0));
        Db.execute("UPDATE crawler_device SET enabled=1 WHERE id=?",detailPhone);
        // Concurrent devices race for a fresh task; exactly one claim succeeds.
        task(20,0,"search","alice","pending","{}");Db.execute("INSERT INTO crawler_task_executor VALUES(20,'worker')");
        new Business("admin",1,"["+phone+","+second+"]").setDevices();
        ExecutorService pool=Executors.newFixedThreadPool(2);CountDownLatch start=new CountDownLatch(1);
        List<Future<Boolean>> races=new ArrayList<>();
        for(String name:List.of("phone","second"))races.add(pool.submit(()->{start.await();return Boolean.TRUE.equals(new Request("worker","taskId",20,"device",name).pull() instanceof Map<?,?> m?m.get("claimed"):false);}));
        start.countDown();int won=0;for(Future<Boolean> f:races)if(f.get(10,TimeUnit.SECONDS))won++;pool.shutdownNow();
        check(won==1,"concurrent devices duplicated one run");
        // Exercise a late-page task behind more than one page of blocked dependencies.
        new Business("admin",3,"["+detailPhone+"]").setDevices();
        for(long id=100;id<305;id++)task(id,0,"other","worker","pending",id==304?"{}":"{\"_wait_task_id\":1,\"_wait_run_count\":99}");
        long at=0,cursor=0;Set<Long> discovered=new HashSet<>();int pages=0;String snapshot=tasks();
        do {
            Map<String,Object> page=sync("worker","detail-phone",at,cursor);discovered.addAll(numbers(ids(page)));
            check(numbers(hints(page).stream().map(row->row.get("taskId")).toList()).equals(numbers(ids(page))),"cursor page hints include filtered dependencies");
            check(targets(page).stream().map(row->row.get("bizCode")).collect(java.util.stream.Collectors.toSet()).equals(Set.of("detail","other")),"all-bound business targets were limited to current page");
            at=n(page.get("afterAt"));cursor=n(page.get("afterId"));pages++;
            check(pages<10,"cursor never finishes");
        } while(cursor!=0);
        check(pages==3&&discovered.contains(304L),"blocked candidates starved late-page eligible task");
        check(snapshot.equals(tasks()),"discovery claimed or reset tasks");
        // Reproduce the live incident: another submitter's pending work, no per-task grant.
        Db.execute("INSERT INTO crawler_business(id,code,name) VALUES(4,'delegated','Delegated'),(5,'isolated','Isolated')");
        long delegated=device("delegated-phone","bob"),unbound=device("unbound-bob","bob");
        task(400,0,"delegated","alice","pending","{}");
        task(401,400,"isolated","alice","pending","{}");
        task(402,0,"delegated","alice","pending","{}");
        new Business("admin",4,"["+delegated+"]").setDevices();
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_task_executor WHERE task_id IN (400,401,402)"))==0,"binding materialized stale per-task grants");
        check(numbers(ids(sync("bob","delegated-phone",0,0))).equals(Set.of(400L,402L)),"no-grant account did not discover bound business work");
        check(ids(sync("bob","unbound-bob",0,0)).isEmpty(),"another device on same account bypassed binding");
        check(!TaskManager.deviceReadyForTask("bob",400,"unbound-bob"),"unbound device borrowed account binding");
        denied(403,()->sync("worker","delegated-phone",0,0));
        CollectionStore.runtimeConfig("bob","bob-token",400);
        check(((List<?>)CollectionStore.queryByBiz("bob","bob-token","delegated",-1,"",0,100).get("items")).size()==2,"query and runtime authorization disagree with discovery");
        denied(403,()->CollectionStore.runtimeConfig("bob","bob-token",401));
        denied(403,()->new Request("bob","id",400).run());
        Db.execute("UPDATE crawler_device SET enabled=0 WHERE id=?",delegated);
        denied(403,()->CollectionStore.runtimeConfig("bob","bob-token",400));
        Db.execute("UPDATE crawler_device SET enabled=1 WHERE id=?",delegated);
        check(Boolean.TRUE.equals(((Map<?,?>)new Request("bob","taskId",400,"device","delegated-phone").pull()).get("claimed")),"API claim still required individual grant");
        new Business("admin",4,"[]").setDevices();
        check(ids(sync("bob","delegated-phone",0,0)).isEmpty(),"unbinding left pending work available");
        denied(403,()->CollectionStore.runtimeConfig("bob","bob-token",402));
        CollectionStore.runtimeConfig("bob","bob-token",400);
        check(TaskManager.canExecuteTask(CollectionStore.requireTask(400),"bob"),"unbinding revoked in-flight execution");
        check(!TaskManager.canExecuteTask(CollectionStore.requireTask(401),"bob"),"business grant leaked into another business via parent");
        TaskManager.reportTask("delegated-phone","bob",400,"success","completed after full unbinding",1);
        check("success".equals(Db.cell("SELECT status FROM crawler_task WHERE id=400")),"unbound in-flight report failed");
        denied(403,()->CollectionStore.runtimeConfig("bob","bob-token",400));
        check("login".equals(AuthManager.effective("Task.DeviceSync").get("access")),"sync is public");

        // The actual production batch callbacks must not grow SQL count with page size.
        Db.execute("INSERT INTO crawler_business(id,code,name) VALUES(50,'budget','Budget')");
        long batchPhone=device("batch-phone","worker");
        new Business("admin",50,"["+batchPhone+"]").setDevices();
        task(9999,0,"budget","alice","fail","{}");
        for(long id=10000;id<10100;id++)task(id,9999,"budget","alice","pending","{\"_wait_task_id\":9999,\"_wait_run_count\":1}");
        int statementBefore=Db.statements;
        var blockedPage=sync("worker","batch-phone",0,0);
        int blockedStatements=Db.statements-statementBefore;
        check(blockedStatements<=8,"Sync regressed to per-row SQL");
        check(ids(blockedPage).isEmpty()&&Boolean.TRUE.equals(blockedPage.get("hasMore")),"Blocked page or cursor semantics changed");
        check(hints(blockedPage).isEmpty()&&targets(blockedPage).size()==1,"blocked page hints or full target list changed");
        Db.execute("INSERT INTO crawler_collection_source(source_key,resource_key,detail_task_id,source_task_id,source_run_count,source_level,source_biz_code,source_submitter,root_task_id,parent_task_id,created_at) VALUES('batch-fixture','batch-fixture',10000,9999,1,0,'budget','alice',9999,0,0)");
        Db.execute("INSERT INTO crawler_collection_producer_success(task_id,run_count) VALUES(9999,1)");
        check(numbers(ids(sync("worker","batch-phone",0,0))).equals(Set.of(10000L)),"Successful-source fallback lost");
        Db.execute("UPDATE crawler_task SET enabled=0 WHERE id=9999");
        check(ids(sync("worker","batch-phone",0,0)).isEmpty(),"Disabled producer history bypassed dependency");
        Db.execute("UPDATE crawler_task SET enabled=1,status='success',run_count=1 WHERE id=9999");
        statementBefore=Db.statements;
        var fullPage=sync("worker","batch-phone",0,0);
        int fullStatements=Db.statements-statementBefore;
        check(ids(fullPage).size()==100,"Successful common parent did not release page");
        check(fullStatements==7&&hints(fullPage).size()==100,"100 hints caused N+1 policy reads");
        Db.execute("UPDATE crawler_task SET params='{}' WHERE id=10001");
        Db.execute("UPDATE crawler_task SET params='[]' WHERE id=10002");
        Db.execute("UPDATE crawler_task SET params='{\"_wait_task_id\":10003,\"_wait_run_count\":1}' WHERE id=10003");
        Db.execute("UPDATE crawler_task SET params='{\"_wait_task_id\":\"9999\",\"_wait_run_count\":1}' WHERE id=10004");
        check(ids(sync("worker","batch-phone",0,0)).size()==97,"Malformed/self/string dependency accepted");
        statementBefore=Db.statements;String beforeBeat=tasks();int snapshotReads=Db.statements-statementBefore;
        var beat=(Map<?,?>)new Request("worker","device","batch-phone").deviceHeartbeat();
        check(Db.statements-statementBefore-snapshotReads==3,"Heartbeat scanned task candidates");
        check(Boolean.TRUE.equals(beat.get("online"))&&beforeBeat.equals(tasks()),"Heartbeat mutated tasks");
        denied(403,()->new Request("bob","device","batch-phone").deviceHeartbeat());
        Db.execute("UPDATE crawler_device SET enabled=0 WHERE id=?",batchPhone);
        denied(400,()->new Request("worker","device","batch-phone").deviceHeartbeat());
        Db.execute("UPDATE crawler_device SET enabled=1 WHERE id=?",batchPhone);
        // Hold the actual dependency SELECT in a shadow fixture: authentication must remain available.
        CountDownLatch scanEntered=new CountDownLatch(1),scanRelease=new CountDownLatch(1);
        Db.scanHook=()->{check(!Thread.holdsLock(AuthManager.class),"Discovery holds global auth lock");scanEntered.countDown();try{if(!scanRelease.await(3,TimeUnit.SECONDS))throw new AssertionError("scan release timeout");}catch(InterruptedException e){throw new RuntimeException(e);}};
        ExecutorService lockPool=Executors.newFixedThreadPool(2);
        Future<?> slowScan=lockPool.submit(()->sync("worker","batch-phone",0,0));
        try{
            check(scanEntered.await(2,TimeUnit.SECONDS),"No dependency batch SELECT");
            check(lockPool.submit(()->AuthManager.check("Task.Page","").ret).get(500,TimeUnit.MILLISECONDS)==401,"Login check blocked by discovery");
        }finally{scanRelease.countDown();Db.scanHook=null;lockPool.shutdown();}
        slowScan.get(5,TimeUnit.SECONDS);
        // The API must reject data after a session is revoked during its read-only discovery phase.
        AuthManager.Session saved=AuthManager.session("worker-token");
        Db.scanHook=()->{sessions.remove("worker-token");};
        try{denied(401,()->sync("worker","batch-phone",0,0));}finally{Db.scanHook=null;sessions.put("worker-token",saved);}
        check("login".equals(AuthManager.effective("Task.DeviceHeartbeat").get("access")),"Heartbeat is public");
        System.out.println("PASS: "+checks+" business/device checks; isolated in-memory SQLite, no MySQL/device/network; hinted Sync SQL plain="+plainStatements+", blocked100="+blockedStatements+", ready100="+fullStatements);
    }
}
'''


def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="business-devices-") as folder:
        work = Path(folder)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "api").mkdir()
        for relative, source in {"framework/Db.java": fixtures.DB_FIXTURE.replace("public static int statements;", "public static int statements; public static volatile Runnable scanHook;").replace("statements++;", 'statements++; if(sql.startsWith("SELECT id,enabled,status,run_count FROM crawler_task WHERE id IN") && scanHook!=null)scanHook.run();' ),
                                 "api/CollectorDelivery.java": fixtures.DELIVERY_FIXTURE,
                                 "api/CollectorSettings.java": fixtures.SETTINGS_FIXTURE,
                                 "api/BusinessDevicesTest.java": TEST}.items():
            (fixture / relative).write_text(source, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], check=True)
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str, fixture.rglob("*.java"))], check=True)
        subprocess.run([shutil.which("java"), "-Dfile.encoding=UTF-8", f"-Dfixture.python={sys.executable}",
                        f"-Dfixture.script={Path(fixtures.__file__).resolve()}", "-cp",
                        os.pathsep.join((str(fixture), str(production))), "api.BusinessDevicesTest"], check=True, timeout=90)


if __name__ == "__main__":
    main()
