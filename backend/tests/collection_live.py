"""Isolated real-MySQL collection checks + controlled AMQP peer, never a business crawl.

Reads local db.json in memory. An exact copy of production Db adds only SQL table
namespace rewriting, so every auth_/crawler_ table has a random cv_<hex>_ prefix.
Statements, bindings, transactions, MySQL protocol, schema and collection code
otherwise run unchanged. Finally drops only tables within that exact namespace.
No production account, table or running task is changed.
"""
from pathlib import Path
import json
import os
import subprocess
import tempfile
import uuid
from collector_delivery import Peer

ROOT = Path(__file__).resolve().parents[1]

SOURCE = r'''
package api;
import framework.*;
import java.util.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
public class CollectionLive {
 static int checks;
 static void ok(boolean v,String message){checks++;if(!v)throw new AssertionError(message);}
 static long n(Object v){return v instanceof Number x?x.longValue():0;}
 static void reject(Runnable r){checks++;try{r.run();}catch(ApiException e){return;}throw new AssertionError("expected rejection");}
 static void namespace(String mode){
  String prefix=System.getenv("COLLECTION_TEST_PREFIX");
  if(prefix==null || !prefix.matches("cv_[a-f0-9]{12}_"))throw new IllegalArgumentException();
  List<Map<String,Object>> tables=Db.query("SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name LIKE ?",prefix+"%");
  if(mode.equals("preflight")){if(!tables.isEmpty())throw new IllegalStateException("test namespace already exists");return;}
  Db.execute("SET FOREIGN_KEY_CHECKS=0");
  for(Map<String,Object> row:tables){String name=String.valueOf(row.values().iterator().next());if(!name.startsWith(prefix)||!name.matches("[a-z0-9_]+"))throw new IllegalArgumentException();Db.execute("DROP TABLE "+name);}
  Db.execute("SET FOREIGN_KEY_CHECKS=1");
 }
 static void broker(int port){
  Map<String,Object> r=new LinkedHashMap<>();r.put("enabled",true);r.put("host","127.0.0.1");r.put("port",port);r.put("username","fixture");r.put("password","test-only");r.put("exchange","events");r.put("routingKey","captured");r.put("queueMode","fixed");r.put("queuePrefix","");r.put("timeoutSeconds",2);
  CollectorSettings.save(Json.write(Map.of("rabbit",r)));
 }
 static long task(String biz,int level,long parent){return TaskManager.taskSubmit("admin",true,"isolated-check",biz,level,parent,"{}",0,600);}
 static void running(long id,int round){Db.execute("UPDATE crawler_task SET status='running',device_name=?,run_count=?,last_run_at=? WHERE id=?","fixture",round,System.currentTimeMillis()/1000,id);}
 @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception{
  if(args[0].equals("preflight")||args[0].equals("cleanup")){namespace(args[0]);System.out.println("DB_"+args[0].toUpperCase()+"_OK");return;}
  AuthManager.load();var method=TaskManager.class.getDeclaredMethod("ensureTables");method.setAccessible(true);method.invoke(null);CollectionStore.ensure();
  String token=AuthManager.login("admin","admin123").token;
  for(String code:List.of("one","two","raw"))CollectionStore.saveBusiness("admin",token,0,code,"isolated","","{}",true,"com.fixture.target","post",code.equals("raw")?"none":"resource");
  CollectionStore.saveBusiness("admin",token,0,"otherapp","isolated","","{}",true,"com.fixture.other","post","none");
  Db.execute("INSERT INTO crawler_device (name,username,enabled) VALUES (?, ?, 1)","fixture","admin");
  long root1=task("one",0,0),root2=task("two",0,0),raw=task("raw",0,0);running(root1,1);running(root2,1);running(raw,1);
  broker(Integer.parseInt(args[1]));
  Map<String,Object> first=CollectionStore.upload("admin",token,"fixture",root1,1,"post-A","a","{\"title\":\"测试\"}","词A");ok(Boolean.TRUE.equals(first.get("confirmed")),"root upload must confirm");
  Map<String,Object> same=CollectionStore.upload("admin",token,"fixture",root1,1,"post-A","a","{\"title\":\"测试\"}","词A");ok(Boolean.TRUE.equals(same.get("duplicate")),"same delivery retry");
  Map<String,Object> cross=CollectionStore.upload("admin",token,"fixture",root2,1,"post-A","b","{\"title\":\"another\"}","词B");ok(Boolean.TRUE.equals(cross.get("skipped")),"cross business root must reuse");
  ok(n(Db.cell("SELECT COUNT(*) FROM crawler_collection_resource WHERE collected=1"))==1,"single success marker");
  ok(n(Db.cell("SELECT COUNT(*) FROM crawler_collection_source"))==2,"two sources");
  reject(()->CollectionStore.upload("admin",token,"fixture",root1,2,"post-A","bad","{}",""));
  reject(()->CollectionStore.upload("admin",token,"other",root1,1,"post-A","bad","{}",""));
  reject(()->CollectionStore.upload("admin",token,"fixture",root1,1,"post-A","a","{}","词A"));
  reject(()->CollectionStore.upload("admin",token,"fixture",root1,1,"post-A","a","{\"title\":\"测试\"}","changed"));
  Map<String,Object> policy=CollectionStore.runtimeConfig("admin",token,root1);ok("com.fixture.target".equals(policy.get("targetApp")),"runtime policy");
  Map<String,Object> sources=CollectionStore.sources("admin",token,root1,0,1);ok(((List<?>)sources.get("items")).size()==1,"sources SQL paging");
  Map<String,Object> query=CollectionStore.queryByBiz("admin",token,"two",-1,"",0,100);ok(((List<?>)query.get("items")).size()>=2,"query source business SQL");
  long parent1=task("one",1,root1),parent2=task("two",1,root2);running(parent1,1);running(parent2,1);
  Map<String,Object> d1=CollectionStore.createDetail("admin",token,"fixture",parent1,1,"post-B","one",0,"词A","{}","");
  Map<String,Object> d2=CollectionStore.createDetail("admin",token,"fixture",parent2,1,"post-B","two",0,"词B","{}","");
  ok(Boolean.TRUE.equals(d1.get("created")),"first detail creates");ok(!Boolean.TRUE.equals(d2.get("created")),"second detail shares");ok(n(d1.get("taskId"))==n(d2.get("taskId")),"global shared task");
  reject(()->CollectionStore.createDetail("admin",token,"fixture",root1,1,"post-C","one",parent2,"","{}",""));
  Map<String,Object> fromRoot=CollectionStore.createDetail("admin",token,"fixture",root1,1,"post-C","one",parent1,"","{}","");ok(Boolean.TRUE.equals(fromRoot.get("created")),"root may create under its own first-level child");
  Map<String,Object> direct=CollectionStore.createDetail("admin",token,"fixture",root1,1,"post-D","one",0,"词A","{}","");
  long directId=n(direct.get("taskId"));ok(n(direct.get("level"))==1&&n(direct.get("parentTaskId"))==root1,"root directly creates level1");
  for(String state:List.of("running","fail","pending")){
   Db.execute("UPDATE crawler_task SET status=? WHERE id=?",state,root1);
   ok(!Boolean.TRUE.equals(TaskManager.pullTask("admin",directId,"fixture").get("claimed")),"premature detail claim: "+state);
  }
  Db.execute("UPDATE crawler_task SET status='success' WHERE id=?",root1);
  ok(Boolean.TRUE.equals(TaskManager.pullTask("admin",directId,"fixture").get("claimed")),"successful root releases detail");
  ok(!Boolean.TRUE.equals(TaskManager.pullTask("admin",directId,"fixture").get("claimed")),"detail claimed twice");
  Map<String,Object> crossDirect=CollectionStore.createDetail("admin",token,"fixture",root2,1,"post-D","two",0,"词B","{}","");
  ok(n(crossDirect.get("taskId"))==directId&&!Boolean.TRUE.equals(crossDirect.get("created")),"level1 cross-word source dedupe");
  running(root1,1);
  broker(Integer.parseInt(args[2]));Map<String,Object> rawFirst=CollectionStore.upload("admin",token,"fixture",raw,1,"","raw-1","{}","");ok(Boolean.TRUE.equals(rawFirst.get("confirmed")),"no dedupe accepts missing id");
  broker(Integer.parseInt(args[3]));Map<String,Object> rawNext=CollectionStore.upload("admin",token,"fixture",raw,1,"","raw-2","{}","");ok(Boolean.TRUE.equals(rawNext.get("confirmed")),"no dedupe keeps distinct records");
  synchronized(AuthManager.class){synchronized(Db.class){CollectionStore.allowReplay(root1);}}running(root1,2);
  broker(Integer.parseInt(args[4]));Map<String,Object> refresh=CollectionStore.upload("admin",token,"fixture",root1,2,"post-A","refresh","{\"title\":\"updated\"}","词A");ok(Boolean.TRUE.equals(refresh.get("confirmed")),"explicit rerun may update");
  ok(n(Db.cell("SELECT COUNT(*) FROM crawler_collection_resource WHERE collected=1"))==1,"refresh keeps permanent marker");
  broker(Integer.parseInt(args[5]));Map<String,Object> auto=CollectorSettings.object(CollectorSettings.snapshot().get("rabbit"));auto.put("queueMode","url");auto.put("queuePrefix","prod");CollectorSettings.save(Json.write(Map.of("rabbit",auto)));
  Map<String,Object> routed=CollectionStore.upload("admin",token,"fixture",raw,1,"","url-record","{\"title\":\"url\"}","","https://API.EXAMPLE.com:443/v1/detail?token=PRIVATE_QUERY#PRIVATE_FRAGMENT");
  ok(Boolean.TRUE.equals(routed.get("confirmed"))&&"prod_api_example_com_v1_detail".equals(routed.get("queueName")),"URL-derived queue must confirm and return name");
  ok("com_fixture_target".equals(routed.get("exchangeName")),"APP package determines direct exchange");
  String metadata=String.valueOf(Db.cell("SELECT metadata FROM crawler_collection_delivery WHERE message_id=?",routed.get("messageId")));
  ok(metadata.contains("api.example.com/v1/detail")&&!metadata.contains("PRIVATE_")&&!metadata.contains("test-only"),"only credential-free canonical endpoint may persist");
  auto.put("queueMode","fixed");auto.put("queuePrefix","changed");auto.put("routingKey","other-fixed");CollectorSettings.save(Json.write(Map.of("rabbit",auto)));
  Map<String,Object> sameRoute=CollectionStore.upload("admin",token,"fixture",raw,1,"","url-record","{\"title\":\"url\"}","","https://api.example.com/v1/detail?new=QUERY");
  ok(Boolean.TRUE.equals(sameRoute.get("duplicate"))&&routed.get("queueName").equals(sameRoute.get("queueName")),"confirmed duplicate must retain frozen queue after config changes");
  ok("com_fixture_target".equals(sameRoute.get("exchangeName")),"confirmed duplicate must return frozen APP exchange");
  reject(()->CollectionStore.upload("admin",token,"fixture",raw,1,"","url-record","{\"title\":\"url\"}","","https://api.example.com/v2/detail"));
  long otherApp=task("otherapp",0,0);running(otherApp,1);broker(Integer.parseInt(args[6]));
  Map<String,Object> sharedAuto=CollectorSettings.object(CollectorSettings.snapshot().get("rabbit"));sharedAuto.put("queueMode","url");sharedAuto.put("queuePrefix","prod");CollectorSettings.save(Json.write(Map.of("rabbit",sharedAuto)));
  Map<String,Object> sharedQueue=CollectionStore.upload("admin",token,"fixture",otherApp,1,"","shared-url","{}","","https://api.example.com/v1/detail");
  ok(Boolean.TRUE.equals(sharedQueue.get("confirmed"))&&routed.get("queueName").equals(sharedQueue.get("queueName")),"same URL shares one queue across APPs");
  ok("com_fixture_other".equals(sharedQueue.get("exchangeName")),"second APP uses its own exchange");
  AuthManager.logout(token);reject(()->CollectionStore.runtimeConfig("admin",token,root1));
  System.out.println("LIVE_CHECKS_OK "+checks);
 }
}
'''


