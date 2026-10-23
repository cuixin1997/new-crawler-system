"""Execute production request-counter interceptor/outbox against local JVM seams; no device."""
from pathlib import Path
import os,subprocess,tempfile

STUBS={
'android/content/ContentValues.java':'''package android.content;public class ContentValues {public final java.util.Map<String,Object> values=new java.util.HashMap<>();public void put(String k,String v){values.put(k,v);}public void put(String k,Long v){values.put(k,v);}}''',
'android/database/Cursor.java':'''package android.database;public final class Cursor implements AutoCloseable {final java.util.List<Object[]> rows;int index=-1;public Cursor(java.util.List<Object[]> rows){this.rows=rows;}public boolean moveToFirst(){index=0;return !rows.isEmpty();}public String getString(int n){return rows.get(index)[n].toString();}public long getLong(int n){return Long.parseLong(getString(n));}public void close(){}}''',
'android/database/sqlite/SQLiteDatabase.java':'''package android.database.sqlite;
import android.content.ContentValues;import android.database.Cursor;import java.util.*;import java.io.File;
public final class SQLiteDatabase {public static final int CONFLICT_REPLACE=5;static final Map<String,SQLiteDatabase> DBS=new HashMap<>();
final Map<String,Map<String,Object>> events=new LinkedHashMap<>(),losses=new LinkedHashMap<>();final Map<String,String> settings=new HashMap<>();
public static SQLiteDatabase openOrCreateDatabase(File f,Object factory){return DBS.computeIfAbsent(f.toString(),k->new SQLiteDatabase());}
public void enableWriteAheadLogging(){}public void execSQL(String sql){}public void beginTransaction(){}public void setTransactionSuccessful(){}public void endTransaction(){}
public long insertWithOnConflict(String table,String hack,ContentValues values,int mode){if(table.equals("losses"))losses.put(values.values.get("id").toString(),new HashMap<>(values.values));else settings.put(values.values.get("name").toString(),values.values.get("value").toString());return 1;}
public long insertOrThrow(String table,String hack,ContentValues values){events.put(values.values.get("id").toString(),new HashMap<>(values.values));return 1;}
public int delete(String table,String where,String[] args){return (table.equals("losses")?losses:events).remove(args[0])==null?0:1;}
public Cursor rawQuery(String sql,String[] args){List<Object[]> out=new ArrayList<>();
 if(sql.startsWith("SELECT value")){if(settings.containsKey(args[0]))out.add(new Object[]{settings.get(args[0])});}
 else if(sql.startsWith("SELECT COUNT"))out.add(new Object[]{sql.contains("FROM losses")?losses.size():events.size()});
 else if(sql.startsWith("SELECT id,dropped,at")){for(Map<String,Object> e:losses.values())if(e.get("binding").equals(args[0])&&e.get("day").equals(args[1])&&e.get("zone").equals(args[2])){out.add(new Object[]{e.get("id"),e.get("dropped"),e.get("at")});break;}}
 else if(sql.startsWith("SELECT id,binding,zone,at")){if(!losses.isEmpty()){Map<String,Object> e=losses.values().iterator().next();out.add(new Object[]{e.get("id"),e.get("binding"),e.get("zone"),e.get("at")});}}
 else if(sql.startsWith("SELECT id,binding,at")){if(!events.isEmpty()){Map<String,Object> e=events.values().iterator().next();out.add(new Object[]{e.get("id"),e.get("binding"),e.get("at")});}}
 else throw new AssertionError(sql);return new Cursor(out);}}
''',
'okhttp3/Interceptor.java':'''package okhttp3;public interface Interceptor {Object intercept(Chain chain)throws Exception;interface Chain {Request request();Object proceed(Request request)throws Exception;}}''',
'okhttp3/Request.java':'''package okhttp3;public final class Request {private final Object address;public boolean unreadable;public Request(){this("https://api.example.test/selected");}public Request(Object address){this.address=address;}public Object url(){if(unreadable)throw new IllegalStateException("URL unavailable");return address;}}''',
'com/crawler/executor/hook/HookTransport.java':'''package com.crawler.executor.hook;
final class HookTransport {static boolean accept=false;static final java.util.List<String> payloads=new java.util.ArrayList<>();static byte[] postCounter(byte[] bytes){payloads.add(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));return (accept?"{\\\"accepted\\\":true}":"{\\\"accepted\\\":false}").getBytes(java.nio.charset.StandardCharsets.UTF_8);}}''',
'com/crawler/executor/hook/RequestCounterRegression.java':'''package com.crawler.executor.hook;
import org.json.JSONObject;import java.io.File;import okhttp3.*;
public final class RequestCounterRegression {
static void check(boolean value,String text){if(!value)throw new AssertionError(text);}
static final class Chain implements Interceptor.Chain {boolean fail;int calls;public Request request(){return new Request();}public Object proceed(Request r)throws Exception{calls++;check(!HookTransport.payloads.isEmpty(),"count didn't precede proceed");if(fail)throw new java.io.IOException("original failure");return "response";}}
public static void main(String[] args)throws Exception {
HostIdentity host=new HostIdentity.Resolver("com.example.target").onPackageLoaded(true,"com.example.target","com.example.target");
String a="aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",b="bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
HookRules rules=new HookRules();rules.apply(new JSONObject().put("version","a".repeat(64)).put("rules",new org.json.JSONArray().put(new JSONObject().put("host","api.example.test").put("path","/selected").put("maxBodyBytes",1024))));
RequestCounter first=new RequestCounter(args[0],host,rules);first.configure(new JSONObject().put("enabled",true).put("binding",a));
Interceptor interceptor=(Interceptor)first.interceptor(RequestCounterRegression.class.getClassLoader());check(RequestCounter.owns(interceptor),"ownership detection");
Chain chain=new Chain();check("response".equals(interceptor.intercept(chain)),"response changed");
JSONObject event=new JSONObject(HookTransport.payloads.get(0));check(event.getString("type").equals("request_count")&&event.getString("binding").equals(a)&&!event.has("request")&&!event.has("url"),"metadata leaked URL/body or binding lost");
JSONObject state=new JSONObject();first.addStatus(state);check(state.getLong("counterPending")==1&&state.getBoolean("counterReady"),"unacknowledged event not queued");
String id=event.getString("id");first.flush();check(new JSONObject(HookTransport.payloads.get(1)).getString("id").equals(id),"retry changed id");
first.loss();first.loss();JSONObject lost=new JSONObject();first.addStatus(lost);check(lost.getLong("counterDropped")==1,"same-day unknown exchanges not grouped");
RequestCounter restored=new RequestCounter(args[0],host,rules);restored.configure(new JSONObject().put("enabled",true).put("binding",b));
HookTransport.accept=true;int replay=HookTransport.payloads.size();restored.flush();JSONObject lostEvent=new JSONObject(HookTransport.payloads.get(replay));check(lostEvent.getString("type").equals("request_loss")&&lostEvent.getString("binding").equals(a)&&lostEvent.getLong("ts")>0,"loss occurrence or original binding lost");check(new JSONObject(HookTransport.payloads.get(HookTransport.payloads.size()-1)).getString("binding").equals(a),"old outbox charged new account");
JSONObject drained=new JSONObject();restored.addStatus(drained);check(drained.getLong("counterPending")==0,"ack didn't drain");
check(drained.getLong("counterDropped")==0,"acknowledged loss didn't drain");chain.fail=false;interceptor.intercept(chain);check(new JSONObject(HookTransport.payloads.get(HookTransport.payloads.size()-1)).getString("binding").equals(b),"sleeping process used obsolete account binding");
Interceptor next=(Interceptor)restored.interceptor(RequestCounterRegression.class.getClassLoader());chain.fail=true;
try{next.intercept(chain);throw new AssertionError("host exception swallowed");}catch(java.io.IOException expected){}
check(new JSONObject(HookTransport.payloads.get(HookTransport.payloads.size()-1)).getString("binding").equals(b),"new request didn't use new binding");
int before=HookTransport.payloads.size();restored.configure(new JSONObject().put("enabled",false).put("binding",b));chain.fail=false;next.intercept(chain);check(HookTransport.payloads.size()==before,"disabled counter sent event");
interceptor.intercept(chain);check(HookTransport.payloads.size()==before,"sleeping process ignored persisted disable");
System.out.println("PASS: production Xposed selected-scope dispatch-before-response counting, metadata-only outbox, stable replay IDs, dated loss reporting, shared-process binding refresh, restart/account binding, acknowledgement, disable and host exception preservation");}}
'''
}

