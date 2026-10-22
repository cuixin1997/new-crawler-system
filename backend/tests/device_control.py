"""Production broker/API and real WS wire, isolated SQLite and synthetic identities only.

Never opens production configuration, starts the production App, or contacts a phone.
Run: python -X utf8 backend/tests/device_control.py
"""
from pathlib import Path
import os
import subprocess
import sys
import tempfile
import collection_builtins as fixture

TEST = r'''
package framework;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.lang.reflect.*;
import java.net.*;
import java.net.http.*;
import com.crawler.executor.TaskWebSocket;
public final class DeviceControlRegression {
 static int checks,port;static WsServer server;static AtomicLong clock=new AtomicLong(System.currentTimeMillis());
 static String epoch;static final String PNG="iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/l+kAAAAASUVORK5CYII=";
 static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
 static void denied(int ret,Runnable work){try{work.run();throw new AssertionError("Expected denial "+ret);}catch(ApiException error){check(error.ret==ret,"Wrong denial: "+error.ret+" "+error.getMessage());}}
 static long n(Object v){return ((Number)v).longValue();}
 @SuppressWarnings("unchecked") static Map<String,Object> map(Object x){return (Map<String,Object>)x;}
 static Map<String,Object> command(String name,String args,String lease,String key){return DeviceControlBroker.command("admin","admin-token",1,name,args,lease,key);}
 static Map<String,Object> status(String id){return DeviceControlBroker.operation("admin","admin-token",id);}
 static Map<String,Object> await(String id,String expected)throws Exception{for(int i=0;i<200;i++){Map<String,Object> o=status(id);if(expected.equals(o.get("status")))return o;Thread.sleep(10);}throw new AssertionError("Never reached "+expected+": "+status(id));}
 static TaskWebSocket socket(String name,String token)throws Exception{TaskWebSocket w=new TaskWebSocket("ws://127.0.0.1:"+port+"/");w.send(Json.write(Map.of("action","hello","channel","device_control","protocolVersion",1,"token",token,"name",name,"bootId","test-boot","capabilities",Map.of("snapshot",true),"state",Map.of("taskRunning",false,"accessibilityReady",true))));return w;}
 static Map<String,Object> read(TaskWebSocket w)throws Exception{for(;;){Map<String,Object> m=Json.readMap(w.read());if("control_ping".equals(m.get("action"))){w.send(Json.write(Map.of("action","control_state","connectionEpoch",epoch,"state",Map.of("taskRunning",false),"capabilities",Map.of("snapshot",true))));continue;}return m;}}
 static Map<String,Object> reply(Map<String,Object> q,boolean ok,Map<String,Object> data){Map<String,Object> r=new LinkedHashMap<>();r.put("action","control_result");for(String k:List.of("deviceId","connectionEpoch","requestId","nonce"))r.put(k,q.get(k));r.put("ok",ok);r.put("data",data);if(!ok)r.put("error","synthetic refusal");return r;}
 static String acquire(TaskWebSocket w,String key)throws Exception{Map<String,Object> op=command("debug_acquire","{\"ttlSeconds\":120}","",key);check(DeviceControlBroker.blocksTask("phone"),"Pending acquire did not block task claims");Map<String,Object> q=read(w);check("debug_acquire".equals(q.get("operation")),"Wrong acquire command");Map<String,Object> args=map(q.get("arguments"));w.send(Json.write(reply(q,true,args)));Map<String,Object> done=await((String)op.get("operationId"),"succeeded");return (String)map(done.get("result")).get("leaseId");}
 @SuppressWarnings("unchecked")public static void main(String[] args)throws Exception{
  check("isolated-fixture".equals(Db.info().get("database")),"Fixture identity missing");
  check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"Production Db loaded");
  Field uf=AuthManager.class.getDeclaredField("users");uf.setAccessible(true);List<AuthManager.User> users=(List<AuthManager.User>)uf.get(null);
  Field sf=AuthManager.class.getDeclaredField("sessions");sf.setAccessible(true);Map<String,AuthManager.Session> sessions=(Map<String,AuthManager.Session>)sf.get(null);
  for(String name:List.of("admin","admin2","worker","bob")){AuthManager.User u=new AuthManager.User();u.username=name;u.group=name.startsWith("admin")?"admin":"worker";u.salt="fake-salt-"+name;u.hash="fake-hash-"+name;users.add(u);AuthManager.Session s=new AuthManager.Session();s.username=name;s.token=name+"-token";s.expireAt=System.currentTimeMillis()/1000+3600;sessions.put(s.token,s);}
  Db.execute("INSERT INTO crawler_device(id,name,username,enabled,online) VALUES(1,'phone','worker',1,1),(2,'other','bob',1,1)");
  Db.execute("INSERT INTO crawler_business(id,code,name) VALUES(1,'plain','plain')");Db.execute("INSERT INTO crawler_business_device VALUES(1,1)");
  DeviceControlBroker.ensure();DeviceControlBroker.clock=clock::get;
  var route=TaskManager.class.getDeclaredMethod("handleMessage",long.class,String.class);route.setAccessible(true);
  server=new WsServer();Field field=TaskManager.class.getDeclaredField("ws");field.setAccessible(true);field.set(null,server);
  server.start(0,new WsServer.Handler(){public void onOpen(long c,String ip){}public void onClose(long c){DeviceControlBroker.closed(c);}public void onMessage(long c,String m){try{route.invoke(null,c,m);}catch(Exception e){throw new RuntimeException(e);}}});
  field=WsServer.class.getDeclaredField("serverSocket");field.setAccessible(true);port=((ServerSocket)field.get(server)).getLocalPort();DeviceControlBroker.start(server);
  try{
   check("groups".equals(AuthManager.effective("DeviceDebug.Command").get("access")),"Control API defaulted public");check("login".equals(AuthManager.effective("DeviceDebug.Upload").get("access")),"Upload must require login");
   denied(403,()->DeviceControlBroker.capabilities("worker","worker-token",1));denied(403,()->DeviceControlBroker.connectInfo("bob","bob-token","phone"));
   check(n(DeviceControlBroker.connectInfo("worker","worker-token","phone").get("protocolVersion"))==1,"Own connect info rejected");
   denied(409,()->command("snapshot","{}","","no-connect"));
   try(TaskWebSocket w=socket("phone","worker-token")){
    Map<String,Object> welcome=read(w);check("control_welcome".equals(welcome.get("action")),"Control auth rejected");epoch=(String)welcome.get("connectionEpoch");
    Field pool=TaskManager.class.getDeclaredField("devices");pool.setAccessible(true);check(((Map<?,?>)pool.get(null)).isEmpty(),"Control channel registered a task worker");
    Map<String,Object> caps=DeviceControlBroker.capabilities("admin","admin-token",1);check(Boolean.TRUE.equals(caps.get("controlConnected")),"Control connection missing");map(caps.get("capabilities")).put("snapshot",false);check(Boolean.TRUE.equals(map(DeviceControlBroker.capabilities("admin","admin-token",1).get("capabilities")).get("snapshot")),"Capabilities leaked mutable state");
    denied(400,()->command("shell","{}","","shell-key"));denied(400,()->command("snapshot","{\"maxEdge\":1000.5}","","bad-fraction"));denied(400,()->command("snapshot","{\"includeScreenshot\":1}","","bad-bool"));denied(400,()->command("ui_query","{\"selector\":{\"text\":1}}","","bad-selector"));denied(400,()->command("ui_query","{\"selector\":{\"regex\":\".*\"}}","","bad-regex"));denied(400,()->command("screenshot","{\"crop\":{\"left\":0,\"top\":0,\"right\":0,\"bottom\":10}}","","bad-crop"));
    denied(400,()->command("app_open","{\"packageName\":\"com.example.app\",\"url\":\"file:///private\"}","","bad-file-url"));
    denied(400,()->command("app_open","{\"packageName\":\"com.example.app\",\"url\":\"https://user:secret@example.test/\"}","","bad-user-url"));
    denied(400,()->command("app_open","{\"packageName\":\"com.example.app\",\"url\":\"xhsdiscover://note/id%0aunsafe\"}","","bad-control-url"));
    denied(409,()->command("app_open","{\"packageName\":\"com.example.app\",\"url\":\"xhsdiscover://note/fake-id\"}","","valid-deep-link"));
    denied(400,()->command("ocr","{\"region\":{\"left\":10,\"top\":0,\"right\":10,\"bottom\":20}}","","region-empty"));
    denied(400,()->command("find_image","{\"snapshotId\":\"s\",\"templateId\":\"t\",\"region\":{\"left\":0.5,\"top\":0,\"right\":20,\"bottom\":20}}","","region-fractional"));
    denied(400,()->command("ocr","{\"region\":{\"left\":0,\"top\":0,\"right\":20}}","","region-missing"));
    denied(400,()->command("find_image","{\"region\":{\"left\":0,\"top\":0,\"right\":20,\"bottom\":20,\"extra\":1}}","","region-extra"));
    denied(400,()->command("ocr","{\"region\":{\"left\":-1,\"top\":0,\"right\":20,\"bottom\":20}}","","region-negative"));
    denied(400,()->command("find_image","{\"region\":{\"left\":0,\"top\":0,\"right\":32769,\"bottom\":20}}","","region-oversize"));
    denied(400,()->command("ocr","{\"region\":\"0,0,20,20\"}","","region-type"));
    for(String vision:List.of("ocr","find_image")){
      Map<String,Object> roi=Map.of("left",12,"top",30,"right",160,"bottom",100);Map<String,Object> visionArgs=new LinkedHashMap<>(Map.of("snapshotId","fake-snapshot","region",roi));if(vision.equals("find_image")){visionArgs.put("templateId","fake-template");visionArgs.put("threshold",0.9);}
      Map<String,Object> visionOp=command(vision,Json.write(visionArgs),"",vision+"-region-pass");Map<String,Object> visionQ=read(w);Map<String,Object> forwarded=map(map(visionQ.get("arguments")).get("region"));check(n(forwarded.get("left"))==12&&n(forwarded.get("top"))==30&&n(forwarded.get("right"))==160&&n(forwarded.get("bottom"))==100,"Display-pixel ROI changed during forwarding");w.send(Json.write(reply(visionQ,true,Map.of("region",roi))));await((String)visionOp.get("operationId"),"succeeded");
    }
    denied(409,()->command("ui_action","{\"action\":\"home\"}","","no-lease-key"));
    Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,status,device_name) VALUES(1,'running','plain','worker','running','phone')");
    denied(409,()->command("debug_acquire","{}","","busy-acquire"));Db.execute("DELETE FROM crawler_task WHERE id=1");
    String lease=acquire(w,"acquire-key-1");
    Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,status) VALUES(2,'pending','plain','worker','pending')");Method claim=TaskManager.class.getDeclaredMethod("claimTask",long.class,String.class,int.class);claim.setAccessible(true);check(Boolean.FALSE.equals(claim.invoke(null,2L,"phone",0)),"Debug lease did not guard atomic WS/HTTP claim");
    denied(409,()->DeviceControlBroker.command("admin2","admin2-token",1,"ui_action","{\"action\":\"home\"}",lease,"other-admin-key"));
    Map<String,Object> action=command("ui_action","{\"action\":\"home\"}",lease,"action-key-1");Map<String,Object> actionQ=read(w);check("ui_action".equals(actionQ.get("operation")),"UI action did not dispatch");
    Map<String,Object> same=command("ui_action","{\"action\":\"home\"}",lease,"action-key-1");check(action.get("operationId").equals(same.get("operationId")),"Duplicate command changed id");denied(409,()->command("ui_action","{\"action\":\"back\"}",lease,"action-key-1"));
    w.send(Json.write(reply(actionQ,true,Map.of("performed",true))));await((String)action.get("operationId"),"succeeded");
    Map<String,Object> shot=command("snapshot","{}","","snapshot-key-1");Map<String,Object> shotQ=read(w);
    Map<String,Object> result=Map.of("ok",true,"data",Map.of("snapshotId","fake-snapshot","tree",Map.of("nodes",List.of(Map.of("text","private fixture page"))),"screenshot",Map.of("artifactId","screenshot","width",1,"height",1,"mimeType","image/png"),"artifacts",List.of(Map.of("artifactId","screenshot","mimeType","image/png","data",PNG,"width",1,"height",1))));
    denied(403,()->DeviceControlBroker.upload("worker","worker-token","phone",(String)shotQ.get("requestId"),epoch,(String)shotQ.get("nonce"),"wrong",Json.write(result)));
    DeviceControlBroker.upload("worker","worker-token","phone",(String)shotQ.get("requestId"),epoch,(String)shotQ.get("nonce"),(String)shotQ.get("uploadToken"),Json.write(result));
    Map<String,Object> done=await((String)shot.get("operationId"),"succeeded");check(!map(done.get("result")).containsKey("artifacts"),"Artifact bytes leaked into operation");check(PNG.equals(DeviceControlBroker.artifact("admin","admin-token",(String)shot.get("operationId"),"screenshot").get("data")),"Artifact was not retrievable");
    map(done.get("result")).put("snapshotId","mutated");check("fake-snapshot".equals(map(status((String)shot.get("operationId")).get("result")).get("snapshotId")),"Result leaked mutable state");
    denied(403,()->DeviceControlBroker.operation("admin2","admin2-token",(String)shot.get("operationId")));denied(403,()->DeviceControlBroker.artifact("admin2","admin2-token",(String)shot.get("operationId"),"screenshot"));
    String stored=String.valueOf(Db.cell("SELECT record_json FROM crawler_device_debug_receipt WHERE operation_id = ?",shot.get("operationId")));check(!stored.contains("private fixture page")&&!stored.contains(PNG)&&stored.contains("resultExpired"),"Durable receipt retained live content");
    long beforeExpiry=clock.get();clock.addAndGet(300001);Map<String,Object> expired=status((String)shot.get("operationId"));check(Boolean.TRUE.equals(expired.get("resultExpired"))&&!expired.containsKey("result"),"Expired live tree remained readable without sweep");denied(404,()->DeviceControlBroker.artifact("admin","admin-token",(String)shot.get("operationId"),"screenshot"));clock.set(beforeExpiry);
    Map<String,Object> release=command("debug_release","{}",lease,"release-key-1");Map<String,Object> releaseQ=read(w);w.send(Json.write(reply(releaseQ,true,Map.of("released",true))));await((String)release.get("operationId"),"succeeded");check(!DeviceControlBroker.blocksTask("phone"),"Release kept device occupied");
    String expiring=acquire(w,"acquire-expiring");clock.addAndGet(121_000);DeviceControlBroker.sweep();check(!DeviceControlBroker.blocksTask("phone"),"Expired lease blocked tasks");clock.set(System.currentTimeMillis());
   }
   // Reconnect authenticates a fresh epoch, never replays old command messages.
   Thread.sleep(80);try(TaskWebSocket w=socket("phone","worker-token")){
    Map<String,Object> welcome=read(w);String previousEpoch=epoch;epoch=(String)welcome.get("connectionEpoch");check(!epoch.equals(previousEpoch),"Epoch did not change");
    String lease=acquire(w,"acquire-reconnect");Map<String,Object> uncertain=command("ui_action","{\"action\":\"home\"}",lease,"uncertain-key");read(w);w.close();Thread.sleep(80);check("unknown".equals(status((String)uncertain.get("operationId")).get("status")),"Disconnect did not mark mutation unknown");check(!DeviceControlBroker.blocksTask("phone"),"Disconnected channel kept lease");
    DeviceControlBroker.stop();DeviceControlBroker.start(server);
    Map<String,Object> replay=command("ui_action","{\"action\":\"home\"}",lease,"uncertain-key");check(uncertain.get("operationId").equals(replay.get("operationId"))&&"unknown".equals(replay.get("status")),"Restart replayed uncertain mutation");
    users.stream().filter(u->u.username.equals("admin")).findFirst().get().hash="changed-hash";denied(404,()->status((String)uncertain.get("operationId")));users.stream().filter(u->u.username.equals("admin")).findFirst().get().hash="fake-hash-admin";
   }
   try(TaskWebSocket w=socket("phone","worker-token")){
    epoch=(String)read(w).get("connectionEpoch");String lease=acquire(w,"acquire-revoked");AuthManager.Session old=sessions.remove("admin-token");DeviceControlBroker.sweep();check(DeviceControlBroker.blocksTask("phone"),"Revocation resumed scheduling before local cleanup");w.send(Json.write(Map.of("action","control_state","connectionEpoch",epoch,"state",Map.of("taskRunning",false,"debugLeaseActive",false,"deviceWriteRunning",false),"capabilities",Map.of("snapshot",true))));Thread.sleep(40);check(!DeviceControlBroker.blocksTask("phone"),"Device-confirmed revocation retained lease");sessions.put("admin-token",old);
    DeviceControlBroker.deviceDisabled(1);check(Boolean.FALSE.equals(DeviceControlBroker.capabilities("admin","admin-token",1).get("controlConnected")),"Disabled channel still connected");
   }
   // HTTP guard exercises real routing without starting App, DB initialization or a phone.
   ApiServer api=new ApiServer(0);api.bind();Field rf=ApiServer.class.getDeclaredField("ready");rf.setAccessible(true);rf.set(api,true);Field af=ApiServer.class.getDeclaredField("apiClasses");af.setAccessible(true);((Map<String,Class<?>>)af.get(api)).put("DeviceDebug",api.DeviceDebug.class);Field hs=ApiServer.class.getDeclaredField("server");hs.setAccessible(true);int http=((com.sun.net.httpserver.HttpServer)hs.get(api)).getAddress().getPort();
   try{String body=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+http+"/?s=DeviceDebug.Command&deviceId=1&operation=snapshot&idempotencyKey=test-http-key")).header("token","admin-token").build(),HttpResponse.BodyHandlers.ofString()).body();check(n(Json.readMap(body).get("ret"))==400,"GET command bypassed POST-only guard");}finally{api.stop();}
   System.out.println("PASS: "+checks+" device control checks; production WS/API, isolated SQLite, no real DB/device");
  } finally {DeviceControlBroker.stop();server.stop();}
 }
}
'''


def main():
    root = Path(__file__).resolve().parents[2]
    backend = root / "backend"
    with tempfile.TemporaryDirectory(prefix="device-control-isolated-") as folder:
        work = Path(folder)
        production, shadow = work / "production", work / "fixture"
        (shadow / "framework").mkdir(parents=True)
        (shadow / "framework/Db.java").write_text(fixture.DB_FIXTURE, encoding="utf-8")
        (shadow / "framework/DeviceControlRegression.java").write_text(TEST, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")),
                   *sorted((backend / "api").glob("*.java")),
                   root / "client-android/app/src/main/java/com/crawler/executor/TaskWebSocket.java"]
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], check=True)
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", str(production), "-d", str(shadow),
                        *map(str, shadow.rglob("*.java"))], check=True)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", f"-Dfixture.python={sys.executable}",
                        f"-Dfixture.script={Path(fixture.__file__).resolve()}", "-cp",
                        os.pathsep.join([str(shadow), str(production)]), "framework.DeviceControlRegression"],
                       check=True, timeout=60)


if __name__ == "__main__":
    main()
