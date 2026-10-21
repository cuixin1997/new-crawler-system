"""SQL paging regression. Shadow Db + independent in-memory SQLite only; never loads db.json."""
from pathlib import Path
import os, subprocess, sys, tempfile
import collection_builtins as fixture

TEST = r'''
package api;
import framework.*;
import java.util.*;
import java.lang.reflect.*;
public class PaginationRegression {
 static int checks;
 static void check(boolean value,String why){checks++;if(!value)throw new AssertionError(why);}
 static long n(Object value){return value==null?0:((Number)value).longValue();}
 @SuppressWarnings("unchecked")static List<Map<String,Object>> items(Map<String,Object> p){return (List<Map<String,Object>>)p.get("items");}
 static Map<String,Object> page(String user,String biz,String q,int p,int size,String sort,String dir){return CollectionStore.taskPage(user,user+"-token",biz,-1,"",0,false,q,p,size,sort,dir);}
 static void denied(Runnable work){try{work.run();throw new AssertionError("Expected rejection");}catch(ApiException e){checks++;}}
 @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception {
  check("isolated-fixture".equals(Db.info().get("database")),"Wrong DB identity");
  check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"Real Db loaded");
  var usersField=AuthManager.class.getDeclaredField("users");usersField.setAccessible(true);
  var users=(List<AuthManager.User>)usersField.get(null);
  var sessionsField=AuthManager.class.getDeclaredField("sessions");sessionsField.setAccessible(true);
  var sessions=(Map<String,AuthManager.Session>)sessionsField.get(null);
  for(String name:List.of("alice","bob","admin")){
   var u=new AuthManager.User();u.username=name;u.group=name.equals("admin")?"admin":"worker";users.add(u);
   var s=new AuthManager.Session();s.username=name;s.token=name+"-token";s.expireAt=System.currentTimeMillis()/1000+3600;sessions.put(s.token,s);
  }
  CollectionStore.ensure();
  Db.execute("INSERT INTO crawler_business(code,name) VALUES('plain','plain'),('other','other')");
  Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,status) VALUES(1,'root','plain','alice','success')");
  for(int i=2;i<=1106;i++)Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,level,parent_id) VALUES(?,?,?,?,1,1)",i,String.format("note-%04d",i),"plain","alice");
  Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter) VALUES(1200,'private','plain','bob'),(1201,'shared','other','bob')");
  Db.execute("INSERT INTO crawler_task_executor(task_id,username) VALUES(1201,'alice')");
  Db.execute("INSERT INTO crawler_collection_source(source_key,resource_key,detail_task_id,source_task_id,source_run_count,source_level,source_biz_code,source_submitter,root_task_id,parent_task_id,created_at) VALUES('synthetic','synthetic',1201,1,1,0,'plain','alice',1,0,1)");
  int before=Db.statements;
  var first=page("alice","","",0,100,"id","desc");
  check(Db.statements-before==2,"Page performs N+1 row queries");
  check(n(first.get("total"))==1106&&items(first).size()==100,"Owner total/page cap wrong");
  check(n(items(first).get(0).get("id"))==1106,"Descending order wrong");
  for(int size:List.of(25,50,100)){
   var sized=page("alice","","",0,size,"id","desc");
   var next=page("alice","","",1,size,"id","desc");
   check(items(sized).size()==size&&n(sized.get("pageSize"))==size,"Selected page size ignored");
   check(items(next).size()==size&&n(items(next).get(0).get("id"))==1106-size,"Page offset ignored selected size");
  }
  Set<Long> seen=new HashSet<>();for(int p=0;p<12;p++)for(var row:items(page("alice","","",p,100,"id","desc")))if(p<=11)seen.add(n(row.get("id")));
  check(seen.size()==1106&&seen.contains(1L),"Rows beyond 500 lost");
  check(n(items(page("alice","","1",0,50,"id","desc")).get(0).get("id"))==1,"Exact old ID search failed");
  check(items(page("alice","","note-0002",0,50,"name","asc")).size()==1,"Name search failed");
  Db.execute("UPDATE crawler_task SET name='literal%_!value' WHERE id=2");
  check(items(page("alice","","%_!",0,50,"id","desc")).size()==1,"LIKE wildcards were not escaped");
  check(items(page("alice","","' OR 1=1 --",0,50,"id","desc")).isEmpty(),"Query injection");
  check(items(page("alice","","999999999999999999999999999",0,50,"id","desc")).isEmpty(),"Overflowing ID leaks rows");
  var last=page("alice","","",999,100,"id","desc");check(n(last.get("page"))==11&&items(last).size()==6,"Out-of-range page not corrected");
  var children=CollectionStore.taskPage("alice","alice-token","",1,"",1,false,"",0,100,"childCount","desc");
  check(n(children.get("total"))==1105,"Parent/level count not filtered");
  check(n(page("bob","","",0,100,"id","desc").get("total"))==2,"Owner scope wrong");
  var biz=page("alice","plain","",0,100,"id","desc");
  check(n(biz.get("total"))==1107&&n(items(biz).get(0).get("id"))==1201,"Source association or delegated auth lost");
  check(items(page("bob","plain","root",0,100,"id","desc")).isEmpty(),"Foreign task exposed in search/count");
  check(n(page("admin","","",0,100,"id","desc").get("total"))==1108,"Admin all scope wrong");
  check(items(CollectionStore.taskPage("admin","admin-token","",-1,"",0,true,"",0,100,"id","desc")).isEmpty(),"Admin mine ignored");
  denied(()->page("alice","","",0,101,"id","desc"));denied(()->page("alice","","",-1,10,"id","desc"));
  denied(()->page("alice","","",0,50,"id;DROP TABLE crawler_task","desc"));denied(()->page("alice","","",0,50,"id","desc;--"));
  denied(()->CollectionStore.taskPage("alice","bad","",-1,"",0,false,"",0,10,"id","desc"));
  for(String sort:List.of("id","name","bizCode","level","parentId","status","submitter","interval","deviceName","lastMessage","createdAt","nextRunAt","lastRunAt","runCount","childCount"))
   check(items(page("alice","","",0,5,sort,"asc")).size()==5,"Sort rejected: "+sort);
  seen.clear();long cursor=0;boolean more=true;int pages=0;
  while(more){var batch=TaskManager.childTaskPage("alice",1,true,cursor,100);for(var row:items(batch))check(seen.add(n(row.get("taskId"))),"Duplicate child");long next=n(batch.get("nextCursor"));more=Boolean.TRUE.equals(batch.get("hasMore"));check(!more||next>cursor,"Stuck cursor");cursor=next;pages++;}
  check(seen.size()==1105&&pages==12,"Missing child pages");
  check(TaskManager.childTasks("alice",1,true).size()==100,"Legacy children unbounded");
  denied(()->TaskManager.childTaskPage("bob",1,true,0,100));denied(()->TaskManager.childTaskPage("alice",1,true,0,101));
  for(int i=2000;i<2120;i++)Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,level,parent_id) VALUES(?,'private-child','other','bob',2,2)",i);
  var empty=TaskManager.childTaskPage("alice",2,true,0,100);
  check(items(empty).isEmpty()&&Boolean.TRUE.equals(empty.get("hasMore"))&&n(empty.get("nextCursor"))==2099,"Denied page failed to advance");
  var end=TaskManager.childTaskPage("alice",2,true,n(empty.get("nextCursor")),100);
  check(items(end).isEmpty()&&!Boolean.TRUE.equals(end.get("hasMore")),"Denied traversal did not end");
  seen.clear();cursor=0;for(;;){var batch=TaskManager.taskList("alice",false,-1,"",0,false,cursor,100);if(batch.isEmpty())break;for(var row:batch)check(seen.add(n(row.get("id"))),"Duplicate legacy list row");cursor=n(batch.get(batch.size()-1).get("id"));}
  check(seen.size()==1106,"Legacy list cursor truncated");
  // 251 running tasks must all settle, with every sweep SELECT bounded to <=100 rows.
  Db.execute("UPDATE crawler_task SET status='running',run_count=1,last_run_at=1,device_name='fixture',timeout_seconds=10 WHERE id BETWEEN 2 AND 252");
  var sweep=TaskManager.class.getDeclaredMethod("sweepTimeout");sweep.setAccessible(true);Db.checkSweep=true;sweep.invoke(null);Db.checkSweep=false;
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task WHERE status='running'"))==0,"Sweep skipped later batches");
  check(n(Db.cell("SELECT COUNT(*) FROM crawler_task WHERE status='fail'"))==251,"Sweep settled wrong tasks");
  System.out.println("PASS: "+checks+" SQL pagination checks; independent SQLite only");
 }
}
'''

