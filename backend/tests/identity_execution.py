"""Identity retirement and execution boundary tests, independent in-memory SQLite only.

Production classes run with a shadow Db whose database identity and class origin
are asserted before writes. No backend starts, config reads, network, or devices.
Run: python -B -X utf8 backend/tests/identity_execution.py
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
import java.lang.reflect.*;
import java.util.*;
public final class IdentityExecutionTest {
 static int checks;
 static long n(Object value){return value==null?0:((Number)value).longValue();}
 static void check(boolean ok,String name){checks++;if(!ok)throw new AssertionError(name);}
 static void denied(int code,Runnable call){try{call.run();throw new AssertionError("expected denial "+code);}catch(ApiException e){check(e.ret==code,"wrong denial: "+e.getMessage());}}
 static Map<String,Object> row(long id){return Db.query("SELECT * FROM crawler_task WHERE id=?",id).get(0);}
 static void task(long id,String user,String device,int secondsAgo){
  Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,device_name,status,run_count,last_run_at,timeout_seconds) VALUES(?,?,?,?,?,'running',1,?,10)",id,"test-"+id,"plain",user,device,System.currentTimeMillis()/1000-secondsAgo);
 }
 static Map<String,Object> spawn(String user,String device,long id){return TaskManager.spawnChild(user,device,id,"child","plain",Map.of(),0,1);}
 static void report(String user,String device,long id,String status){TaskManager.reportTask(device,user,id,status,"fixture",1);}
 static String snapshot(){var all=new LinkedHashMap<String,Object>();for(String table:List.of("auth_user","auth_deleted_user","crawler_task_executor","crawler_business_device","crawler_device","crawler_task","crawler_collection_source"))all.put(table,Db.query("SELECT * FROM "+table));return Json.write(all);}
 @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception{
  check("isolated-fixture".equals(Db.info().get("database")),"fixture DB identity");
  check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"shadow Db class origin");
  var groupsField=AuthManager.class.getDeclaredField("groups");groupsField.setAccessible(true);
  for(String name:List.of("admin","worker")){var g=new AuthManager.Group();g.name=name;g.desc="fixture";((List<AuthManager.Group>)groupsField.get(null)).add(g);}
  Db.execute("CREATE TABLE auth_user(username TEXT PRIMARY KEY,salt TEXT,hash TEXT,grp TEXT,created_at INTEGER)");
  Db.execute("CREATE TABLE auth_group(name TEXT PRIMARY KEY,descr TEXT)");
  Db.execute("CREATE TABLE auth_group_apis(group_name TEXT,api TEXT)");
  Db.execute("CREATE TABLE auth_setting(k TEXT PRIMARY KEY,v TEXT)");
  Db.execute("CREATE TABLE auth_deleted_user(principal TEXT PRIMARY KEY,username TEXT,deleted_at INTEGER)");
  String old="owner_"+"x".repeat(26);
  for(String name:List.of("admin",old,"runner","other"))AuthManager.userAdd(name,"fixture-password",name.equals("admin")?"admin":"worker");
  CollectionStore.ensure();
  Db.execute("INSERT INTO crawler_business(id,code,name) VALUES(1,'plain','Plain')");
  Db.execute("INSERT INTO crawler_device(id,name,username,online) VALUES(1,'old-phone',?,1),(2,'runner-phone','runner',1)",old);
  Db.execute("INSERT INTO crawler_business_device(business_id,device_id) VALUES(1,1),(1,2)");
  task(1,old,"old-phone",0);task(2,"other","old-phone",0);
  Db.execute("INSERT INTO crawler_task_executor(task_id,username) VALUES(2,?),(1,'other')",old);
  Db.execute("INSERT INTO crawler_task_log(task_id,line,created_at) VALUES(1,'preserved log',1)");
  Db.execute("INSERT INTO crawler_collection_source(source_key,resource_key,detail_task_id,source_task_id,source_run_count,source_level,source_biz_code,source_submitter,root_task_id,parent_task_id,source_word,created_at) VALUES('history','resource',1,999,1,0,'plain',?,999,0,'word',1)",old);
  var oldSession=AuthManager.login(old,"fixture-password");
  String before=snapshot();
  Db.failSql="DELETE FROM auth_user";
  denied(500,()->AuthManager.userDel(old));
  check(before.equals(snapshot()),"failed deletion restores all archived ownership and grants");
  check(AuthManager.session(oldSession.token)!=null,"failed deletion preserves session");
  AuthManager.userDel(old);
  check(AuthManager.session(oldSession.token)==null,"successful deletion revokes session");
  String principal=String.valueOf(Db.cell("SELECT principal FROM auth_deleted_user WHERE username=?",old));
  check(principal.startsWith("!deleted:")&&principal.length()<=32,"archive key fits all owner columns and cannot be registered");
  check(old.equals(Db.cell("SELECT username FROM auth_deleted_user WHERE principal=?",principal)),"full original name retained");
  check(principal.equals(row(1).get("submitter")),"old task ownership archived");
  check("other".equals(row(2).get("submitter")),"foreign task ownership unchanged");
  check(principal.equals(Db.cell("SELECT source_submitter FROM crawler_collection_source WHERE source_key='history'")),"orphan source ownership archived");
  check(principal.equals(Db.cell("SELECT username FROM crawler_device WHERE id=1")),"old device retained under archived principal");
  check(n(Db.cell("SELECT enabled FROM crawler_device WHERE id=1"))==0&&n(Db.cell("SELECT online FROM crawler_device WHERE id=1"))==0,"old device disabled and offline");
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_business_device WHERE device_id=1"))==0,"old device grants revoked");
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_business_device WHERE device_id=2"))==1,"other device binding preserved");
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task_executor WHERE username=?",old))==0,"old explicit execution grants removed");
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task_executor WHERE username='other'"))==1,"other execution grants preserved");
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task"))==2&&n(Db.cell("SELECT COUNT(*) FROM crawler_task_log"))==1,"tasks and logs preserved");
  AuthManager.userAdd(old,"new-fixture-password","worker");
  check(!TaskManager.canExecuteTask(row(1),old)&&!TaskManager.canExecuteTask(row(2),old),"recreated user inherits no task permission");
  check(!TaskManager.businessExecutionGrant(old,"plain"),"recreated user inherits no business grant");
  denied(403,()->TaskManager.taskPause(1,old,false));
  denied(400,()->TaskManager.deviceHeartbeat(old,"old-phone"));
  denied(400,()->AuthManager.userAdd(principal,"fixture-password","worker"));
  TaskManager.taskPause(1,"admin",true);
  check(n(row(1).get("enabled"))==0,"admin still manages archived task");

  // No managed progress channel: fixed timeout must still guard writes immediately.
  task(10,"runner","runner-phone",60);
  long count=n(Db.cell("SELECT COUNT(*) FROM crawler_task"));
  denied(409,()->spawn("runner","runner-phone",10));
  denied(409,()->report("runner","runner-phone",10,"success"));
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task"))==count&&"running".equals(row(10).get("status")),"expired write attempts leave task graph and state unchanged");
  report("runner","runner-phone",10,"fail");
  check("fail".equals(row(10).get("status")),"expired run may still report failure for cleanup");
  task(11,"runner","runner-phone",0);
  Db.execute("UPDATE crawler_device SET enabled=0 WHERE id=2");
  denied(403,()->spawn("runner","runner-phone",11));
  denied(403,()->report("runner","runner-phone",11,"success"));
  report("runner","runner-phone",11,"fail");
  check("fail".equals(row(11).get("status")),"disabled device may report failure without creating work");
  Db.execute("UPDATE crawler_device SET enabled=1 WHERE id=2");
  task(12,"runner","runner-phone",0);TaskManager.taskPause(12,"runner",false);
  check(n(spawn("runner","runner-phone",12).get("taskId"))>0,"paused valid run may spawn");
  report("runner","runner-phone",12,"success");
  check("success".equals(row(12).get("status"))&&n(row(12).get("enabled"))==0,"paused run may finish without resuming future runs");
  report("runner","runner-phone",12,"success");
  check(n(row(12).get("run_count"))==1,"terminal duplicate report remains idempotent");
  task(100,"runner","runner-phone",0);
  denied(409,()->TaskManager.spawnChild("runner","runner-phone",100,"stale","plain",Map.of(),0,2));

  // Actual API dispatch, still no HttpServer.start or sockets.
  var service=new ApiServer(0);var classes=ApiServer.class.getDeclaredField("apiClasses");classes.setAccessible(true);
  ((Map<String,Class<? extends Api>>)classes.get(service)).put("Auth",Auth.class);
  var invoke=ApiServer.class.getDeclaredMethod("invoke",String.class,Map.class,String.class);invoke.setAccessible(true);
  var session=AuthManager.login("runner","fixture-password");
  int sessionCount=AuthManager.sessionList().size();
  var response=(ApiResult)invoke.invoke(service,"Auth.CheckCredentials",Map.of("username","runner","password","fixture-password"),null);
  check(response.ret==200&&response.data.equals(Map.of("ok",true,"username","runner")),"credential-check public API response contains no token");
  check(AuthManager.session(session.token)!=null&&AuthManager.sessionList().size()==sessionCount,"connection check neither creates nor revokes a session");
  var invalid=(ApiResult)invoke.invoke(service,"Auth.CheckCredentials",Map.of("username","runner"),null);
  check(invalid.ret==400,"credential-check API requires password");
  for(int i=0;i<4;i++)denied(401,()->AuthManager.checkCredentials("runner","wrong"));
  denied(401,()->AuthManager.login("runner","wrong"));
  denied(401,()->AuthManager.checkCredentials("runner","fixture-password"));
  denied(401,()->AuthManager.login("runner","fixture-password"));
  check(AuthManager.session(session.token)!=null,"failed credential tests do not revoke existing session");
  AuthManager.userResetPassword("runner","fixture-password");
  check("runner".equals(AuthManager.checkCredentials("runner","fixture-password")),"admin reset clears shared lockout");
  check(AuthManager.sessionList().stream().noneMatch(s->"runner".equals(s.get("username"))),"checkCredentials never opens a session even after reset");
  System.out.println("PASS: "+checks+" identity/execution/credential checks; isolated SQLite and API dispatch only");
 }
}
'''


def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="identity-execution-isolated-") as folder:
        work = Path(folder)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "api").mkdir()
        for relative, source in {
            "framework/Db.java": fixtures.DB_FIXTURE,
            "api/CollectorDelivery.java": fixtures.DELIVERY_FIXTURE,
            "api/CollectorSettings.java": fixtures.SETTINGS_FIXTURE,
            "api/IdentityExecutionTest.java": TEST,
        }.items():
            (fixture / relative).write_text(source, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], cwd=work, check=True)
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str, fixture.rglob("*.java"))], cwd=work, check=True)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", f"-Dfixture.python={sys.executable}",
                        f"-Dfixture.script={Path(fixtures.__file__).resolve()}", "-cp", os.pathsep.join((str(fixture), str(production))),
                        "api.IdentityExecutionTest"], cwd=work, check=True, timeout=60)


if __name__ == "__main__":
    main()
