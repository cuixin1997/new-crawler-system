"""Production task status WS + Android wire client, isolated SQLite and synthetic identities only."""
from pathlib import Path
import os,subprocess,sys,tempfile
import collection_builtins as fixture

TEST=r'''
package framework;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.lang.reflect.*;
import com.crawler.executor.TaskWebSocket;
public class ProgressRegression {
 static int checks;static long next=7000;static AtomicLong clock=new AtomicLong(100000);
 static int port;static WsServer server;
 static void check(boolean yes,String why){checks++;if(!yes)throw new AssertionError(why);}
 static void denied(Runnable fn){try{fn.run();throw new AssertionError("Expected rejection");}catch(ApiException expected){checks++;}}
 static long number(Object x){return ((Number)x).longValue();}
 static long task(){long id=next++;Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,status,device_name,run_count,last_run_at,timeout_seconds) VALUES(?,?,?,?,?,?,?,?,?)",id,"fixture","plain","alice","running","phone",1,System.currentTimeMillis()/1000,10);return id;}
 static TaskWebSocket socket(long id,int run,String device,String token)throws Exception{
  TaskWebSocket ws=new TaskWebSocket("ws://127.0.0.1:"+port+"/");
  ws.send(Json.write(Map.of("action","hello","channel","task_progress","token",token,"name",device,"taskId",id,"runCount",run)));return ws;
 }
 static Map<String,Object> read(TaskWebSocket ws)throws Exception{return Json.readMap(ws.read());}
 static void probe()throws Exception{var method=TaskProgressMonitor.class.getDeclaredMethod("probe");method.setAccessible(true);method.invoke(null);}
 static Map<String,Object> reply(Map<String,Object> query,long count){var m=new LinkedHashMap<String,Object>();m.put("action","progress_reply");m.put("taskId",query.get("taskId"));m.put("runCount",query.get("runCount"));m.put("nonce",query.get("nonce"));m.put("stage","search");m.put("scrolls",count);m.put("records",count);m.put("uploads",0);m.put("details",0);return m;}
 static Map<String,Object> row(long id){return Db.query("SELECT * FROM crawler_task WHERE id=?",id).get(0);}
 static Map<String,Object> cycle(TaskWebSocket ws,long count)throws Exception{probe();var q=read(ws);check("progress_query".equals(q.get("action")),"No server progress query");ws.send(Json.write(reply(q,count)));var ack=read(ws);check("progress_ack".equals(ack.get("action")),"No progress acknowledgment");return ack;}
 @SuppressWarnings("unchecked")public static void main(String[] args)throws Exception{
  check("isolated-fixture".equals(Db.info().get("database")),"Fixture identity missing");
  check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"Production Db loaded");
  var uf=AuthManager.class.getDeclaredField("users");uf.setAccessible(true);var users=(List<AuthManager.User>)uf.get(null);
  var sf=AuthManager.class.getDeclaredField("sessions");sf.setAccessible(true);var sessions=(Map<String,AuthManager.Session>)sf.get(null);
  for(String name:List.of("alice","bob")){var u=new AuthManager.User();u.username=name;u.group="worker";users.add(u);var s=new AuthManager.Session();s.username=name;s.token=name+"-token";s.expireAt=System.currentTimeMillis()/1000+3600;sessions.put(s.token,s);}
  Db.execute("INSERT INTO crawler_business(code,name) VALUES('plain','plain')");
  Db.execute("INSERT INTO crawler_device(name,username,enabled) VALUES('phone','alice',1),('foreign','bob',1)");
  TaskProgressMonitor.clock=clock::get;
  var route=TaskManager.class.getDeclaredMethod("handleMessage",long.class,String.class);route.setAccessible(true);
  server=new WsServer();var transport=TaskManager.class.getDeclaredField("ws");transport.setAccessible(true);transport.set(null,server);
  server.start(0,new WsServer.Handler(){public void onOpen(long c,String ip){}public void onClose(long c){TaskProgressMonitor.closed(c);}public void onMessage(long c,String text){try{route.invoke(null,c,text);}catch(Exception e){throw new RuntimeException(e);}}});
  var field=WsServer.class.getDeclaredField("serverSocket");field.setAccessible(true);port=((java.net.ServerSocket)field.get(server)).getLocalPort();
  TaskProgressMonitor.start(server);
  try{
   long id=task();
   try(var ws=socket(id,1,"phone","alice-token")){
    var welcome=read(ws);check("progress_welcome".equals(welcome.get("action")),"Authenticated monitor rejected");
    check(number(welcome.get("intervalSeconds"))==5,"Not a five-second query interval");
    clock.addAndGet(5000);var ack=cycle(ws,1);check(number(ack.get("progressRemainingMs"))==10000,"Actual progress did not renew window");
    Db.execute("UPDATE crawler_task SET last_run_at=? WHERE id=?",System.currentTimeMillis()/1000-20,id);
    check(TaskProgressMonitor.deadlineValid(row(id)),"Active progress failed original total deadline");
    clock.addAndGet(1000);ack=cycle(ws,1);check(number(ack.get("progressRemainingMs"))==9000,"Unchanged heartbeat renewed progress");
    var method=Class.forName("api.CollectionStore").getDeclaredMethod("requireAssigned",String.class,String.class,long.class,int.class);method.setAccessible(true);
    synchronized(AuthManager.class){synchronized(Db.class){check(method.invoke(null,"alice","phone",id,1)!=null,"Cloud writes rejected renewed lease");}}
    long expires=number(ack.get("progressRemainingMs"));clock.addAndGet(expires);
    check(!TaskProgressMonitor.deadlineValid(row(id)),"Unchanged heartbeats kept stalled script alive");
   }TaskProgressMonitor.completed(id,1);
   long replay=task();try(var ws=socket(replay,1,"phone","alice-token")){read(ws);probe();var response=reply(read(ws),1);ws.send(Json.write(response));var ack=read(ws);clock.addAndGet(1000);ws.send(Json.write(response));var duplicate=read(ws);check("progress_ack".equals(duplicate.get("action"))&&number(duplicate.get("progressRemainingMs"))==number(ack.get("progressRemainingMs"))-1000,"Duplicate response renewed lease or broke connection");}TaskProgressMonitor.completed(replay,1);
   long backward=task();try(var ws=socket(backward,1,"phone","alice-token")){read(ws);cycle(ws,2);probe();ws.send(Json.write(reply(read(ws),1)));check("task_cancel".equals(read(ws).get("action")),"Counter rollback accepted");}TaskProgressMonitor.completed(backward,1);
   long other=task();try(var ws=socket(other,1,"foreign","bob-token")){check("task_cancel".equals(read(ws).get("action")),"Foreign device monitor accepted");}
   try(var ws=socket(other,2,"phone","alice-token")){check("task_cancel".equals(read(ws).get("action")),"Wrong run accepted");}
   try(var ws=socket(other,1,"phone","invalid-token")){check("task_cancel".equals(read(ws).get("action")),"Invalid session accepted");}
   long cross=task();try(var ws=socket(cross,1,"phone","alice-token")){read(ws);probe();var response=reply(read(ws),1);response.put("taskId",other);ws.send(Json.write(response));check("task_cancel".equals(read(ws).get("action")),"Cross-task response accepted");}TaskProgressMonitor.completed(cross,1);
   long revoked=task();try(var ws=socket(revoked,1,"phone","alice-token")){read(ws);var old=sessions.remove("alice-token");probe();check("task_cancel".equals(read(ws).get("action")),"Revoked token kept monitor alive");sessions.put("alice-token",old);}TaskProgressMonitor.completed(revoked,1);
   long stopped=task();try(var ws=socket(stopped,1,"phone","alice-token")){read(ws);Db.execute("UPDATE crawler_task SET status='fail' WHERE id=?",stopped);probe();check("task_cancel".equals(read(ws).get("action")),"Stopped task did not cancel app");}TaskProgressMonitor.completed(stopped,1);
   long legacy=task();Db.execute("UPDATE crawler_task SET last_run_at=? WHERE id=?",System.currentTimeMillis()/1000-20,legacy);
   check(!TaskProgressMonitor.deadlineValid(row(legacy)),"Legacy worker lost fixed timeout fallback");
   long lost=task();Db.execute("UPDATE crawler_task SET timeout_seconds=600 WHERE id=?",lost);
   try(var ws=socket(lost,1,"phone","alice-token")){read(ws);clock.addAndGet(60001);check(TaskProgressMonitor.failureReason(row(lost)).contains("60秒"),"Silent task did not expire");}TaskProgressMonitor.completed(lost,1);
   long reconnect=task();Db.execute("UPDATE crawler_task SET timeout_seconds=600 WHERE id=?",reconnect);
   try(var ws=socket(reconnect,1,"phone","alice-token")){read(ws);cycle(ws,1);}
   clock.addAndGet(50000);
   try(var ws=socket(reconnect,1,"phone","alice-token")){var ack=read(ws);check(number(ack.get("remainingMs"))<=10000,"Reconnect alone renewed heartbeat window");}
   clock.addAndGet(10001);check(!TaskProgressMonitor.deadlineValid(row(reconnect)),"Reconnect revived stale execution");TaskProgressMonitor.completed(reconnect,1);
   check(number(Db.cell("SELECT COUNT(*) FROM crawler_device"))==2,"Monitor registered extra dispatch devices");
   var dispatchDevices=TaskManager.class.getDeclaredField("devices");dispatchDevices.setAccessible(true);
   check(((Map<?,?>)dispatchDevices.get(null)).isEmpty(),"Task progress channel entered WS dispatch device pool");
   TaskProgressMonitor.stop();TaskProgressMonitor.start(server);
   long timing=task();long tick=System.nanoTime();
   try(var ws=socket(timing,1,"phone","alice-token")){read(ws);var q=read(ws);long elapsed=(System.nanoTime()-tick)/1_000_000;
    check("progress_query".equals(q.get("action"))&&elapsed>=4000&&elapsed<8000,"Actual 5-second probe schedule wrong");
    ws.send(Json.write(reply(q,1)));check("progress_ack".equals(read(ws).get("action")),"Scheduled probe response failed");}
   TaskProgressMonitor.completed(timing,1);
   System.out.println("PASS: "+checks+" task progress checks; actual WS server/Android wire, isolated SQLite only");
  }finally{TaskProgressMonitor.stop();server.stop();}
 }
}
'''