def main():
    backend=Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix='task-pagination-isolated-') as folder:
        work=Path(folder);production=work/'production';shadow=work/'fixture'
        (shadow/'framework').mkdir(parents=True);(shadow/'api').mkdir()
        db=fixture.DB_FIXTURE.replace('public static int statements;', 'public static int statements; public static boolean checkSweep;')
        db=db.replace('return (List<Map<String,Object>>)call(sql,p).get("rows");', 'var rows=(List<Map<String,Object>>)call(sql,p).get("rows"); if(checkSweep && sql.startsWith("SELECT id,run_count,device_name,last_run_at,timeout_seconds FROM crawler_task") && rows.size()>100)throw new AssertionError("Unbounded sweep"); return rows;')
        for relative,source in {'framework/Db.java':db,'api/CollectorDelivery.java':fixture.DELIVERY_FIXTURE,'api/CollectorSettings.java':fixture.SETTINGS_FIXTURE,'api/PaginationRegression.java':TEST}.items():
            (shadow/relative).write_text(source,encoding='utf-8')
        sources=[backend/'App.java',*sorted((backend/'framework').glob('*.java')),*sorted((backend/'api').glob('*.java'))]
        subprocess.run(['javac','-encoding','UTF-8','-d',str(production),*map(str,sources)],check=True)
        subprocess.run(['javac','-encoding','UTF-8','-cp',str(production),'-d',str(shadow),*map(str,shadow.rglob('*.java'))],check=True)
        subprocess.run(['java','-Dfile.encoding=UTF-8',f'-Dfixture.python={sys.executable}',f'-Dfixture.script={Path(fixture.__file__).resolve()}','-cp',os.pathsep.join((str(shadow),str(production))),'api.PaginationRegression'],check=True,timeout=60)
if __name__=='__main__':main()
