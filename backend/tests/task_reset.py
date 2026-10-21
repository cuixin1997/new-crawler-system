"""Task reset regressions using shadow Db and independent in-memory SQLite only.

Never reads production DB configuration, starts a service, or contacts a phone/MQ.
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
import java.util.*;
import java.lang.reflect.*;
public class TaskResetTest {
 static int checks;
 static long n(Object x){return x==null?0:((Number)x).longValue();}
 static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
 static void denied(int code,Runnable work){try{work.run();throw new AssertionError("expected denial "+code);}catch(ApiException e){check(e.ret==code,"wrong denial: "+e.getMessage());}}
 static String rows(String table){return Json.write(Db.query("SELECT * FROM "+table+" ORDER BY 1"));}
 static class Business extends Biz {
  Business(String who,long id,boolean preview){token=who+"-token";session=AuthManager.session(token);params.put("id",id);params.put("preview",preview?1:0);}
  @SuppressWarnings("unchecked") Map<String,Object> reset(){return (Map<String,Object>)resetTasks();}
 }
 static class One extends Task {
  One(String who,long id){token=who+"-token";session=AuthManager.session(token);params.put("id",id);}
 }
 @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception {
  check("isolated-fixture".equals(Db.info().get("database")),"isolation identity");
  check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"shadow Db origin");
  Field uf=AuthManager.class.getDeclaredField("users");uf.setAccessible(true);
  Field sf=AuthManager.class.getDeclaredField("sessions");sf.setAccessible(true);
  for(String name:List.of("admin","alice","bob")){
   var u=new AuthManager.User();u.username=name;u.group=name.equals("admin")?"admin":"worker";((List<AuthManager.User>)uf.get(null)).add(u);
   var s=new AuthManager.Session();s.username=name;s.token=name+"-token";s.expireAt=System.currentTimeMillis()/1000+3600;((Map<String,AuthManager.Session>)sf.get(null)).put(s.token,s);
  }
  CollectionStore.ensure();
  Db.execute("INSERT INTO crawler_business(id,code,name) VALUES(1,'reset-a','A'),(2,'reset-b','B'),(3,'empty','Empty')");
  String[] states={"success","fail","pending","running","success","fail","success","success"};
  for(int i=1;i<=8;i++)Db.execute("INSERT INTO crawler_task(id,name,biz_code,level,parent_id,params,submitter,status,enabled,run_count,next_run_at,last_status,last_message,last_finish_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
   i,"task-"+i,i==7?"reset-b":"reset-a",i==5?1:i==6?2:0,i==5?1:i==6?5:0,"{\"id\":9007199254740993}",i==8?"bob":"alice",states[i-1],i==2||i==4?0:1,i,9999999999L,"previous","keep-history",123);
  Db.execute("INSERT INTO crawler_task_log(task_id,line,created_at) VALUES(1,'keep',1)");
  Db.execute("INSERT INTO crawler_collection_resource(resource_key,target_app,resource_type,resource_id,task_id,collected,managed_detail,created_at) VALUES('kept','app','post','P',5,1,1,1)");
  String before=rows("crawler_task"),resource=rows("crawler_collection_resource"),logs=rows("crawler_task_log");
  var preview=new Business("admin",1,true).reset();
  check(n(preview.get("total"))==5&&n(preview.get("resettable"))==4&&n(preview.get("running"))==1,"preview root scope");
  check(n(preview.get("success"))==2&&n(preview.get("failed"))==1&&n(preview.get("paused"))==1,"preview statuses");
  check(before.equals(rows("crawler_task"))&&n(Db.cell("SELECT COUNT(*) FROM crawler_collection_replay"))==0,"preview mutated tasks");
  denied(403,()->new Business("alice",1,false).reset());
  denied(401,()->new Business("expired",1,false).reset());
  denied(400,()->new Business("admin",999,false).reset());
  check(n(new Business("admin",3,false).reset().get("resetCount"))==0,"empty business");
  Db.failSql="INSERT INTO crawler_collection_replay";
  denied(500,()->new Business("admin",1,false).reset());
  check(before.equals(rows("crawler_task"))&&n(Db.cell("SELECT COUNT(*) FROM crawler_collection_replay"))==0,"failed batch did not roll back");
  var reset=new Business("admin",1,false).reset();
  check(n(reset.get("resetCount"))==4&&n(reset.get("running"))==1,"reset result");
  for(int id:List.of(1,2,3,8)){
   var row=Db.query("SELECT * FROM crawler_task WHERE id=?",id).get(0);
   check("pending".equals(row.get("status"))&&n(row.get("enabled"))==1&&n(row.get("next_run_at"))<9999999999L,"task not queued "+id);
   var original=new LinkedHashMap<>(((List<Map<String,Object>>)Json.read(before)).get(id-1));
   var retained=new LinkedHashMap<>(row);
   for(String key:List.of("status","enabled","next_run_at")){original.remove(key);retained.remove(key);}
   check(Json.write(original).equals(Json.write(retained)),"parameters/history/config changed "+id);
   check(n(Db.cell("SELECT next_run_count FROM crawler_collection_replay WHERE task_id=?",id))==id+1,"next round replay missing "+id);
  }
  for(int id:List.of(4,5,6,7)){
   var original=((List<Map<String,Object>>)Json.read(before)).get(id-1);
   check(Json.write(original).equals(Json.write(Db.query("SELECT * FROM crawler_task WHERE id=?",id).get(0))),"running/child/other business changed "+id);
  }
  check(resource.equals(rows("crawler_collection_resource"))&&logs.equals(rows("crawler_task_log")),"reset erased resources/logs");
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task"))==8,"reset changed task count");
  denied(403,()->new One("bob",5).run());
  denied(400,()->new One("alice",4).run());
  new One("alice",5).run();
  check("pending".equals(Db.cell("SELECT status FROM crawler_task WHERE id=5")),"single successful task not reset");
  check(n(Db.cell("SELECT next_run_count FROM crawler_collection_replay WHERE task_id=5"))==6,"single next round replay");
  check(CollectionStore.reuseCollected("alice",5)==null,"reset task skipped as already collected");
  new One("alice",6).run();
  check("pending".equals(Db.cell("SELECT status FROM crawler_task WHERE id=6")),"single failed task not reset");
  System.out.println("PASS: "+checks+" task reset checks; isolated SQLite, no production service/DB/device/MQ");
 }
}
'''


def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="task-reset-") as folder:
        work = Path(folder)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "api").mkdir()
        for relative, source in {"framework/Db.java": fixtures.DB_FIXTURE,
                                 "api/CollectorDelivery.java": fixtures.DELIVERY_FIXTURE,
                                 "api/CollectorSettings.java": fixtures.SETTINGS_FIXTURE,
                                 "api/TaskResetTest.java": TEST}.items():
            (fixture / relative).write_text(source, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], check=True)
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str, fixture.rglob("*.java"))], check=True)
        subprocess.run([shutil.which("java"), "-Dfile.encoding=UTF-8", f"-Dfixture.python={sys.executable}",
                        f"-Dfixture.script={Path(fixtures.__file__).resolve()}", "-cp",
                        os.pathsep.join((str(fixture), str(production))), "api.TaskResetTest"], cwd=work, check=True, timeout=90)


if __name__ == "__main__":
    main()