def main():
    root=Path(__file__).resolve().parents[2]
    backend=root/'backend'
    with tempfile.TemporaryDirectory(prefix='progress-ws-isolated-') as d:
        work=Path(d);prod=work/'production';shadow=work/'fixture'
        (shadow/'framework').mkdir(parents=True);(shadow/'api').mkdir()
        for rel,src in {'framework/Db.java':fixture.DB_FIXTURE,'api/CollectorDelivery.java':fixture.DELIVERY_FIXTURE,'api/CollectorSettings.java':fixture.SETTINGS_FIXTURE,'framework/ProgressRegression.java':TEST}.items():
            (shadow/rel).write_text(src,encoding='utf-8')
        sources=[backend/'App.java',*sorted((backend/'framework').glob('*.java')),*sorted((backend/'api').glob('*.java')),root/'client-android/app/src/main/java/com/crawler/executor/TaskWebSocket.java']
        subprocess.run(['javac','-encoding','UTF-8','-d',str(prod),*map(str,sources)],check=True)
        subprocess.run(['javac','-encoding','UTF-8','-cp',str(prod),'-d',str(shadow),*map(str,shadow.rglob('*.java'))],check=True)
        subprocess.run(['java','-Dfile.encoding=UTF-8',f'-Dfixture.python={sys.executable}',f'-Dfixture.script={Path(fixture.__file__).resolve()}','-cp',os.pathsep.join([str(shadow),str(prod)]),'framework.ProgressRegression'],check=True,timeout=40)
if __name__=='__main__':main()
