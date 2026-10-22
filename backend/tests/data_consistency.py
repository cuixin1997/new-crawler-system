"""Collection source and script repository regressions using isolated in-memory SQLite.

Production Db is never loaded. No service, production configuration, broker or device
is accessed. Run: python -B -X utf8 backend/tests/data_consistency.py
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
import java.util.*;
import java.lang.reflect.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class DataConsistencyTest {
    static int checks;
    static long n(Object value) { return value == null ? 0 : ((Number)value).longValue(); }
    static void check(boolean ok, String label) { checks++; if (!ok) throw new AssertionError(label); }
    static void denied(Runnable action) {
        try { action.run(); throw new AssertionError("expected synthetic failure"); }
        catch (ApiException expected) { check(expected.ret == 500, "wrong failure: " + expected.getMessage()); }
    }
    static Map<String,Object> task(long id) { return Db.query("SELECT * FROM crawler_task WHERE id=?", id).get(0); }
    static void insertTask(long id, int run) {
        Db.execute("INSERT INTO crawler_task(id,name,biz_code,submitter,status,device_name,run_count,last_run_at) VALUES(?,?,?,?,?,?,?,?)",
                id, "fixture-"+id, "plain", "alice", "running", "phone", run, System.currentTimeMillis()/1000);
    }
    static Map<String,Object> detail(long source, int run, String resource) {
        return CollectionStore.createDetail("worker", "worker-token", "phone", source, run, resource, "details", 0, "word", "{}", "");
    }
    static void report(long id, int run, String state) { TaskManager.reportTask("phone", "worker", id, state, "fixture", run); }
    static String scriptSnapshot() {
        List<Object> rows = new ArrayList<>();
        for (String table : List.of("crawler_script", "crawler_script_version", "crawler_script_version_meta", "crawler_script_file", "crawler_script_draft"))
            rows.add(Db.query("SELECT * FROM " + table + " ORDER BY 1"));
        return Json.write(rows);
    }
    static long publish(long id) {
        String files = Json.write(List.of(Map.of("path", "app.py", "content", "TaskClass = object")));
        return ScriptManager.scriptSave("admin", id, null, null, null, null, null, null, null, null, files);
    }
    static long saveDraft(long draftId, long scriptId) {
        String files = Json.write(List.of(Map.of("path", "app.py", "content", "TaskClass = object")));
        return ScriptManager.draftSave("admin", draftId, scriptId, 1, "script-"+scriptId, "plain", "app.py", "", "updated draft", files, null);
    }
    static void seedScript(long id, int count) {
        Db.execute("INSERT INTO crawler_script VALUES(?,?,'plain','python','app.py','',?,1,'',1,1)", id, "script-"+id, count);
        for (int v=1; v<=count; v++) {
            long versionId = id*100+v;
            Db.execute("INSERT INTO crawler_script_version VALUES(?,?,?,1,18,'fixture-sha','','admin',1)", versionId, id, v);
            Db.execute("INSERT INTO crawler_script_version_meta VALUES(?,'python','app.py','')", versionId);
            Db.execute("INSERT INTO crawler_script_file VALUES(?,?,'app.py','TaskClass = object','fixture-sha',18)", versionId, versionId);
        }
        Db.execute("INSERT INTO crawler_script_draft(id,script_id,base_version,name,biz_code,entry,capabilities,descr,files_json,updated_by,updated_at)"
                + " VALUES(?,?,? ,?,'plain','app.py','','fixture','[]','admin',1)", id, id, count, "script-"+id);
    }
    static final class Call {
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch started = new CountDownLatch(1), done = new CountDownLatch(1);
        final Thread thread;
        Call(String name, Runnable action) {
            thread = new Thread(() -> { started.countDown(); try { action.run(); } catch(Throwable e) { error.set(e); } finally { done.countDown(); } }, name);
            thread.setDaemon(true);
        }
        void start() throws Exception { thread.start(); check(started.await(5, TimeUnit.SECONDS), "thread not started"); }
        void finish() throws Exception {
            check(done.await(5, TimeUnit.SECONDS), "thread did not finish");
            if(error.get()!=null) throw new AssertionError("concurrent call failed", error.get());
        }
    }
    static void pauseAfter(String thread, String sql) {
        Db.auditThread=thread; Db.auditSql=sql; Db.auditRead=new CountDownLatch(1); Db.auditGo=new CountDownLatch(1);
    }
    @SuppressWarnings("unchecked") public static void main(String[] args) throws Exception {
        check("isolated-fixture".equals(Db.info().get("database")), "wrong database identity");
        check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"), "production Db loaded");
        Field uf=AuthManager.class.getDeclaredField("users"); uf.setAccessible(true); var users=(List<AuthManager.User>)uf.get(null);
        Field sf=AuthManager.class.getDeclaredField("sessions"); sf.setAccessible(true); var sessions=(Map<String,AuthManager.Session>)sf.get(null);
        for(String name: List.of("alice","worker","admin")) {
            var u=new AuthManager.User(); u.username=name; u.group=name.equals("admin")?"admin":"worker"; users.add(u);
            var s=new AuthManager.Session(); s.username=name; s.token=name+"-token"; s.expireAt=System.currentTimeMillis()/1000+3600; sessions.put(s.token,s);
        }
        CollectionStore.ensure();
        Db.execute("INSERT INTO crawler_business(code,name) VALUES('plain','Plain'),('details','Details')");
        Db.execute("INSERT INTO crawler_collection_policy(biz_code,target_app,resource_type,dedupe_mode,updated_at) VALUES('details','app.one','post','resource',1)");
        Db.execute("INSERT INTO crawler_device(name,username) VALUES('phone','worker')");
        Db.execute("INSERT INTO crawler_business_device(business_id,device_id) SELECT b.id,d.id FROM crawler_business b,crawler_device d");
        insertTask(20,1); long shared=n(detail(20,1,"shared").get("taskId")); report(20,1,"fail");
        insertTask(100,1); detail(100,1,"shared"); report(100,1,"success");
        var ready=TaskManager.class.getDeclaredMethod("dependencyReady",Map.class); ready.setAccessible(true);
        check(Boolean.TRUE.equals(ready.invoke(null,task(shared))), "successful alternate source did not release detail");
        Db.execute("UPDATE crawler_task SET status='running',run_count=2,last_run_at=? WHERE id=100",System.currentTimeMillis()/1000);
        detail(100,2,"shared"); detail(100,2,"shared");
        long fresh=n(detail(100,2,"fresh").get("taskId")); report(100,2,"fail");
        check(Boolean.TRUE.equals(ready.invoke(null,task(shared))), "rediscovery erased satisfied source dependency");
        check(!Boolean.TRUE.equals(ready.invoke(null,task(fresh))), "success before first discovery released a new resource");
        check(n(Db.cell("SELECT source_run_count FROM crawler_collection_source WHERE source_task_id=100 AND detail_task_id=?", shared))==1, "first discovery round was overwritten");
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_collection_source WHERE detail_task_id=?", shared))==2, "rediscovery duplicated source relation");
        var sync=TaskManager.deviceSync("worker","phone",0,0);
        check(((List<?>)sync.get("taskIds")).stream().anyMatch(x->n(x)==shared), "batched dependency discovery lost satisfied source");
        check(((List<?>)sync.get("taskIds")).stream().noneMatch(x->n(x)==fresh), "batched dependency discovery released failed source");
        Db.execute("UPDATE crawler_task SET enabled=0 WHERE id=100");
        check(!Boolean.TRUE.equals(ready.invoke(null,task(shared))), "disabled successful source should remain gated");

        Db.execute("CREATE TABLE crawler_script(id INTEGER PRIMARY KEY,name TEXT,biz_code TEXT,language TEXT,entry TEXT,capabilities TEXT,latest_version INTEGER,enabled INTEGER,descr TEXT,created_at INTEGER,updated_at INTEGER)");
        Db.execute("CREATE TABLE crawler_script_version(id INTEGER PRIMARY KEY,script_id INTEGER,version INTEGER,file_count INTEGER,size INTEGER,sha256 TEXT,remark TEXT,created_by TEXT,created_at INTEGER)");
        Db.execute("CREATE TABLE crawler_script_version_meta(version_id INTEGER PRIMARY KEY,language TEXT,entry TEXT,capabilities TEXT)");
        Db.execute("CREATE TABLE crawler_script_file(id INTEGER PRIMARY KEY,version_id INTEGER,path TEXT,content TEXT,sha256 TEXT,size INTEGER)");
        Db.execute("CREATE TABLE crawler_script_draft(id INTEGER PRIMARY KEY,script_id INTEGER,base_version INTEGER,name TEXT,biz_code TEXT,entry TEXT,capabilities TEXT,descr TEXT,files_json TEXT,updated_by TEXT,updated_at INTEGER)");
        seedScript(1,1);
        String before=scriptSnapshot();
        for(String sql: List.of("DELETE FROM crawler_script_version_meta", "DELETE FROM crawler_script_version WHERE", "DELETE FROM crawler_script WHERE")) {
            Db.failSql=sql; denied(()->ScriptManager.scriptDelete(1));
            check(before.equals(scriptSnapshot()), "failed script deletion left partial rows: "+sql);
            Map<?,?> pulled=(Map<?,?>)ScriptManager.scriptPull("plain",0,0).get("script");
            check(((List<?>)pulled.get("files")).size()==1, "failed delete corrupted published files");
        }
        // A pull paused after reading the package pointer must finish a coherent snapshot before deletion.
        pauseAfter("pull-reader", "SELECT * FROM crawler_script WHERE biz_code");
        var pullResult=new AtomicReference<Map<String,Object>>();
        Call reader=new Call("pull-reader",()->pullResult.set(ScriptManager.scriptPull("plain",0,0)));
        Call deleter=new Call("delete-writer",()->ScriptManager.scriptDelete(1));
        reader.start(); check(Db.auditRead.await(5,TimeUnit.SECONDS),"pull did not reach snapshot");
        try { deleter.start(); check(!deleter.done.await(150,TimeUnit.MILLISECONDS),"delete interleaved inside package snapshot"); }
        finally { Db.auditGo.countDown(); }
        reader.finish(); deleter.finish();
        check(((List<?>)((Map<?,?>)pullResult.get().get("script")).get("files")).size()==1,"pull returned incomplete files");
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_script_file"))==0 && n(Db.cell("SELECT COUNT(*) FROM crawler_script"))==0,"successful delete left rows");

        seedScript(2,10);
        before=scriptSnapshot(); Db.failSql="UPDATE crawler_script SET latest_version"; denied(()->ScriptManager.scriptRollback(2,1));
        check(before.equals(scriptSnapshot()), "failed rollback changed version state");
        pauseAfter("rollback-reader", "SELECT COUNT(*) FROM crawler_script_version");
        Call rollback=new Call("rollback-reader",()->ScriptManager.scriptRollback(2,1));
        Call publisher=new Call("publish-writer",()->publish(2));
        rollback.start(); check(Db.auditRead.await(5,TimeUnit.SECONDS),"rollback did not reach version check");
        try { publisher.start(); check(!publisher.done.await(150,TimeUnit.MILLISECONDS),"publish pruned a version during rollback"); }
        finally { Db.auditGo.countDown(); }
        rollback.finish(); publisher.finish();
        check(n(Db.cell("SELECT latest_version FROM crawler_script WHERE id=2"))==11,"serialized publication did not select v11");
        Map<?,?> latest=(Map<?,?>)ScriptManager.scriptPull("plain",0,0).get("script");
        check(n(latest.get("version"))==11 && ((List<?>)latest.get("files")).size()==1,"current published snapshot missing");
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_script_version WHERE script_id=2"))==10,"version retention changed");
        ScriptManager.scriptRollback(2,2);
        check(n(ScriptManager.scriptInfo(2,0).get("version"))==2,"rollback target metadata missing");
        check("TaskClass = object".equals(ScriptManager.scriptFile(2,0,"app.py").get("content")),"rollback target file missing");
        ScriptManager.scriptDelete(2);

        // Deletion cannot slip between draft existence/uniqueness checks and the insert.
        seedScript(3,1); ScriptManager.draftDelete(3);
        pauseAfter("draft-create", "SELECT id FROM crawler_script_draft WHERE script_id");
        Call draftCreator=new Call("draft-create",()->saveDraft(0,3));
        Call scriptDeleter=new Call("draft-script-delete",()->ScriptManager.scriptDelete(3));
        draftCreator.start(); check(Db.auditRead.await(5,TimeUnit.SECONDS),"draft create did not reach uniqueness check");
        try { scriptDeleter.start(); check(!scriptDeleter.done.await(150,TimeUnit.MILLISECONDS),"script deleted before its new draft was saved"); }
        finally { Db.auditGo.countDown(); }
        draftCreator.finish(); scriptDeleter.finish();
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_script_draft WHERE script_id=3"))==0,"script deletion left an orphan draft");

        // A draft delete cannot turn a concurrent validated UPDATE into a silent zero-row success.
        seedScript(4,1);
        pauseAfter("draft-update", "SELECT * FROM crawler_script_draft WHERE id");
        Call draftUpdater=new Call("draft-update",()->saveDraft(4,4));
        Call draftDeleter=new Call("draft-only-delete",()->{
            String descr=String.valueOf(Db.cell("SELECT descr FROM crawler_script_draft WHERE id=4"));
            if(!"updated draft".equals(descr)) throw new AssertionError("draft deletion ran before the pending update");
            ScriptManager.draftDelete(4);
        });
        draftUpdater.start(); check(Db.auditRead.await(5,TimeUnit.SECONDS),"draft update did not reach existence check");
        try { draftDeleter.start(); check(!draftDeleter.done.await(150,TimeUnit.MILLISECONDS),"draft delete interleaved before its update"); }
        finally { Db.auditGo.countDown(); }
        draftUpdater.finish(); draftDeleter.finish();
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_script_draft WHERE id=4"))==0,"draft delete did not finish");
        ScriptManager.scriptDelete(4);

        // Concurrent create calls for one project must leave exactly one draft, with a clear loser.
        seedScript(5,1); ScriptManager.draftDelete(5);
        pauseAfter("draft-first", "SELECT id FROM crawler_script_draft WHERE script_id");
        Call firstCreator=new Call("draft-first",()->saveDraft(0,5));
        AtomicBoolean duplicateRejected=new AtomicBoolean();
        Call secondCreator=new Call("draft-second",()->{
            try { saveDraft(0,5); }
            catch(ApiException expected) {
                if(expected.ret!=400 || !expected.getMessage().contains("已有草稿")) throw expected;
                duplicateRejected.set(true);
            }
        });
        firstCreator.start(); check(Db.auditRead.await(5,TimeUnit.SECONDS),"first create did not reach uniqueness check");
        try { secondCreator.start(); check(!secondCreator.done.await(150,TimeUnit.MILLISECONDS),"second create bypassed pending draft insert"); }
        finally { Db.auditGo.countDown(); }
        firstCreator.finish(); secondCreator.finish();
        check(duplicateRejected.get(),"second draft create did not report a duplicate");
        check(n(Db.cell("SELECT COUNT(*) FROM crawler_script_draft WHERE script_id=5"))==1,"concurrent create left duplicate drafts");
        System.out.println("PASS: "+checks+" data consistency checks; in-memory SQLite, no production services");
    }
}
'''


def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="data-consistency-isolated-") as folder:
        work = Path(folder)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "api").mkdir()
        db = fixtures.DB_FIXTURE.replace("public static int statements;", """
    public static volatile String auditThread="", auditSql="";
    public static java.util.concurrent.CountDownLatch auditRead=new java.util.concurrent.CountDownLatch(1), auditGo=new java.util.concurrent.CountDownLatch(1);
    public static int statements;""")
        old = 'return (List<Map<String,Object>>)call(sql,p).get("rows");'
        assert old in db
        db = db.replace(old, '''var rows=(List<Map<String,Object>>)call(sql,p).get("rows");
        if(Thread.currentThread().getName().equals(auditThread) && sql.startsWith(auditSql)) {
            auditThread=""; auditRead.countDown();
            try { if(!auditGo.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("audit hook timeout"); }
            catch(InterruptedException e) { throw new AssertionError(e); }
        }
        return rows;''')
        for relative, source in {
            "framework/Db.java": db,
            "api/CollectorDelivery.java": fixtures.DELIVERY_FIXTURE,
            "api/CollectorSettings.java": fixtures.SETTINGS_FIXTURE,
            "api/DataConsistencyTest.java": TEST,
        }.items():
            (fixture / relative).write_text(source, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], check=True, cwd=work)
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str, fixture.rglob("*.java"))], check=True, cwd=work)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", f"-Dfixture.python={sys.executable}",
            f"-Dfixture.script={Path(fixtures.__file__).resolve()}", "-cp", os.pathsep.join((str(fixture), str(production))),
            "api.DataConsistencyTest"], check=True, cwd=work, timeout=60)


if __name__ == "__main__":
    main()