def main():
    tests=Path(__file__).resolve().parent
    cache=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
    json=str(sorted((cache/'org.json/json').glob('*/*/json-*.jar'))[-1])
    production=tests.parent/'src/main/java/com/crawler/executor/hook'
    with tempfile.TemporaryDirectory(prefix='request-counter-') as temporary:
        root=Path(temporary)
        for name,content in STUBS.items():
            file=root/name;file.parent.mkdir(parents=True,exist_ok=True);file.write_text(content,encoding='utf-8')
        classes=root/'classes';data=root/'host-data';data.mkdir()
        sources=[*root.rglob('*.java'),production/'HostIdentity.java',production/'HookRules.java',production/'RequestCounter.java',tests/'RequestCounterScopeRegression.java',tests/'stubs/android/system/Os.java']
        subprocess.run(['javac','-encoding','UTF-8','-cp',json,'-d',str(classes),*map(str,sources)],check=True,timeout=45)
        subprocess.run(['java','-cp',os.pathsep.join([str(classes),json]),'com.crawler.executor.hook.RequestCounterRegression',str(data)],check=True,timeout=20)
        subprocess.run(['java','-cp',os.pathsep.join([str(classes),json]),'com.crawler.executor.hook.RequestCounterScopeRegression',str(data/'scope')],check=True,timeout=20)

if __name__=='__main__':main()
