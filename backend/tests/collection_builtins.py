"""Exercise production collection APIs against isolated in-memory SQLite and fake MQ.

No service, production database, network publisher, credentials or third party
packages are used. SQLite executes the real bound SELECT/INSERT/UPDATE statements;
the fixture translates only MySQL DDL/UPSERT/FOR UPDATE syntax. This is not a
substitute for MySQL/real RabbitMQ integration validation.

Run from the repository root: python -X utf8 backend/tests/collection_builtins.py
"""
from pathlib import Path
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile


SCHEMAS = {
    "crawler_device_debug_receipt": "receipt_key TEXT PRIMARY KEY,request_hash TEXT NOT NULL,username TEXT NOT NULL,actor_version TEXT NOT NULL,device_id INTEGER NOT NULL,operation_id TEXT NOT NULL UNIQUE,record_json TEXT NOT NULL,created_at INTEGER NOT NULL",
    "crawler_collection_producer_success": "task_id INTEGER PRIMARY KEY,run_count INTEGER NOT NULL",
    "crawler_device_app_catalog": "device_id INTEGER PRIMARY KEY,apps TEXT NOT NULL,reported_at INTEGER NOT NULL,FOREIGN KEY(device_id) REFERENCES crawler_device(id) ON DELETE CASCADE",
    "crawler_collection_policy": "biz_code TEXT PRIMARY KEY,target_app TEXT NOT NULL DEFAULT '',resource_type TEXT NOT NULL DEFAULT 'detail',dedupe_mode TEXT NOT NULL DEFAULT 'none',updated_at INTEGER NOT NULL",
    "crawler_collection_resource": "resource_key TEXT PRIMARY KEY,target_app TEXT NOT NULL,resource_type TEXT NOT NULL,resource_id TEXT NOT NULL,task_id INTEGER NOT NULL DEFAULT 0,collected INTEGER NOT NULL DEFAULT 0,managed_detail INTEGER NOT NULL DEFAULT 0,last_delivery_id INTEGER NOT NULL DEFAULT 0,success_task_id INTEGER NOT NULL DEFAULT 0,success_run_count INTEGER NOT NULL DEFAULT 0,collected_at INTEGER NOT NULL DEFAULT 0,created_at INTEGER NOT NULL",
    "crawler_collection_source": "id INTEGER PRIMARY KEY AUTOINCREMENT,source_key TEXT NOT NULL UNIQUE,resource_key TEXT NOT NULL,detail_task_id INTEGER NOT NULL,source_task_id INTEGER NOT NULL,source_run_count INTEGER NOT NULL,source_level INTEGER NOT NULL,source_biz_code TEXT NOT NULL,source_submitter TEXT NOT NULL,root_task_id INTEGER NOT NULL,parent_task_id INTEGER NOT NULL,source_word TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL",
    "crawler_collection_delivery": "id INTEGER PRIMARY KEY AUTOINCREMENT,message_id TEXT NOT NULL UNIQUE,task_id INTEGER NOT NULL,run_count INTEGER NOT NULL,record_key TEXT NOT NULL,data_hash TEXT NOT NULL,resource_key TEXT NOT NULL DEFAULT '',metadata TEXT NOT NULL,state TEXT NOT NULL DEFAULT 'pending',lease_token TEXT NOT NULL DEFAULT '',lease_until INTEGER NOT NULL DEFAULT 0,confirmed_at INTEGER NOT NULL DEFAULT 0,created_at INTEGER NOT NULL",
    "crawler_collection_replay": "task_id INTEGER PRIMARY KEY,next_run_count INTEGER NOT NULL,created_at INTEGER NOT NULL",
}


def serve():
    db = sqlite3.connect(":memory:", isolation_level=None)
    db.row_factory = sqlite3.Row
    db.executescript("""
    CREATE TABLE crawler_business(id INTEGER PRIMARY KEY AUTOINCREMENT,code TEXT UNIQUE,name TEXT,descr TEXT DEFAULT '',default_params TEXT DEFAULT '',enabled INTEGER DEFAULT 1,created_at INTEGER DEFAULT 0,param_schema TEXT);
    CREATE TABLE crawler_task(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL,biz_code TEXT NOT NULL,level INTEGER DEFAULT 0,parent_id INTEGER DEFAULT 0,params TEXT DEFAULT '',submitter TEXT NOT NULL,interval_seconds INTEGER DEFAULT 0,timeout_seconds INTEGER DEFAULT 600,enabled INTEGER DEFAULT 1,status TEXT DEFAULT 'pending',device_name TEXT DEFAULT '',last_status TEXT DEFAULT '',last_message TEXT DEFAULT '',run_count INTEGER DEFAULT 0,created_at INTEGER DEFAULT 0,next_run_at INTEGER DEFAULT 0,last_run_at INTEGER DEFAULT 0,last_finish_at INTEGER DEFAULT 0);
    CREATE TABLE crawler_device(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT UNIQUE,username TEXT,enabled INTEGER DEFAULT 1,types TEXT DEFAULT '',ip TEXT DEFAULT '',online INTEGER DEFAULT 0,registered_at INTEGER DEFAULT 0,last_online_at INTEGER DEFAULT 0,task_ok INTEGER DEFAULT 0,task_fail INTEGER DEFAULT 0);
    CREATE TABLE crawler_business_device(business_id INTEGER NOT NULL,device_id INTEGER NOT NULL,PRIMARY KEY(business_id,device_id),FOREIGN KEY(business_id) REFERENCES crawler_business(id) ON DELETE CASCADE,FOREIGN KEY(device_id) REFERENCES crawler_device(id) ON DELETE CASCADE);
    CREATE TABLE crawler_task_executor(task_id INTEGER,username TEXT,PRIMARY KEY(task_id,username));
    CREATE TABLE crawler_task_log(id INTEGER PRIMARY KEY AUTOINCREMENT,task_id INTEGER,line TEXT,created_at INTEGER);
    """)
    for line in sys.stdin:
        try:
            request = json.loads(line)
            sql, params = request["sql"], request.get("params", [])
            if sql.startswith("CREATE TABLE IF NOT EXISTS crawler_collection_") or sql.startswith("CREATE TABLE IF NOT EXISTS crawler_device_app_catalog") or sql.startswith("CREATE TABLE IF NOT EXISTS crawler_device_debug_receipt"):
                table = re.search(r"EXISTS (\w+)", sql)[1]
                sql = f"CREATE TABLE IF NOT EXISTS {table} ({SCHEMAS[table]})"
            sql = sql.replace(" FOR UPDATE", "")
            if " ON DUPLICATE KEY UPDATE" in sql:
                table = re.search(r"INSERT INTO (\w+)", sql)[1]
                key = {"crawler_collection_policy": "biz_code", "crawler_collection_source": "source_key", "crawler_collection_replay": "task_id", "crawler_collection_producer_success": "task_id", "crawler_device": "name", "crawler_device_app_catalog": "device_id"}[table]
                sql = sql.replace(" ON DUPLICATE KEY UPDATE", f" ON CONFLICT({key}) DO UPDATE SET")
                sql = sql.replace("IF(username = VALUES(username), 1, online)", "CASE WHEN username = excluded.username THEN 1 ELSE online END")
                sql = sql.replace("IF(username = VALUES(username), VALUES(last_online_at), last_online_at)", "CASE WHEN username = excluded.username THEN excluded.last_online_at ELSE last_online_at END")
                sql = sql.replace("GREATEST(", "MAX(")
                sql = re.sub(r"VALUES\((\w+)\)", r"excluded.\1", sql)
            cursor = db.execute(sql, params)
            rows = [dict(row) for row in cursor.fetchall()] if cursor.description else []
            print(json.dumps({"rows": rows, "affectedRows": max(0, cursor.rowcount), "insertId": cursor.lastrowid or 0}, ensure_ascii=True), flush=True)
        except Exception as error:
            print(json.dumps({"error": f"{type(error).__name__}: {error}"}), flush=True)


