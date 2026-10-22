"""Negative/concurrent regressions. Shadow Db + independent in-memory SQLite only.

Never loads database configuration, starts the backend, or contacts a device/broker.
Run: python -B -X utf8 backend/tests/bug_regressions.py
"""
from pathlib import Path
import os
import subprocess
import sys
import tempfile
import collection_builtins as fixtures

TEST = r'''
package api;
import framework.*;
import java.util.*;
import java.lang.reflect.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
public class BugRegressions {
 static int checks;
 static long n(Object x){return x==null?0:((Number)x).longValue();}
 static void check(boolean value,String name){checks++;if(!value)throw new AssertionError(name);}
 static void denied(int code,Runnable action){try{action.run();throw new AssertionError("expected "+code);}catch(ApiException e){check(e.ret==code,"denial "+e.getMessage());}}
 static void task(long id,String state,int run){Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,status,device_name,run_count,last_run_at) VALUES(?,?,?,?,?,?,?,?)",id,"audit-"+id,"plain","alice",state,"phone",run,System.currentTimeMillis()/1000);}
 static void report(long id,int run,String state){TaskManager.reportTask("phone","worker",id,state,"fixture",run);}
 static class Request extends Task {
  Request(Object... pairs){token="worker-token";session=AuthManager.session(token);for(int i=0;i<pairs.length;i+=2)params.put((String)pairs[i],pairs[i+1]);}
 }
 @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception {
  check("isolated-fixture".equals(Db.info().get("database")),"isolation identity");
  check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"shadow class origin");
  var uf=AuthManager.class.getDeclaredField("users");uf.setAccessible(true);var users=(List<AuthManager.User>)uf.get(null);
  var sf=AuthManager.class.getDeclaredField("sessions");sf.setAccessible(true);var sessions=(Map<String,AuthManager.Session>)sf.get(null);
  var gf=AuthManager.class.getDeclaredField("groups");gf.setAccessible(true);var groups=(List<AuthManager.Group>)gf.get(null);
  for(String name:List.of("worker","admin")){var g=new AuthManager.Group();g.name=name;g.desc="fixture";groups.add(g);}
  for(String name:List.of("alice","worker","admin")){var u=new AuthManager.User();u.username=name;u.group=name.equals("admin")?"admin":"worker";u.salt="fixture";u.hash="fixture";users.add(u);var s=new AuthManager.Session();s.username=name;s.token=name+"-token";s.expireAt=System.currentTimeMillis()/1000+3600;sessions.put(s.token,s);}
  Db.execute("CREATE TABLE auth_user(username TEXT PRIMARY KEY,salt TEXT,hash TEXT,grp TEXT,created_at INTEGER)");
  Db.execute("CREATE TABLE auth_group(name TEXT PRIMARY KEY,descr TEXT)");
  Db.execute("CREATE TABLE auth_group_apis(group_name TEXT,api TEXT)");
  Db.execute("CREATE TABLE auth_setting(k TEXT PRIMARY KEY,v TEXT)");
  Db.execute("CREATE TABLE auth_deleted_user(principal TEXT PRIMARY KEY,username TEXT,deleted_at INTEGER)");
  AuthManager.save();
  CollectionStore.ensure();
  Db.execute("INSERT INTO crawler_business(code,name) VALUES('plain','plain'),('detailbiz','detailbiz')");
  Db.execute("INSERT INTO crawler_collection_policy(biz_code,target_app,resource_type,dedupe_mode,updated_at) VALUES('detailbiz','app.one','post','resource',1)");
  Db.execute("INSERT INTO crawler_device(name,username) VALUES('phone','worker')");
  Db.execute("INSERT INTO crawler_business_device(business_id,device_id) SELECT b.id,d.id FROM crawler_business b,crawler_device d");
  task(1,"running",1);report(1,1,"fail");TaskManager.taskRun(1,"alice",false);
  check(Boolean.TRUE.equals(TaskManager.pullTask("worker",1,"phone").get("claimed")),"second run claim");
  denied(409,()->report(1,1,"success"));
  denied(409,()->TaskManager.appendLogLines("phone","worker",1,"[\"late\"]",1));
  denied(409,()->TaskManager.spawnChild("worker","phone",1,"late","plain","{}",0,1));
  denied(409,()->report(1,0,"success"));
  check("running".equals(Db.cell("SELECT status FROM crawler_task WHERE id=1")),"late report settled new run");
  new Request("taskId",1,"device","phone","runCount",2,"status","success","message","finished").report();
  check("success".equals(Db.cell("SELECT status FROM crawler_task WHERE id=1")),"current API report");

  task(2,"running",1);TaskManager.taskPause(2,"alice",false);
  check(Boolean.TRUE.equals(CollectionStore.upload("worker","worker-token","phone",2,1,"","paused","{}","").get("confirmed")),"paused run upload");
  check(n(CollectionStore.createDetail("worker","worker-token","phone",2,1,"paused-post","detailbiz",0,"","{}","").get("taskId"))>0,"paused run detail creation");
  report(2,1,"success");check(n(Db.cell("SELECT enabled FROM crawler_task WHERE id=2"))==0,"report resumed paused task");

  task(4,"pending",0);
  var deleted=new AtomicReference<Throwable>();var claimed=new AtomicReference<Object>();
  Thread deleter=new Thread(()->{try{TaskManager.taskDelete(4,"alice",false);}catch(Throwable failure){deleted.set(failure);}},"delete-race");
  deleter.start();check(Db.auditRead.await(5,TimeUnit.SECONDS),"delete reached validation");
  CountDownLatch started=new CountDownLatch(1);
  Thread claimant=new Thread(()->{started.countDown();try{claimed.set(TaskManager.pullTask("worker",4,"phone"));}catch(ApiException failure){claimed.set(failure);}},"claim-race");
  claimant.start();check(started.await(2,TimeUnit.SECONDS),"claim started");
  Thread.sleep(50);check(claimant.isAlive(),"claim escaped deletion lock");
  Db.auditGo.countDown();deleter.join(5000);claimant.join(5000);
  check(!deleter.isAlive()&&!claimant.isAlive()&&deleted.get()==null,"concurrency did not finish");
  check(claimed.get() instanceof ApiException,"deleted task claimed");
  task(5,"pending",0);Db.execute("INSERT INTO crawler_task_log(task_id,line,created_at) VALUES(5,'keep',1)");
  Db.failSql="DELETE FROM crawler_task WHERE";denied(500,()->TaskManager.taskDelete(5,"alice",false));
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task_log WHERE task_id=5"))==1,"delete rollback lost logs");

  String disk=Json.write(Db.query("SELECT * FROM auth_user ORDER BY username"));
  Db.failSql="DELETE FROM auth_user";denied(500,()->AuthManager.userSetGroup("worker","admin"));
  check("worker".equals(AuthManager.findUser("worker").group),"failed elevation stayed in memory");
  check(disk.equals(Json.write(Db.query("SELECT * FROM auth_user ORDER BY username"))),"failed elevation changed DB");
  Db.execute("INSERT INTO crawler_task_executor(task_id,username) VALUES(5,'worker')");
  Db.failSql="DELETE FROM auth_user";denied(500,()->AuthManager.userDel("worker"));
  check(AuthManager.findUser("worker")!=null&&AuthManager.session("worker-token")!=null,"failed deletion lost identity/session");
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task_executor WHERE task_id=5"))==1,"failed user deletion lost grants");
  Db.failSql="DELETE FROM auth_user";denied(500,()->AuthManager.groupSetApis("worker",List.of("Task.*")));
  check(AuthManager.groupList().stream().filter(g->g.name.equals("worker")).findFirst().get().apis.isEmpty(),"failed group permission persisted");
  long hours=AuthManager.tokenExpireHours();Db.failSql="DELETE FROM auth_user";denied(500,()->AuthManager.setTokenExpireHours(1));
  check(AuthManager.tokenExpireHours()==hours,"failed setting persisted");
  AuthManager.userSetGroup("worker","admin");check("admin".equals(Db.cell("SELECT grp FROM auth_user WHERE username='worker'")),"successful permission update");
  AuthManager.userSetGroup("worker","worker");

  task(20,"running",1);
  long detail=n(CollectionStore.createDetail("worker","worker-token","phone",20,1,"same-post","detailbiz",0,"first","{}","").get("taskId"));
  report(20,1,"fail");task(100,"running",1);
  var second=CollectionStore.createDetail("worker","worker-token","phone",100,1,"same-post","detailbiz",0,"second","{}","");
  check(n(second.get("taskId"))==detail&&!Boolean.TRUE.equals(second.get("created")),"resource reuse changed");
  report(100,1,"success");
  var ready=TaskManager.class.getDeclaredMethod("dependencyReady",Map.class);ready.setAccessible(true);
  check(Boolean.TRUE.equals(ready.invoke(null,CollectionStore.requireTask(detail))),"successful alternate source did not release detail");
  Db.execute("UPDATE crawler_task SET status='running',run_count=2 WHERE id=100");report(100,2,"fail");
  check(Boolean.TRUE.equals(ready.invoke(null,CollectionStore.requireTask(detail))),"later failed producer erased successful source run");
  task(110,"running",1);Db.failSql="UPDATE crawler_task SET status =";denied(500,()->report(110,1,"success"));
  check(Db.cell("SELECT run_count FROM crawler_collection_producer_success WHERE task_id=110")==null,"failed settlement committed producer success");

  Db.execute("UPDATE crawler_task SET enabled=0,status='success'");
  task(200,"pending",0);Db.execute("UPDATE crawler_task SET level=1,interval_seconds=10 WHERE id=200");
  Db.execute("INSERT INTO crawler_collection_resource(resource_key,target_app,resource_type,resource_id,task_id,collected,managed_detail,created_at) VALUES('periodic','app','post','r',200,1,1,1)");
  check(Boolean.TRUE.equals(CollectionStore.reuseCollected("worker",200).get("reused")),"periodic reuse");
  check(n(Db.cell("SELECT next_run_at FROM crawler_task WHERE id=200"))>System.currentTimeMillis()/1000,"periodic schedule still overdue");
  check(!((List<?>)TaskManager.deviceSync("worker","phone",0,0).get("taskIds")).contains(200L),"periodic immediately rediscovered");
  task(201,"pending",0);Db.execute("UPDATE crawler_task SET level=1 WHERE id=201");
  Db.execute("INSERT INTO crawler_collection_resource(resource_key,target_app,resource_type,resource_id,task_id,collected,managed_detail,created_at) VALUES('ws-collected','app','post','ws-r',201,1,1,1)");
  task(202,"pending",0);
  var ws=new WsServer();var wsf=TaskManager.class.getDeclaredField("ws");wsf.setAccessible(true);wsf.set(null,ws);
  var df=TaskManager.class.getDeclaredField("devices");df.setAccessible(true);
  var d=new TaskManager.DeviceConn();d.connId=99;d.deviceId=n(Db.cell("SELECT id FROM crawler_device WHERE name='phone'"));d.name="phone";d.username="worker";d.token="worker-token";
  ((Map<Long,TaskManager.DeviceConn>)df.get(null)).put(99L,d);
  var dispatch=TaskManager.class.getDeclaredMethod("dispatch");dispatch.setAccessible(true);dispatch.invoke(null);
  check("success".equals(Db.cell("SELECT status FROM crawler_task WHERE id=201")),"WS reran collected detail");
  check(WsServer.sent.size()==1,"unexpected WS task count");
  var run=Json.readMap(WsServer.sent.get(0));check(n(run.get("taskId"))==202&&n(run.get("runCount"))==1,"WS missing execution identity");
  System.out.println("PASS: "+checks+" bug regressions; production logic, isolated SQLite/fake WS/MQ only");
 }
}
'''