def run(args, cwd, cp, env, timeout=35):
    r = subprocess.run(['java', '-Dfile.encoding=UTF-8', '-cp', cp, 'api.CollectionLive', *args], cwd=cwd, env=env, capture_output=True, text=True, encoding='utf-8', timeout=timeout)
    if r.returncode:
        # No config values are printed. Backend SQL failures do not include bound parameters.
        raise RuntimeError((r.stdout + r.stderr)[-6000:])
    return r.stdout.strip()


def main():
    prefix = 'cv_' + uuid.uuid4().hex[:12] + '_'
    env = {**os.environ, 'COLLECTION_TEST_PREFIX': prefix}
    production_config = ROOT / 'data/db.json'
    config = json.loads(production_config.read_text(encoding='utf-8'))
    with tempfile.TemporaryDirectory(prefix='collection-live-') as tmp:
        folder = Path(tmp)
        (folder / 'data').mkdir()
        source = folder / 'CollectionLive.java'
        source.write_text(SOURCE, encoding='utf-8')
        db_source = (ROOT / 'framework/Db.java').read_text(encoding='utf-8')
        needle = 'public static synchronized MySql.Result run(String sql, Object... params) {'
        assert needle in db_source
        db_source = db_source.replace(needle, needle + r'''
        String prefix = System.getenv("COLLECTION_TEST_PREFIX");
        if (prefix == null || !prefix.matches("cv_[a-f0-9]{12}_")) throw new IllegalStateException("test prefix invalid");
        sql = sql.replaceAll("\\b(crawler_|auth_)", prefix + "$1");
''')
        shadow = folder / 'Db.java'
        shadow.write_text(db_source, encoding='utf-8')
        (folder / 'data/db.json').write_text(json.dumps(config), encoding='utf-8')
        cp = os.pathsep.join([str(folder), str(ROOT / 'out')])
        build = subprocess.run(['javac', '-encoding', 'UTF-8', '-cp', str(ROOT / 'out'), '-d', str(folder), str(shadow), str(source)], capture_output=True)
        if build.returncode:
            raise RuntimeError(build.stderr.decode('utf-8', errors='replace'))
        isolated = False
        peers = []
        try:
            print(run(['preflight'], folder, cp, env))
            isolated = True
            peers = [Peer('ack', expected_id=None, accept_timeout=30) for _ in range(4)]
            peers.append(Peer('ack', expected_id=None, accept_timeout=30, queue_name='prod_api_example_com_v1_detail', exchange_name='com_fixture_target'))
            peers.append(Peer('ack', expected_id=None, accept_timeout=30, queue_name='prod_api_example_com_v1_detail', exchange_name='com_fixture_other'))
            # Each later publisher starts after metadata SQL assertions. Allow peers to wait.
            for p in peers:
                p.server.settimeout(25)
            try:
                print(run(['test', *[str(p.port) for p in peers]], folder, cp, env))
            except Exception:
                print('Controlled peer states:', [(len(p.body), type(p.error).__name__ if p.error else '') for p in peers])
                raise
            for p in peers:
                p.finish()
                envelope = json.loads(p.body)
                assert len(envelope['messageId']) == 64
                assert envelope['level'] == 0
            assert all(p.declared for p in peers[-2:])
            auto_envelope = json.loads(peers[-2].body)
            assert auto_envelope['sourceEndpoint'] == 'api.example.com/v1/detail'
            assert auto_envelope['deliveryRoute']['queueName'] == 'prod_api_example_com_v1_detail'
            assert auto_envelope['deliveryRoute']['exchange'] == 'com_fixture_target'
            shared_envelope = json.loads(peers[-1].body)
            assert shared_envelope['deliveryRoute']['exchange'] == 'com_fixture_other'
            assert shared_envelope['deliveryRoute']['queueName'] == auto_envelope['deliveryRoute']['queueName']
        finally:
            if isolated:
                print(run(['cleanup'], folder, cp, env))


if __name__ == '__main__':
    main()