DB_FIXTURE = r'''
package framework;
import java.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
public final class Db {
    private static final Process database;
    private static final BufferedWriter input;
    private static final BufferedReader output;
    public static int statements;
    public static boolean transaction;
    public static String failSql = "";
    public static Map<String,Object> info(){return Map.of("database","isolated-fixture");}
    static {
        try {
            database = new ProcessBuilder(System.getProperty("fixture.python"), "-X", "utf8", System.getProperty("fixture.script"), "--serve").redirectError(ProcessBuilder.Redirect.INHERIT).start();
            input = new BufferedWriter(new OutputStreamWriter(database.getOutputStream(), StandardCharsets.UTF_8));
            output = new BufferedReader(new InputStreamReader(database.getInputStream(), StandardCharsets.UTF_8));
            Runtime.getRuntime().addShutdownHook(new Thread(database::destroy));
        } catch (IOException e) { throw new ExceptionInInitializerError(e); }
    }
    private static synchronized Map<String,Object> call(String sql,Object... params) {
        statements++;
        if (!failSql.isEmpty() && sql.startsWith(failSql)) { failSql=""; throw new ApiException(500,"Synthetic DB failure"); }
        if (sql.chars().filter(c->c=='?').count()!=params.length) throw new AssertionError("SQL binding mismatch: "+sql);
        if (transaction && sql.startsWith("CREATE TABLE")) throw new AssertionError("DDL inside transaction");
        try {
            input.write(Json.write(Map.of("sql",sql,"params",Arrays.asList(params))));input.newLine();input.flush();
            String line=output.readLine();if(line==null)throw new AssertionError("SQLite fixture stopped");
            Map<String,Object> reply=Json.readMap(line);
            if(reply.containsKey("error"))throw new AssertionError(reply.get("error")+" SQL="+sql);
            return reply;
        }catch(IOException e){throw new UncheckedIOException(e);}
    }
    @SuppressWarnings("unchecked") public static List<Map<String,Object>> query(String sql,Object... p){return (List<Map<String,Object>>)call(sql,p).get("rows");}
    public static Map<String,Object> execute(String sql,Object... p){return call(sql,p);}
    public static Object cell(String sql,Object... p){List<Map<String,Object>> r=query(sql,p);return r.isEmpty()?null:r.get(0).values().iterator().next();}
    public static void txBegin(){call("BEGIN");transaction=true;}
    public static void txCommit(){call("COMMIT");transaction=false;}
    public static void txRollback(){call("ROLLBACK");transaction=false;}
}
'''

DELIVERY_FIXTURE = r'''
package api;
import framework.*;
import java.util.*;
final class CollectorDelivery {
    static int publishes, notices;
    static int routes;
    static String queueMode="fixed", queuePrefix="", fixedQueue="captured";
    static boolean routeEnabled=true;
    static boolean fail;
    static Runnable duringPublish;
    static Map<String,Object> last;
    static Map<String,Object> route(String url,String targetApp) {
        routes++;
        if(!routeEnabled)throw new ApiException("RabbitMQ未启用");
        String endpoint=url==null||url.isEmpty()?"":QueueNames.endpoint(url);
        if(queueMode.equals("url")&&endpoint.isEmpty())throw new ApiException("URL队列模式需要sourceUrl");
        String queue=queueMode.equals("url")?QueueNames.name(url,queuePrefix):fixedQueue;
        if(queue.isEmpty())throw new ApiException("固定队列未配置");
        Map<String,Object> route=new LinkedHashMap<>();route.put("mode",queueMode);route.put("queueName",queue);route.put("exchange","");route.put("routingKey",queue);route.put("endpoint",endpoint);
        if(queueMode.equals("url")){route.put("exchange",QueueNames.exchange(targetApp));route.put("topologyVersion",2);route.put("exchangeType","direct");}
        route.put("password","synthetic-credential-must-not-be-persisted");return route;
    }
    static Map<String,Object> publish(Map<String,Object> envelope) {
        if(Thread.holdsLock(Db.class)||Thread.holdsLock(AuthManager.class)||Db.transaction)throw new AssertionError("Network under authorization/database lock");
        publishes++;last=Json.readMap(Json.write(envelope));
        if(duringPublish!=null){Runnable action=duringPublish;duringPublish=null;action.run();}
        if(fail)throw new ApiException(503,"Synthetic unknown MQ outcome");
        return Map.of("confirmed",true,"messageId",envelope.get("messageId"));
    }
    static Map<String,Object> notifyEvent(String event,Map<String,Object> context){
        if(Thread.holdsLock(Db.class)||Thread.holdsLock(AuthManager.class))throw new AssertionError("Notify under lock");
        notices++;last=context;return Map.of("queued",true);
    }
}
'''

SETTINGS_FIXTURE = r'''
package api;
import java.util.*;
final class CollectorSettings {
    static Map<String,Object> runtimePolicy(String app){return Map.of("requestLimit",20,"restSeconds",30,"dailyLimit",500,"timezone","Asia/Shanghai");}
}
'''