WS = '''package framework;import java.util.*; public final class WsServer {
 public static List<String> sent=new ArrayList<>();
 public interface Handler{void onOpen(long id,String ip);void onMessage(long id,String text);void onClose(long id);}
 public void start(int port,Handler handler){} public void stop(){} public void close(long id,String reason){}
 public boolean send(long id,String text){sent.add(text);return true;}
}'''

def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="bug-regression-isolated-") as folder:
        work = Path(folder)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "api").mkdir()
        db = fixtures.DB_FIXTURE.replace('private static synchronized Map<String,Object> call(',
            'public static java.util.concurrent.CountDownLatch auditRead=new java.util.concurrent.CountDownLatch(1),auditGo=new java.util.concurrent.CountDownLatch(1);\n private static synchronized Map<String,Object> call(')
        old = 'return (List<Map<String,Object>>)call(sql,p).get("rows");'
        assert old in db
        db = db.replace(old, '''var rows=(List<Map<String,Object>>)call(sql,p).get("rows");
 if(Thread.currentThread().getName().equals("delete-race") && sql.contains("child_count")){
  auditRead.countDown();try{if(!auditGo.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("hook timeout");}
  catch(InterruptedException e){throw new AssertionError(e);}}return rows;''')
        for relative, source in {"framework/Db.java": db, "framework/WsServer.java": WS,
                "api/CollectorDelivery.java": fixtures.DELIVERY_FIXTURE,
                "api/CollectorSettings.java": fixtures.SETTINGS_FIXTURE, "api/BugRegressions.java": TEST}.items():
            (fixture / relative).write_text(source, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], check=True, cwd=work)
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str, fixture.rglob("*.java"))], check=True, cwd=work)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", f"-Dfixture.python={sys.executable}",
            f"-Dfixture.script={Path(fixtures.__file__).resolve()}", "-cp", os.pathsep.join((str(fixture), str(production))),
            "api.BugRegressions"], check=True, cwd=work, timeout=60)

if __name__ == "__main__":
    main()
