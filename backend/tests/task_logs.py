"""Log cursor, retention and authorization regressions; shadow Db + memory SQLite.

No production configuration, service, device, account or broker is used.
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
public class TaskLogTest {
 static int checks;
 static long n(Object value){return value==null?0:((Number)value).longValue();}
 static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
 static void denied(int code,Runnable work){try{work.run();throw new AssertionError("missing denial");}catch(ApiException e){check(e.ret==code,"wrong denial "+e.ret);}}
 @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception {
  check("isolated-fixture".equals(Db.info().get("database")),"isolation identity");
  check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"shadow Db origin");
  var uf=AuthManager.class.getDeclaredField("users");uf.setAccessible(true);
  for(String name:List.of("alice","bob")){var user=new AuthManager.User();user.username=name;user.group="worker";((List<AuthManager.User>)uf.get(null)).add(user);}
  CollectionStore.ensure();
  Db.execute("INSERT INTO crawler_business(code,name) VALUES('logs','Logs')");
  Db.execute("INSERT INTO crawler_device(name,username) VALUES('phone','alice')");
  Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,status,device_name,run_count,last_run_at) VALUES(1,'one','logs','alice','running','phone',1,?),(2,'two','logs','bob','success','',1,1)",System.currentTimeMillis()/1000);
  for(int start=1;start<=5005;start+=100){
   var values=new ArrayList<Object>();var sql=new StringBuilder("INSERT INTO crawler_task_log(id,task_id,line,created_at) VALUES ");
   for(int id=start;id<Math.min(start+100,5006);id++){if(id>start)sql.append(',');sql.append("(?,1,?,100)");values.add(id);values.add("line-"+id);}
   Db.execute(sql.toString(),values.toArray());
  }
  Db.execute("INSERT INTO crawler_task_log(id,task_id,line,created_at) VALUES(5006,2,'foreign',100)");
  var recent=TaskManager.taskLog("alice",false,1,0);
  check(recent.size()==500&&n(recent.get(0).get("id"))==4506&&n(recent.get(499).get("id"))==5005,"default/order");
  check(TaskManager.taskLog("alice",false,1,99999).size()==5000,"max limit");
  var older=TaskManager.taskLog("alice",false,1,3,0,2508);
  check(older.size()==3&&n(older.get(0).get("id"))==2505&&n(older.get(2).get("id"))==2507,"history exclusive cursor/order");
  var newer=TaskManager.taskLog("alice",false,1,3,2508,0);
  check(newer.size()==3&&n(newer.get(0).get("id"))==2509&&n(newer.get(2).get("id"))==2511,"incremental oldest unseen records");
  check(TaskManager.taskLog("alice",false,1,3,5005,0).isEmpty(),"cursor leaked other task");
  check(TaskManager.taskLog("alice",false,1,3,0,1).isEmpty(),"first history cursor");
  denied(400,()->TaskManager.taskLog("alice",false,1,3,2,3));
  denied(400,()->TaskManager.taskLog("alice",false,1,3,-1,0));
  denied(403,()->TaskManager.taskLog("bob",false,1,3,0,0));
  check(TaskManager.taskLog("bob",true,1,3).size()==3,"admin log access");
  TaskManager.appendLogLines("phone","alice",1,"[\"new\"]",1);
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task_log WHERE task_id=1"))==TaskManager.LOG_KEEP,"retention count");
  check(n(Db.cell("SELECT MIN(id) FROM crawler_task_log WHERE task_id=1"))==7,"retention removed wrong rows");
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task_log WHERE task_id=2"))==1,"prune leaked to other task");
  String message="x".repeat(350)+" ValueError: essential-error-tail";
  TaskManager.reportTask("phone","alice",1,"fail",message,1);
  var terminal=TaskManager.taskLog("alice",false,1,1);
  check(terminal.get(0).get("line").toString().endsWith("essential-error-tail"),"terminal message truncated to first 200 chars");
  check(TaskManager.taskLog("alice",false,1,3,5005,0).stream().noneMatch(r->"foreign".equals(r.get("line"))),"incremental task isolation");
  System.out.println("PASS: "+checks+" log cursor/retention/error checks; isolated SQLite, no production service/DB/device");
 }
}
'''


def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="task-logs-") as folder:
        work = Path(folder)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "api").mkdir()
        for relative, source in {"framework/Db.java": fixtures.DB_FIXTURE,
                                 "api/CollectorDelivery.java": fixtures.DELIVERY_FIXTURE,
                                 "api/CollectorSettings.java": fixtures.SETTINGS_FIXTURE,
                                 "api/TaskLogTest.java": TEST}.items():
            (fixture / relative).write_text(source, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], check=True)
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str, fixture.rglob("*.java"))], check=True)
        subprocess.run([shutil.which("java"), "-Dfile.encoding=UTF-8", f"-Dfixture.python={sys.executable}",
                        f"-Dfixture.script={Path(fixtures.__file__).resolve()}", "-cp",
                        os.pathsep.join((str(fixture), str(production))), "api.TaskLogTest"], cwd=work, check=True, timeout=90)


if __name__ == "__main__":
    main()
