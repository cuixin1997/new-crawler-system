"""Production queue-statistics client against a bounded loopback HTTP fixture.

Runs in a fresh temporary working directory. No real service, MySQL, broker,
private configuration, queue consumption or schema initialization is used.
"""
from pathlib import Path
import shutil
import subprocess
import tempfile


SOURCE = r'''
package api;

import com.sun.net.httpserver.*;
import framework.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class QueueManagementTest {
    static int checks;
    static final String PASSWORD="fixture-secret-never-return", VHOST="/中文 +";
    static final AtomicReference<String> mode=new AtomicReference<>("good");
    static final AtomicInteger redirects=new AtomicInteger(), requests=new AtomicInteger();
    static volatile CountDownLatch entered, release;
    static volatile String path, method, authorization;
    static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    static Map<String,Object> row(String name,long ready,long unacked){
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("name",name);row.put("vhost",VHOST);row.put("type","classic");row.put("state","running");
        row.put("messages",ready+unacked);row.put("messages_ready",ready);row.put("messages_unacknowledged",unacked);
        row.put("consumers",1L);row.put("message_bytes",100L);row.put("password",PASSWORD);return row;
    }
    static Map<String,Object> copy(Map<String,Object> source,String key,Object value){Map<String,Object> result=new LinkedHashMap<>(source);result.put(key,value);return result;}
    static Map<String,Object> config(int port){return new LinkedHashMap<>(Map.of("host","127.0.0.1","username","fixture-user","password",PASSWORD,"virtualHost",VHOST,"managementPort",port,"timeoutSeconds",2));}
    interface Action{void run()throws Exception;}
    static void denied(int code,Action action)throws Exception{
        try{action.run();throw new AssertionError("Expected rejection "+code);}
        catch(ApiException e){check(e.ret==code,"Wrong failure code "+e.ret);check(!e.getMessage().contains(PASSWORD)&&!e.getMessage().contains("127.0.0.1")&&!e.getMessage().contains("fixture-user"),"Error leaked configuration or response text");}
    }
    static void handler(HttpExchange exchange)throws java.io.IOException{
        requests.incrementAndGet();path=exchange.getRequestURI().getRawPath();method=exchange.getRequestMethod();authorization=exchange.getRequestHeaders().getFirst("Authorization");
        String selected=mode.get();
        byte[] data=Json.write(List.of(row("z_note_comment_list",7,2),row("a_search_notes",4,0))).getBytes(StandardCharsets.UTF_8);
        int status=200;
        if(selected.equals("unauthorized"))status=401;
        if(selected.equals("forbidden"))status=403;
        if(selected.equals("missing"))status=404;
        if(selected.equals("redirect")){status=302;exchange.getResponseHeaders().set("Location","http://127.0.0.1:"+exchange.getLocalAddress().getPort()+"/sink");}
        if(selected.equals("malformed"))data=("[{\"secret\":\""+PASSWORD).getBytes(StandardCharsets.UTF_8);
        if(selected.equals("duplicate"))data="[{\"name\":\"a\",\"name\":\"b\"}]".getBytes(StandardCharsets.UTF_8);
        if(selected.equals("invalid-utf8"))data=new byte[]{(byte)0xc3,0x28};
        if(selected.equals("deep"))data=("[".repeat(100)+"0"+"]".repeat(100)).getBytes(StandardCharsets.UTF_8);
        if(selected.equals("paged"))data="{\"items\":[],\"page_count\":2}".getBytes(StandardCharsets.UTF_8);
        if(selected.equals("large")){exchange.sendResponseHeaders(200,RabbitManagement.MAX_RESPONSE_BYTES+1L);exchange.close();return;}
        if(selected.equals("chunked-large")){exchange.sendResponseHeaders(200,0);try{exchange.getResponseBody().write(new byte[RabbitManagement.MAX_RESPONSE_BYTES+1]);}finally{exchange.close();}return;}
        if(selected.equals("slow")){try{Thread.sleep(2600);}catch(InterruptedException ignored){Thread.currentThread().interrupt();}}
        if(selected.equals("hold")){entered.countDown();try{release.await(10,TimeUnit.SECONDS);}catch(InterruptedException ignored){Thread.currentThread().interrupt();}}
        exchange.sendResponseHeaders(status,data.length);try{exchange.getResponseBody().write(data);}finally{exchange.close();}
    }
    static class Caller extends Collector {
        final String username;Caller(String username){this.username=username;}
        @Override public String getUsername(){return username;}
    }
    @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception{
        Field field=AuthManager.class.getDeclaredField("users");field.setAccessible(true);
        List<AuthManager.User> users=(List<AuthManager.User>)field.get(null);
        for(String name:List.of("fixture-admin","fixture-worker")){AuthManager.User user=new AuthManager.User();user.username=name;user.group=name.endsWith("admin")?"admin":"worker";users.add(user);}
        denied(401,()->new Caller(null).queues());denied(403,()->new Caller("fixture-worker").queues());
        HttpServer server=HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(),0),0);
        ExecutorService executor=Executors.newFixedThreadPool(6);server.setExecutor(executor);
        server.createContext("/api/queues/",QueueManagementTest::handler);
        server.createContext("/sink",exchange->{redirects.incrementAndGet();exchange.sendResponseHeaders(200,-1);exchange.close();});server.start();
        ExecutorService clients=Executors.newFixedThreadPool(2);
        try{
            Map<String,Object> c=config(server.getAddress().getPort());
            Map<String,Object> result=RabbitManagement.queues(c);
            check(method.equals("GET"),"Management operation must be GET");
            check(path.equals("/api/queues/%2F%E4%B8%AD%E6%96%87%20%2B"),"Vhost is not one encoded path segment: "+path);
            check(authorization.equals("Basic "+Base64.getEncoder().encodeToString(("fixture-user:"+PASSWORD).getBytes(StandardCharsets.UTF_8))),"Wrong stored-credential authentication");
            Map<String,Long> totals=(Map<String,Long>)result.get("totals");
            check(totals.get("messages")==13L&&totals.get("ready")==11L&&totals.get("unacknowledged")==2L,"Statistics counts changed");
            check(totals.get("bytes")==200L&&totals.get("consumers")==2L,"Statistics totals missing");
            List<Map<String,Object>> items=(List<Map<String,Object>>)result.get("items");
            check(items.get(0).get("name").equals("a_search_notes")&&items.get(0).get("dataType").equals("搜索列表"),"Queue ordering/type detection");
            check(items.get(1).get("dataType").equals("评论列表"),"Comment type detection");
            check(((Number)result.get("checkedAt")).longValue()>0,"Missing check timestamp");
            check(!Json.write(result).contains(PASSWORD)&&!Json.write(result).contains("password"),"Response leaked unselected fields");
            check(((Map<?,?>)RabbitManagement.statistics(List.of(),VHOST).get("totals")).get("messages").equals(0L),"Empty broker must produce zero");
            int before=requests.get();
            denied(400,()->RabbitManagement.queues(copy(c,"host","https://invalid.example/path")));
            denied(400,()->RabbitManagement.queues(copy(c,"host","")));
            denied(400,()->RabbitManagement.queues(copy(c,"managementPort",0L)));
            check(requests.get()==before,"Invalid endpoint attempted network IO");
            for(String selected:List.of("unauthorized","forbidden","missing","redirect","malformed","duplicate","invalid-utf8","deep","paged","large","chunked-large")){
                mode.set(selected);denied(502,()->RabbitManagement.queues(c));
            }
            check(redirects.get()==0,"Credentials were forwarded on redirect");
            mode.set("slow");long started=System.nanoTime();denied(504,()->RabbitManagement.queues(c));
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started)<4000,"Query exceeded bounded timeout");
            mode.set("hold");entered=new CountDownLatch(2);release=new CountDownLatch(1);
            Future<?> first=clients.submit(()->RabbitManagement.queues(c)),second=clients.submit(()->RabbitManagement.queues(c));
            check(entered.await(2,TimeUnit.SECONDS),"Concurrency fixture did not reach request slots");
            denied(429,()->RabbitManagement.queues(c));release.countDown();first.get(3,TimeUnit.SECONDS);second.get(3,TimeUnit.SECONDS);
            mode.set("good");RabbitManagement.queues(c);check(true,"Request slots released after failures");
            Map<String,Object> good=row("note",1,0);
            for(Object bad:List.of("string",List.of("bad"),List.of(copy(good,"messages_ready",-1L)),List.of(copy(good,"messages_ready",0.1)),List.of(copy(good,"messages_ready","1")),List.of(copy(good,"messages",2L)),List.of(copy(good,"vhost","wrong")),List.of(copy(good,"name","bad\nname")),List.of(good,good))){denied(502,()->RabbitManagement.statistics(bad,VHOST));}
            Map<String,Object> missing=copy(good,"message_bytes",null);denied(502,()->RabbitManagement.statistics(List.of(missing),VHOST));
            denied(502,()->RabbitManagement.statistics(List.of(row("a",Long.MAX_VALUE,0),row("b",1,0)),VHOST));
            denied(502,()->RabbitManagement.statistics(Collections.nCopies(RabbitManagement.MAX_QUEUES+1,good),VHOST));
            Map<String,Object> settings=new LinkedHashMap<>();settings.put("rabbit",c);
            CollectorSettings.save(Json.write(settings));
            Map<String,Object> publicRabbit=(Map<String,Object>)CollectorSettings.publicConfig().get("rabbit");
            check(publicRabbit.get("managementPort").equals((long)server.getAddress().getPort()),"Custom management port not saved");
            check(publicRabbit.get("hasPassword").equals(true)&&!publicRabbit.containsKey("password"),"Public config leaked password");
            CollectorSettings.save(Json.write(Map.of("rabbit",copy(publicRabbit,"managementPort",15670L))));
            check(((Map<?,?>)CollectorSettings.snapshot().get("rabbit")).get("password").equals(PASSWORD),"Old secret not preserved on settings save");
            CollectorSettings.save("{\"rabbit\":{\"host\":\"127.0.0.1\",\"username\":\"fixture\"}}");
            publicRabbit=(Map<String,Object>)CollectorSettings.publicConfig().get("rabbit");
            check(publicRabbit.get("managementPort").equals(15672L)&&publicRabbit.get("managementTls").equals(false),"Legacy config default regression");
            CollectorSettings.save("{\"rabbit\":{\"host\":\"127.0.0.1\",\"username\":\"fixture\",\"managementTls\":true}}");
            check(((Map<?,?>)CollectorSettings.publicConfig().get("rabbit")).get("managementPort").equals(15671L),"Management TLS default port");
            System.out.println("Queue management checks passed: "+checks+"; production client, loopback HTTP only, temporary private config, no MySQL or broker");
        }finally{if(release!=null)release.countDown();clients.shutdownNow();server.stop(0);executor.shutdownNow();}
    }
}
'''


def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="queue-management-") as folder:
        work = Path(folder)
        source = work / "QueueManagementTest.java"
        source.write_text(SOURCE, encoding="utf-8")
        production = [backend / "App.java", *sorted((backend / "framework").glob("*.java")),
                      *sorted((backend / "api").glob("*.java"))]
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-d", str(work),
                        *map(str, production), str(source)], check=True)
        subprocess.run([shutil.which("java"), "-Dfile.encoding=UTF-8", "-cp", str(work),
                        "api.QueueManagementTest"], cwd=work, check=True, timeout=50)


if __name__ == "__main__":
    main()