TEST_SOURCE = r'''
package api;
import framework.*;
import java.util.*;
import java.lang.reflect.*;
public final class CollectionTest {
    static int checks;
    static final long NOW=System.currentTimeMillis()/1000;
    static class Request extends Task {
        Request(String user,Object... pairs){token=user+"-token";session=AuthManager.session(token);for(int i=0;i<pairs.length;i+=2)params.put((String)pairs[i],pairs[i+1]);}
    }
    static void check(boolean ok,String name){checks++;if(!ok)throw new AssertionError(name);}
    static long n(Object value){return value==null?0:((Number)value).longValue();}
    static void denied(int ret,Runnable action){try{action.run();throw new AssertionError("Expected "+ret);}catch(ApiException e){check(e.ret==ret,"Wrong error: "+e.ret+" "+e.getMessage());}}
    static void task(long id,long parent,int level,String biz,String owner,String device,int run,String status){
        Db.execute("INSERT INTO crawler_task(id,name,biz_code,level,parent_id,params,submitter,device_name,run_count,status,last_run_at,timeout_seconds) VALUES (?,?,?,?,?,?,?,?,?,?,?,600)",id,"Task-"+id,biz,level,parent,"{}",owner,device,run,status,NOW);
    }
    static void policy(String biz,String app,String type,String mode){
        Db.execute("INSERT INTO crawler_business(code,name) VALUES (?,?)",biz,biz);
        Db.execute("INSERT INTO crawler_collection_policy(biz_code,target_app,resource_type,dedupe_mode,updated_at) VALUES (?,?,?,?,?)",biz,app,type,mode,NOW);
    }
    static void running(long id,int run){Db.execute("UPDATE crawler_task SET status='running',enabled=1,device_name='phone',run_count=?,last_run_at=? WHERE id=?",run,NOW,id);}
    static Map<String,Object> detail(long source,int run,String id,String biz,long parent,String word){return CollectionStore.createDetail("worker","worker-token","phone",source,run,id,biz,parent,word,"{\"action\":\"detail\"}","");}
    static Map<String,Object> upload(long id,int run,String resource,String key,String data,String word){return CollectionStore.upload("worker","worker-token","phone",id,run,resource,key,data,word);}
    static Map<String,Object> uploadUrl(long id,int run,String resource,String key,String data,String word,String url){return CollectionStore.upload("worker","worker-token","phone",id,run,resource,key,data,word,url);}
    static String digest(Object... values){try{return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Json.write(values).getBytes(java.nio.charset.StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    @SuppressWarnings("unchecked") static List<Map<String,Object>> items(Map<String,Object> result){return (List<Map<String,Object>>)result.get("items");}
    @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception{
        Field uf=AuthManager.class.getDeclaredField("users");uf.setAccessible(true);
        List<AuthManager.User> users=(List<AuthManager.User>)uf.get(null);
        Field sf=AuthManager.class.getDeclaredField("sessions");sf.setAccessible(true);
        Map<String,AuthManager.Session> sessions=(Map<String,AuthManager.Session>)sf.get(null);
        for(String name:List.of("alice","worker","bob","admin")){
            AuthManager.User u=new AuthManager.User();u.username=name;u.group=name.equals("admin")?"admin":"worker";users.add(u);
            AuthManager.Session s=new AuthManager.Session();s.username=name;s.token=name+"-token";s.expireAt=NOW+3600;sessions.put(s.token,s);
        }
        CollectionStore.ensure();
        policy("rootbiz","app.one","post","none");policy("detailbiz","app.one","post","resource");policy("otherbiz","app.one","post","resource");
        policy("otherapp","app.two","post","resource");policy("othertype","app.one","user","resource");policy("plain","app.one","detail","none");
        Db.execute("INSERT INTO crawler_device(name,username,enabled) VALUES ('phone','worker',1)");
        Db.execute("INSERT INTO crawler_device(name,username,enabled) VALUES ('foreign','bob',1)");
        Db.execute("INSERT INTO crawler_device(name,username,enabled) VALUES ('reuse-phone','worker',1)");
        Db.execute("INSERT INTO crawler_business_device(business_id,device_id) SELECT b.id,d.id FROM crawler_business b,crawler_device d WHERE d.name='reuse-phone'");
        task(1,0,0,"rootbiz","alice","phone",1,"running");task(2,1,1,"rootbiz","alice","phone",1,"running");
        task(3,0,0,"otherbiz","bob","phone",1,"running");task(4,3,1,"otherbiz","bob","phone",1,"running");
        task(5,0,0,"plain","bob","foreign",1,"running");
        Db.execute("INSERT INTO crawler_task_executor(task_id,username) VALUES (1,'worker')");
        Db.execute("INSERT INTO crawler_task_executor(task_id,username) VALUES (3,'worker')");
        denied(401,()->CollectionStore.queryByBiz("worker","bad","rootbiz",-1,"",0,100));
        denied(403,()->upload(5,1,"","x","{}",""));
        denied(409,()->upload(2,2,"","x","{}",""));
        denied(403,()->CollectionStore.upload("worker","worker-token","foreign",2,1,"","x","{}",""));
        Db.execute("UPDATE crawler_device SET enabled=0 WHERE name='phone'");denied(403,()->upload(2,1,"","x","{}",""));Db.execute("UPDATE crawler_device SET enabled=1 WHERE name='phone'");
        Db.execute("UPDATE crawler_task SET last_run_at=1 WHERE id=2");denied(409,()->upload(2,1,"","x","{}",""));running(2,1);
        Db.execute("DELETE FROM crawler_task_executor WHERE task_id=1");
        check(TaskManager.canExecuteTask(CollectionStore.requireTask(2),"worker"),"Binding/in-flight grant incorrectly required individual authorization");
        denied(403,()->CollectionStore.createDetail("bob","bob-token","foreign",2,1,"P","detailbiz",0,"a","{}",""));
        Db.execute("INSERT INTO crawler_task_executor(task_id,username) VALUES(1,'worker')");
        Map<String,Object> first=detail(2,1,"P","detailbiz",0,"a");long canonical=n(first.get("taskId"));
        check(Boolean.TRUE.equals(first.get("created")),"First detail not created");
        check("P".equals(Json.readMap((String)Db.cell("SELECT params FROM crawler_task WHERE id=?",canonical)).get("detail_id")),"detail_id absent");
        Map<String,Object> repeat=detail(4,1,"P","otherbiz",0,"b");check(n(repeat.get("taskId"))==canonical&&!Boolean.TRUE.equals(repeat.get("created")),"Cross business failed to share");
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_collection_source"))==2,"Many-to-many source lost");
        check(n(detail(4,1,"P","otherapp",0,"b").get("taskId"))!=canonical,"APP namespaces collide");
        check(n(detail(4,1,"P","othertype",0,"b").get("taskId"))!=canonical,"Resource types collide");
        Map<String,Object> rootDetail=detail(1,1,"R","detailbiz",0,"a");
        check(Boolean.TRUE.equals(rootDetail.get("created"))&&n(rootDetail.get("level"))==1&&n(rootDetail.get("parentTaskId"))==1,"Root must create direct level1 detail");
        Map<String,Object> oldRoute=detail(1,1,"R","detailbiz",2,"a");
        check(Boolean.TRUE.equals(oldRoute.get("duplicate"))&&n(oldRoute.get("level"))==1&&n(oldRoute.get("requestedLevel"))==2,"Uncollected level1 resource must be reused across old level2 route");
        denied(400,()->detail(1,1,"bad-parent","detailbiz",4,"a"));
        denied(400,()->CollectionStore.createDetail("worker","worker-token","phone",2,1,"P","detailbiz",0,"a","{\"detail_id\":\"Q\"}",""));
        running(canonical,1);denied(400,()->detail(canonical,1,"no-level3","detailbiz",0,"a"));
        Map<String,Object> sent=upload(canonical,1,"P","body","{\"n\":1,\"s\":\"test\"}","a");
        check(Boolean.TRUE.equals(sent.get("confirmed"))&&CollectorDelivery.publishes==1,"First publish not confirmed");
        check(!CollectorDelivery.last.containsKey("submitter")&&n(CollectorDelivery.last.get("taskId"))==canonical,"Source identity must be server generated");
        check(n(Db.cell("SELECT collected FROM crawler_collection_resource WHERE task_id=?",canonical))==1,"Success marker absent");
        upload(canonical,1,"P","body","{\"s\":\"test\",\"n\":1}","a");check(CollectorDelivery.publishes==1,"Retry changed JSON key order republished");
        denied(409,()->upload(canonical,1,"P","body","{\"n\":2}","a"));
        denied(409,()->upload(canonical,1,"Q","body","{\"n\":1,\"s\":\"test\"}","a"));
        denied(409,()->upload(canonical,1,"P","body","{\"n\":1,\"s\":\"test\"}","changed"));
        Map<String,Object> already=detail(4,1,"P","otherbiz",0,"late");check(Boolean.TRUE.equals(already.get("collected"))&&n(already.get("taskId"))==canonical,"Successful rediscovery recreated task");
        check(CollectorDelivery.publishes==1,"Source association published MQ update");
        Map<String,Object> skip=upload(4,1,"P","other-record","{\"n\":3}","late");check(Boolean.TRUE.equals(skip.get("skipped"))&&CollectorDelivery.publishes==1,"Global successful upload did not skip");
        Db.execute("UPDATE crawler_task SET status='success' WHERE id=?",canonical);
        Map<String,Object> reuse=(Map<String,Object>)new Request("worker","taskId",canonical,"device","reuse-phone").pull();check(Boolean.TRUE.equals(reuse.get("reused")),"Already collected generated task not reused");
        new Request("alice","id",canonical).run();running(canonical,2);
        upload(canonical,2,"P","refresh","{\"n\":4}","a");check(CollectorDelivery.publishes==2,"Manual original task rerun did not refresh");
        upload(canonical,2,"P","second-body","{\"n\":5}","a");check(CollectorDelivery.publishes==2,"One refresh round published twice for same resource");
        check(n(Db.cell("SELECT collected FROM crawler_collection_resource WHERE task_id=?",canonical))==1,"Manual rerun erased permanent marker");
        // Any level may publish, and none mode never deduplicates across tasks.
        task(10,1,1,"plain","alice","phone",1,"running");task(11,10,2,"plain","alice","phone",1,"running");
        for(long id:List.of(1L,10L,11L))upload(id,1,"same-optional-id","one","{\"v\":1}","");
        check(CollectorDelivery.publishes==5,"0/1/2 upload or none mode failed");
        check(CollectionStore.reuseCollected("worker",1)==null,"Discovery task incorrectly skipped");
        // Unknown MQ outcome preserves stable messageId and does not mark success.
        long failed=n(detail(2,1,"FAIL","detailbiz",0,"a").get("taskId"));running(failed,1);
        CollectorDelivery.fail=true;denied(503,()->upload(failed,1,"FAIL","one","{}","a"));String unknown=(String)CollectorDelivery.last.get("messageId");
        String frozen=(String)Db.cell("SELECT metadata FROM crawler_collection_delivery WHERE message_id=?",unknown);
        check(n(Db.cell("SELECT collected FROM crawler_collection_resource WHERE task_id=?",failed))==0,"Failed MQ marked collected");
        check(!String.valueOf(Db.cell("SELECT metadata FROM crawler_collection_delivery WHERE message_id=?",unknown)).contains("\"data\""),"Payload persisted in DB metadata");
        detail(4,1,"FAIL","otherbiz",0,"later-source");
        CollectorDelivery.fail=false;upload(failed,1,"FAIL","one","{}","a");check(unknown.equals(CollectorDelivery.last.get("messageId")),"Unknown retry changed messageId");
        Map<String,Object> retryMetadata=new LinkedHashMap<>(CollectorDelivery.last);retryMetadata.remove("data");
        check(frozen.equals(Json.write(retryMetadata)),"Retry changed the frozen source/identity metadata");
        // A concurrent retry sees a live lease; publisher is never called under Db/Auth locks.
        long concurrent=n(detail(2,1,"CONCURRENT","detailbiz",0,"a").get("taskId"));running(concurrent,1);
        CollectorDelivery.duringPublish=()->denied(409,()->upload(concurrent,1,"CONCURRENT","one","{}","a"));
        upload(concurrent,1,"CONCURRENT","one","{}","a");
        // Publish success + database ack failure must remain retryable, never a false success.
        long ackFail=n(detail(2,1,"ACKFAIL","detailbiz",0,"a").get("taskId"));running(ackFail,1);
        CollectorDelivery.duringPublish=()->Db.failSql="UPDATE crawler_collection_delivery SET state='confirmed'";
        denied(500,()->upload(ackFail,1,"ACKFAIL","one","{}","a"));
        check(n(Db.cell("SELECT collected FROM crawler_collection_resource WHERE task_id=?",ackFail))==0,"DB ack failure marked resource success");
        upload(ackFail,1,"ACKFAIL","one","{}","a");
        // An old acknowledgement may confirm its own ID, but cannot overwrite a newer resource round.
        long late=n(detail(2,1,"LATE","detailbiz",0,"a").get("taskId"));running(late,1);
        CollectorDelivery.duringPublish=()->{
            Db.execute("UPDATE crawler_collection_delivery SET lease_until=0 WHERE task_id=?",late);
            Db.execute("UPDATE crawler_task SET status='success' WHERE id=?",late);
            new Request("alice","id",late).run();running(late,2);
            upload(late,2,"LATE","new","{\"round\":2}","a");
        };
        upload(late,1,"LATE","old","{\"round\":1}","a");
        check(n(Db.cell("SELECT success_run_count FROM crawler_collection_resource WHERE task_id=?",late))==2,"Late old ack overwrote newer round marker");
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_collection_delivery WHERE task_id=? AND state='confirmed'",late))==2,"Ack fact lost across lease change");
        // Source snapshots are bounded; all source relations remain available via cursor pagination.
        long many=n(detail(2,1,"MANY","detailbiz",0,"first").get("taskId"));
        for(int i=0;i<205;i++)detail(2,1,"MANY","detailbiz",0,"word-"+i);
        running(many,1);upload(many,1,"MANY","body","{}","");
        check(((List<?>)CollectorDelivery.last.get("sources")).size()==200&&Boolean.TRUE.equals(CollectorDelivery.last.get("sourcesTruncated")),"Unbounded MQ source snapshot");
        int sourceTotal=0;long sourceCursor=0;boolean sourceMore=true;
        while(sourceMore){Map<String,Object> batch=CollectionStore.sources("worker","worker-token",many,sourceCursor,100);sourceTotal+=items(batch).size();sourceCursor=n(batch.get("nextCursor"));sourceMore=Boolean.TRUE.equals(batch.get("hasMore"));}
        check(sourceTotal==207,"Bounded envelope lost persisted source relations");
        // A failed write rolls back child, resource and association together.
        long countBefore=n(Db.cell("SELECT COUNT(*) FROM crawler_task"));Db.failSql="INSERT INTO crawler_collection_source";
        denied(500,()->detail(2,1,"ROLLBACK","detailbiz",0,"a"));
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_task"))==countBefore&&n(Db.cell("SELECT COUNT(*) FROM crawler_collection_resource WHERE resource_id='ROLLBACK'"))==0,"CreateDetail leaked partial transaction");
        // Pending detail is completed by reuse when another producing layer already sent its resource.
        long pending=n(detail(2,1,"EARLY","detailbiz",0,"a").get("taskId"));
        CollectorDelivery.duringPublish=()->{
            Map<?,?> deferred=(Map<?,?>)new Request("worker","taskId",pending,"device","reuse-phone").pull();
            check(!Boolean.TRUE.equals(deferred.get("claimed"))&&"resource_publishing".equals(deferred.get("reason")),"Pending detail ran concurrently with resource upload");
        };
        upload(4,1,"EARLY","early","{}","b");
        Map<String,Object> pendingReuse=(Map<String,Object>)new Request("worker","taskId",pending,"device","reuse-phone").pull();
        check(Boolean.TRUE.equals(pendingReuse.get("reused"))&&"success".equals(Db.cell("SELECT status FROM crawler_task WHERE id=?",pending)),"Pending canonical task collected again");
        new Request("alice","id",pending).run();
        Db.execute("UPDATE crawler_task SET status='success' WHERE id=2");
        Map<String,Object> claimed=(Map<String,Object>)new Request("worker","taskId",pending,"device","reuse-phone").pull();
        check(Boolean.TRUE.equals(claimed.get("claimed"))&&n(((Map<?,?>)claimed.get("task")).get("runCount"))==1,"Explicit rerun/Pull runCount lost");
        running(2,1);
        // Source query cannot expose another owner's foreign params or unauthorized source relationships.
        Map<String,Object> visible=CollectionStore.sources("alice","alice-token",canonical,0,100);
        check(items(visible).stream().allMatch(s->n(s.get("rootTaskId"))==1),"Foreign source relationship leaked");
        check(items(visible).stream().noneMatch(s->s.containsKey("params")),"Foreign parameters leaked");
        Map<String,Object> shared=CollectionStore.sources("worker","worker-token",canonical,0,100);
        check(items(shared).size()>=3&&items(shared).get(0).containsKey("resourceId"),"Authorized many-to-many source metadata missing");
        denied(403,()->CollectionStore.sources("bob","bob-token",canonical,0,100));
        // Query pagination executes the actual authorization EXISTS SQL and has no 500 row truncation.
        for(int i=0;i<625;i++)task(1000+i,0,0,"pagebiz","alice","",0,"pending");
        Db.execute("INSERT INTO crawler_business(code,name) VALUES ('pagebiz','pagebiz')");
        int seen=0;long cursor=0;boolean more=true;while(more){Map<String,Object> page=CollectionStore.queryByBiz("alice","alice-token","pagebiz",-1,"",cursor,100);seen+=items(page).size();cursor=n(page.get("nextCursor"));more=Boolean.TRUE.equals(page.get("hasMore"));}
        check(seen==625,"Query truncated at 500");
        check(items(CollectionStore.queryByBiz("bob","bob-token","pagebiz",-1,"",0,500)).isEmpty(),"Query exposed unrelated tasks");
        check(items(CollectionStore.queryByBiz("worker","worker-token","otherbiz",2,"",0,500)).stream().anyMatch(t->n(t.get("taskId"))==canonical),"Source business lookup missing authorized shared task");
        check(items(CollectionStore.queryByBiz("bob","bob-token","otherbiz",2,"",0,500)).stream().noneMatch(t->n(t.get("taskId"))==canonical),"Source association granted foreign execution permission");
        check(items(CollectionStore.queryByBiz("alice","alice-token","x' OR 1=1 --",-1,"",0,500)).isEmpty(),"SQL injection via bizCode");
        Map<String,Object> parentView=items(CollectionStore.queryByBiz("worker","worker-token","rootbiz",1,"",0,100)).stream().filter(t->n(t.get("taskId"))==2).findFirst().orElseThrow();
        check(n(parentView.get("childCount"))>0&&n(parentView.get("parentId"))==n(parentView.get("parentTaskId")),"Task list parent/child compatibility fields absent");
        check("alice".equals(parentView.get("submitter"))&&"phone".equals(parentView.get("deviceName"))&&parentView.get("params") instanceof Map<?,?>,"Task metadata/params contract changed");
        check(parentView.keySet().containsAll(List.of("lastStatus","lastMessage","lastFinishAt","createdAt","lastRunAt")),"Task lifecycle display fields absent");
        long beforeHidden=n(parentView.get("childCount"));
        task(1800,2,2,"hidden","bob","",0,"pending");
        // Inherited grants authorize worker, but mere parent ownership does not authorize Alice to Bob's child.
        Map<String,Object> ownerView=items(CollectionStore.queryByBiz("alice","alice-token","rootbiz",1,"",0,100)).stream().filter(t->n(t.get("taskId"))==2).findFirst().orElseThrow();
        check(n(ownerView.get("childCount"))==beforeHidden,"Child count leaked a child outside the viewer's execution authorization");
        Db.execute("DELETE FROM crawler_task WHERE id=1800");
        denied(400,()->CollectionStore.queryByBiz("alice","alice-token","pagebiz",-1,"",0,501));
        // Runtime config works before claim; notifications require a currently assigned run.
        check("app.one".equals(CollectionStore.runtimeConfig("worker","worker-token",2).get("targetApp")),"Runtime policy absent");
        CollectionStore.notifyEvent("worker","worker-token","phone",2,1,"cooldown","app.one","account");check(CollectorDelivery.notices==1,"Notification missing");
        denied(400,()->CollectionStore.notifyEvent("worker","worker-token","phone",2,1,"cooldown","app.two","account"));
        denied(400,()->CollectionStore.notifyEvent("worker","worker-token","phone",2,1,"arbitrary","app.one","account"));
        denied(409,()->CollectionStore.notifyEvent("worker","worker-token","phone",2,99,"cooldown","app.one","account"));
        denied(400,()->upload(2,1,"","k","\"scalar\"",""));
        denied(400,()->upload(2,1,"","k","{\"v\":\""+"中".repeat(7_000_000)+"\"}",""));
        denied(400,()->upload(2,1,"","x".repeat(129),"{}",""));
        // Old business clients omit new policy fields; editing the name must preserve dedupe policy.
        long bizId=n(Db.cell("SELECT id FROM crawler_business WHERE code='detailbiz'"));
        CollectionStore.saveBusiness("admin","admin-token",bizId,"detailbiz","renamed","","{}",true,null,null,null);
        check("resource".equals(CollectionStore.policy("detailbiz").get("dedupeMode")),"Legacy business save reset dedupe policy");
        denied(400,()->CollectionStore.saveBusiness("admin","admin-token",0,"badbiz","bad","","{}",true,"","post","resource"));
        denied(403,()->CollectionStore.saveBusiness("worker","worker-token",0,"deny","bad","","{}",true,"app.one","post","none"));
        // Once accepted, a real MQ ack still settles metadata after session cancellation.
        long revoke=n(detail(2,1,"REVOKE","detailbiz",0,"a").get("taskId"));running(revoke,1);
        AuthManager.Session workerSession=sessions.get("worker-token");CollectorDelivery.duringPublish=()->sessions.remove("worker-token");
        check(Boolean.TRUE.equals(upload(revoke,1,"REVOKE","one","{}","a").get("confirmed")),"Revocation discarded acknowledged MQ fact");
        denied(401,()->upload(revoke,1,"REVOKE","two","{}","a"));sessions.put("worker-token",workerSession);
        // URL routes are server-derived and frozen; raw query/fragment/credentials never enter metadata.
        CollectorDelivery.queueMode="url";CollectorDelivery.queuePrefix="prod";
        String sourceUrl="https://Api.Example.COM:443/v1/detail?token=PRIVATE_QUERY#PRIVATE_FRAGMENT";
        Map<String,Object> routed=uploadUrl(10,1,"","url-record","{\"ok\":true}","",sourceUrl);
        String queue="prod_api_example_com_v1_detail";
        check(queue.equals(routed.get("queueName")),"URL queue name not returned");
        check("app_one".equals(routed.get("exchangeName")),"APP exchange name not returned");
        Map<?,?> newRoute=(Map<?,?>)CollectorDelivery.last.get("deliveryRoute");
        check(n(newRoute.get("topologyVersion"))==2&&"direct".equals(newRoute.get("exchangeType")),"Topology version/direct exchange not frozen");
        check("api.example.com/v1/detail".equals(CollectorDelivery.last.get("sourceEndpoint")),"Endpoint not canonical");
        String routeMetadata=(String)Db.cell("SELECT metadata FROM crawler_collection_delivery WHERE message_id=?",routed.get("messageId"));
        check(!routeMetadata.contains("PRIVATE_")&&!routeMetadata.contains("password")&&!routeMetadata.contains("synthetic-credential"),"URL query/fragment or broker credential persisted");
        int routedPublishes=CollectorDelivery.publishes, routeCalls=CollectorDelivery.routes;
        CollectorDelivery.queuePrefix="changed";CollectorDelivery.queueMode="fixed";CollectorDelivery.fixedQueue="unrelated";
        Map<String,Object> routedDuplicate=uploadUrl(10,1,"","url-record","{\"ok\":true}","","https://api.example.com/v1/detail?other=value");
        check(queue.equals(routedDuplicate.get("queueName"))&&CollectorDelivery.routes==routeCalls&&CollectorDelivery.publishes==routedPublishes,"Confirmed retry changed its queue after mode/prefix change");
        check("app_one".equals(routedDuplicate.get("exchangeName")),"Duplicate guessed current exchange instead of frozen route");
        denied(409,()->uploadUrl(10,1,"","url-record","{\"ok\":true}","","https://api.example.com/v2/detail"));
        // An unknown publish outcome retries the original frozen URL route, despite configuration edits.
        CollectorDelivery.queueMode="url";CollectorDelivery.queuePrefix="first";CollectorDelivery.fail=true;
        denied(503,()->uploadUrl(11,1,"","url-failure","{}","","https://api.example.com/v1/detail?secret=ONE"));
        String routedUnknownId=(String)CollectorDelivery.last.get("messageId");int unknownRouteCalls=CollectorDelivery.routes;
        CollectorDelivery.queueMode="fixed";CollectorDelivery.fixedQueue="new_fixed";CollectorDelivery.fail=false;
        Map<String,Object> routedRetry=uploadUrl(11,1,"","url-failure","{}","","https://API.EXAMPLE.com/v1/detail?secret=TWO#new");
        check("first_api_example_com_v1_detail".equals(routedRetry.get("queueName"))&&CollectorDelivery.routes==unknownRouteCalls,"Unconfirmed retry regenerated current route");
        check("app_one".equals(routedRetry.get("exchangeName")),"Pending retry changed APP exchange");
        check(routedUnknownId.equals(routedRetry.get("messageId")),"URL retry changed message id");
        // Missing URL is an error only for a new URL-mode publication, not an already-collected resource.
        CollectorDelivery.queueMode="url";CollectorDelivery.queuePrefix="prod";
        denied(400,()->upload(10,1,"","missing-url","{}",""));
        CollectorDelivery.routeEnabled=false;denied(400,()->uploadUrl(10,1,"","disabled-route","{}","","https://api.example.com/x"));CollectorDelivery.routeEnabled=true;
        Map<String,Object> knownWithoutUrl=upload(4,1,"P","no-route-needed","{}","known");
        check(Boolean.TRUE.equals(knownWithoutUrl.get("skipped"))&&"captured".equals(knownWithoutUrl.get("queueName")),"Known resource skip required a new URL or reported a new queue");
        for(String badUrl:List.of("file:///secret","https://user:pass@api.example.com/x","https://api.example.com/\n","\n","https://api.example.com/"+"a".repeat(4096))){
            denied(400,()->uploadUrl(10,1,"","invalid-url","{}","",badUrl));
        }
        // The API never accepts a script-selected queue name as a routing instruction.
        Map<String,Object> requested=(Map<String,Object>)new Request("worker","taskId",10L,"runCount",1,"device","phone","recordKey","queue-injection", "data","{}","sourceUrl","https://api.example.com/real","queueName","attacker_selected","targetApp","attacker.package").uploadData();
        check("prod_api_example_com_real".equals(requested.get("queueName")),"Caller overrode server queue routing");
        check("app_one".equals(requested.get("exchangeName")),"Caller overrode trusted business targetApp/exchange");
        // Same URL means one shared queue across APP exchanges; resource IDs still belong to APP namespaces.
        policy("plain_two","app.two","detail","none");task(1900,1,1,"plain_two","alice","phone",1,"running");
        Map<String,Object> sharedQueue=uploadUrl(1900,1,"","shared-queue","{}","","https://api.example.com/real");
        check(requested.get("queueName").equals(sharedQueue.get("queueName"))&&"app_two".equals(sharedQueue.get("exchangeName")),"Same endpoint did not share its queue across separate APP exchanges");
        policy("no_target","","detail","none");task(1901,1,1,"no_target","alice","phone",1,"running");
        denied(400,()->uploadUrl(1901,1,"","missing-app","{}","","https://api.example.com/x"));
        // Previous URL-mode pending messages used the default exchange. Never migrate them to v2.
        String v1Id=digest("delivery",10,1,"v1-pending"), v1Endpoint="api.example.com/legacy";
        String v1Hash=digest("{}","","","plain","app.one","detail","none",v1Endpoint);
        Map<String,Object> v1Route=Map.of("mode","url","exchange","","queueName","v1_api_example_com_legacy","routingKey","v1_api_example_com_legacy","endpoint",v1Endpoint);
        Map<String,Object> v1Metadata=new LinkedHashMap<>();v1Metadata.put("messageId",v1Id);v1Metadata.put("taskId",10);v1Metadata.put("sourceEndpoint",v1Endpoint);v1Metadata.put("deliveryRoute",v1Route);
        String v1Frozen=Json.write(v1Metadata);int beforeV1Routes=CollectorDelivery.routes;
        Db.execute("INSERT INTO crawler_collection_delivery(message_id,task_id,run_count,record_key,data_hash,resource_key,metadata,state,created_at) VALUES(?,?,?,?,?,?,?,'pending',?)",v1Id,10,1,"v1-pending",v1Hash,"",v1Frozen,NOW);
        Map<String,Object> v1Retry=uploadUrl(10,1,"","v1-pending","{}","","https://api.example.com/legacy?new=query");
        check("".equals(v1Retry.get("exchangeName"))&&"v1_api_example_com_legacy".equals(v1Retry.get("queueName"))&&beforeV1Routes==CollectorDelivery.routes,"Old default-exchange route silently migrated to APP exchange");
        check(!((Map<?,?>)CollectorDelivery.last.get("deliveryRoute")).containsKey("topologyVersion")&&v1Frozen.equals(Db.cell("SELECT metadata FROM crawler_collection_delivery WHERE message_id=?",v1Id)),"Legacy route metadata/version was rewritten");
        // Upgrade compatibility: confirmed legacy records have no route to recover, and never republish.
        String legacyId=digest("delivery",10,1,"legacy-confirmed");
        String legacyHash=digest("{}","","","plain","app.one","detail","none");
        Db.execute("INSERT INTO crawler_collection_delivery(message_id,task_id,run_count,record_key,data_hash,resource_key,metadata,state,created_at) VALUES(?,?,?,?,?,?,?,'confirmed',?)",legacyId,10,1,"legacy-confirmed",legacyHash,"","{\"schemaVersion\":1}",NOW);
        Map<String,Object> legacy=upload(10,1,"","legacy-confirmed","{}","");
        check(Boolean.TRUE.equals(legacy.get("duplicate"))&&"".equals(legacy.get("queueName")),"Legacy confirmed retry hash or route compatibility lost");
        denied(409,()->uploadUrl(10,1,"","legacy-confirmed","{}","","https://api.example.com/new"));
        String legacyPendingId=digest("delivery",10,1,"legacy-pending");
        Db.execute("INSERT INTO crawler_collection_delivery(message_id,task_id,run_count,record_key,data_hash,resource_key,metadata,state,created_at) VALUES(?,?,?,?,?,?,?,'pending',?)",legacyPendingId,10,1,"legacy-pending",legacyHash,"","{\"schemaVersion\":1}",NOW);
        denied(409,()->upload(10,1,"","legacy-pending","{}",""));
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_collection_delivery WHERE record_key='missing-url'"))==0,"Missing URL left a reserved delivery");
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_collection_delivery WHERE record_key='disabled-route'"))==0,"Disabled route left a reserved delivery");
        // Task deletion leaves the permanent marker; rediscovery adds sources, without a replacement task.
        Db.execute("UPDATE crawler_task SET status='success' WHERE id=?",canonical);
        TaskManager.taskDelete(canonical,"alice",false);
        check(Boolean.TRUE.equals(detail(4,1,"P","otherbiz",0,"after-delete").get("collected")),"Deleting task deleted permanent dedup marker");
        check(Db.cell("SELECT id FROM crawler_task WHERE id=?",canonical)==null,"Deleted shared task recreated");
        check(!Db.transaction,"Transaction leaked");
        // The business limit measures raw JSON UTF-8 bytes, at every task level.
        CollectorDelivery.queueMode="fixed";CollectorDelivery.fixedQueue="captured";
        int maxData=20*1024*1024;
        check(new Task().getRules().get("uploaddata").stream().filter(p->p.name.equals("data")).findFirst().orElseThrow().max==maxData,"API data rule differs from 20MiB");
        String ascii="{\"v\":\""+"x".repeat(maxData-8)+"\"}";
        check(ascii.getBytes(java.nio.charset.StandardCharsets.UTF_8).length==maxData,"ASCII fixture is not exactly 20MiB");
        check(Boolean.TRUE.equals(upload(10,1,"","limit-ascii",ascii,"").get("confirmed")),"Exactly 20MiB ASCII JSON rejected");
        int beforeOversize=Db.statements;
        denied(400,()->upload(10,1,"","limit-ascii-over",ascii+" ",""));
        check(Db.statements==beforeOversize,"Oversized ASCII reached DB or reserved a delivery");
        String unicode="{\"v\":\""+"汉".repeat((maxData-8)/3)+"\"}";
        check(unicode.getBytes(java.nio.charset.StandardCharsets.UTF_8).length==maxData,"Chinese fixture is not exactly 20MiB");
        check(Boolean.TRUE.equals(upload(11,1,"","limit-unicode",unicode,"").get("confirmed")),"Exactly 20MiB Chinese JSON rejected");
        beforeOversize=Db.statements;
        denied(400,()->upload(11,1,"","limit-unicode-over",unicode+" ",""));
        check(Db.statements==beforeOversize,"20MiB+1 UTF-8 bytes reached DB");
        check("login".equals(AuthManager.effective("Task.UploadData").get("access")),"Upload is not login-only");
        // HTTP and WS share the exact same atomic dependency-aware claim.
        task(2000,0,0,"detailbiz","alice","phone",1,"running");
        Db.execute("INSERT INTO crawler_task_executor(task_id,username) VALUES(2000,'worker')");
        Map<String,Object> delayed=CollectionStore.createDetail("worker","worker-token","phone",2000,1,"WAIT","detailbiz",0,"word","{\"_wait_task_id\":999,\"_wait_run_count\":999}","");
        long delayedId=n(delayed.get("taskId"));
        Map<String,Object> delayedParams=Json.readMap((String)Db.cell("SELECT params FROM crawler_task WHERE id=?",delayedId));
        check(n(delayedParams.get("_wait_task_id"))==2000&&n(delayedParams.get("_wait_run_count"))==1,"Caller overrode server dependency");
        var claim=TaskManager.class.getDeclaredMethod("claimTask",long.class,String.class,int.class);claim.setAccessible(true);
        Db.execute("INSERT INTO crawler_business_device(business_id,device_id) SELECT b.id,d.id FROM crawler_business b,crawler_device d WHERE b.code='detailbiz' AND d.name='phone'");
        Db.execute("UPDATE crawler_task SET status='success' WHERE device_name='phone' AND status='running' AND id<>2000");
        for(String state:List.of("running","pending","fail")){
            Db.execute("UPDATE crawler_task SET status=? WHERE id=2000",state);
            check(Boolean.FALSE.equals(TaskManager.pullTask("worker",delayedId,"phone").get("claimed")),"HTTP child ran before producer success: "+state);
            check(Boolean.FALSE.equals(claim.invoke(null,delayedId,"phone",0)),"WS child ran before producer success: "+state);
        }
        Db.execute("UPDATE crawler_task SET status='success',run_count=0 WHERE id=2000");
        check(Boolean.FALSE.equals(claim.invoke(null,delayedId,"phone",0)),"Old successful run released new child");
        Db.execute("UPDATE crawler_task SET run_count=1,enabled=0 WHERE id=2000");
        check(Boolean.FALSE.equals(claim.invoke(null,delayedId,"phone",0)),"Disabled producer released child");
        Db.execute("UPDATE crawler_task SET enabled=1 WHERE id=2000");
        check(Boolean.TRUE.equals(TaskManager.pullTask("worker",delayedId,"phone").get("claimed")),"Successful root did not release level1");
        check(Boolean.FALSE.equals(claim.invoke(null,delayedId,"second-phone",0)),"Concurrent device claimed same detail");
        // Legacy explicit root -> first-level group -> second-level remains supported.
        running(2000,2);task(2010,2000,1,"detailbiz","alice","phone",1,"success");
        Map<String,Object> legacyNew=detail(2000,2,"OLD-ROUTE","detailbiz",2010,"word");
        check(n(legacyNew.get("level"))==2&&n(legacyNew.get("parentTaskId"))==2010,"Explicit legacy parent no longer creates level2");
        // Actual creation above both former caps, in the independent SQLite fixture.
        Db.execute("WITH RECURSIVE seq(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM seq WHERE x<10001) INSERT INTO crawler_task(id,name,biz_code,level,parent_id,params,submitter) SELECT 20000+x,'bulk','detailbiz',1,CASE WHEN x<=501 THEN 2000 ELSE 0 END,'{}','alice' FROM seq");
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_task"))>10000,"Total-count fixture below former cap");
        check(TaskManager.engineFacts().containsKey("spawnMaxPerParent")&&TaskManager.engineFacts().get("spawnMaxPerParent")==null&&TaskManager.engineFacts().get("taskMaxTotal")==null,"Protocol facts still advertise task caps");
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_task WHERE parent_id=2000"))>500,"Child-count fixture below former cap");
        Map<String,Object> unlimited=detail(2000,2,"OVER-OLD-CAPS","detailbiz",0,"word");
        check(Boolean.TRUE.equals(unlimited.get("created")),"CreateDetail retained quantity cap");
        long afterDetail=n(Db.cell("SELECT COUNT(*) FROM crawler_task WHERE parent_id=2000"));
        Map<String,Object> unlimitedSpawn=TaskManager.spawnChild("worker","phone",2000,"more","detailbiz",Map.of(),0,2);
        check(n(unlimitedSpawn.get("taskId"))>0,"HTTP/WS spawn retained quantity cap");
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_task WHERE parent_id=2000"))==afterDetail+1,"Spawn did not persist child above caps");
        denied(409,()->TaskManager.spawnChild("worker","phone",2000,"old-round","detailbiz",Map.of(),0,1));
        denied(403,()->TaskManager.spawnChild("bob","phone",2000,"unauthorized","detailbiz",Map.of(),0,2));
        System.out.println("Collection builtins checks passed: "+checks+"; production APIs/TaskManager/AuthManager + real bound SQLite SQL + fake MQ; no live DB/network");
    }
}
'''


def main():
    backend = Path(__file__).resolve().parents[1]
    javac, java = shutil.which("javac"), shutil.which("java")
    if not javac or not java:
        raise SystemExit("JDK17 javac/java must be available")
    with tempfile.TemporaryDirectory(prefix="collection-builtins-") as folder:
        work = Path(folder)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "api").mkdir()
        for relative, source in {"framework/Db.java": DB_FIXTURE, "api/CollectorDelivery.java": DELIVERY_FIXTURE,
                                 "api/CollectorSettings.java": SETTINGS_FIXTURE, "api/CollectionTest.java": TEST_SOURCE}.items():
            (fixture / relative).write_text(source, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run([javac, "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], cwd=backend, check=True)
        subprocess.run([javac, "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str, fixture.rglob("*.java"))], check=True)
        subprocess.run([java, "-Dfile.encoding=UTF-8", f"-Dfixture.python={sys.executable}", f"-Dfixture.script={Path(__file__).resolve()}",
                        "-cp", os.pathsep.join((str(fixture), str(production))), "api.CollectionTest"], check=True)


if __name__ == "__main__":
    serve() if "--serve" in sys.argv else main()
