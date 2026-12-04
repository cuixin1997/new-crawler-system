"""Business parameter forms through Biz and Task APIs using an isolated in-memory SQLite fixture."""
from pathlib import Path
import os
import subprocess
import sys
import tempfile

import collection_builtins as fixtures
from bug_regressions import WS


TEST = r'''
package api;
import framework.*;
import java.lang.reflect.Field;
import java.util.*;

public final class BusinessParamSchemaTest {
    private static int checks;
    private static void check(boolean value, String why) {
        checks++;
        if (!value) throw new AssertionError(why);
    }
    private static void denied(Runnable action) {
        try { action.run(); } catch (ApiException error) {
            check(error.ret == 400, error.getMessage());
            return;
        }
        throw new AssertionError("Expected input rejection");
    }
    private static class Business extends Biz {
        Business(long id, String name, String defaults, String schema) {
            token = "fixture-token"; session = AuthManager.session(token);
            params.putAll(Map.of("id", id, "code", "form", "name", name, "defaultParams", defaults, "enabled", 1));
            if (schema != null) params.put("paramSchema", schema);
        }
    }
    private static class Request extends Task {
        Request(Object... pairs) {
            token = "fixture-token"; session = AuthManager.session(token);
            for (int i = 0; i < pairs.length; i += 2) params.put((String)pairs[i], pairs[i + 1]);
        }
    }
    private static long create(int level, long parent, String params) {
        var result = (Map<?, ?>) new Request("name","task", "bizCode","form", "level", level,
                "parentId",parent, "params",params, "timeoutSeconds",600).submit();
        return ((Number)result.get("id")).longValue();
    }
    private static Map<String,Object> params(long task) {
        String json = (String) Db.cell("SELECT params FROM crawler_task WHERE id=?",task);
        return json.isEmpty() ? Map.of() : Json.readMap(json);
    }
    private static Map<?,?> savedBusiness() {
        return (Map<?,?>)((List<?>) new Business(0,"","",null).list()).get(0);
    }
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        check("isolated-fixture".equals(Db.info().get("database")), "fixture database identity");
        check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"), "shadow Db required");
        Field users=AuthManager.class.getDeclaredField("users"), sessions=AuthManager.class.getDeclaredField("sessions");
        users.setAccessible(true); sessions.setAccessible(true);
        var admin=new AuthManager.User(); admin.username="admin"; admin.group="admin";
        ((List<AuthManager.User>)users.get(null)).add(admin);
        var session=new AuthManager.Session(); session.token="fixture-token"; session.username="admin";
        session.expireAt=System.currentTimeMillis()/1000+3600;
        ((Map<String,AuthManager.Session>)sessions.get(null)).put(session.token,session);

        CollectionStore.ensure();
        Db.execute("ALTER TABLE crawler_business DROP COLUMN param_schema");
        Db.execute("INSERT INTO crawler_business(code,name) VALUES('form','legacy')");
        var migrate=TaskManager.class.getDeclaredMethod("ensureBusinessParamSchema");
        migrate.setAccessible(true); migrate.invoke(null); migrate.invoke(null);
        long biz=((Number)savedBusiness().get("id")).longValue();
        check(savedBusiness().get("paramSchema")==null,"old business after twice-run migration");
        String legacy = """
            {"搜索词":"旧默认","页数":7,"详情ID":"不用于根","extra":42,"other":9}
            """.trim();
        new Business(biz,"old",legacy,null).save();
        long historic=create(0,0,"{\"old\":true}");
        check(params(historic).equals(Map.of("old",true)), "legacy explicit task params are opaque");
        check(params(create(0,0,null)).equals(Json.readMap(legacy)), "legacy defaults restored");

        String schema = """
            {"common":[{"key":" 搜索词 ","label":" 关键词 ","type":"text","required":true,"defaultValue":"沙发"},
                       {"key":"页数","label":"页数","type":"number","defaultValue":0},
                       {"key":"other","label":"其他","type":"number"}],
             "levels":{"1":[{"key":"详情ID","label":"详情","type":"text","required":true}],"2":[]}}
            """;
        new Business(biz,"configured",legacy,schema).save();
        var stored = (Map<?,?>)savedBusiness().get("paramSchema");
        var first = (Map<?,?>)((List<?>)stored.get("common")).get(0);
        check("关键词".equals(first.get("label")) && "搜索词".equals(first.get("key")), "key and label trimmed");
        new Business(biz,"legacy-client",legacy,null).save();
        check(stored.equals(savedBusiness().get("paramSchema")),"legacy Biz.Save preserves schema");
        long root=create(0,0,"{\"自定\":{\"tags\":[1]},\"页数\":-1.25}");
        var rootParams=params(root);
        check("沙发".equals(rootParams.get("搜索词")) && Double.valueOf(-1.25).equals(rootParams.get("页数")),
                "schema beats legacy defaults, explicit decimal wins");
        check(!rootParams.containsKey("详情ID") && rootParams.get("自定") instanceof Map<?,?> &&
                rootParams.get("extra").equals(42L) && rootParams.get("other").equals(9L), "scope legacy defaults");
        check(params(create(0,0,"{}")).get("页数").equals(0L),"zero default");
        long child=create(1,root,null);
        check(params(child).equals(Map.of("详情ID","不用于根","extra",42L)),"level overrides entire common list");
        long grand=create(2,child,"{\"搜索词\":\"explicit-extra\"}");
        check(params(grand).equals(Map.of("搜索词","explicit-extra","extra",42L)), "empty override and explicit extra");
        for (String bad : List.of("{\"页数\":\"0\"}", "{\"页数\":true}", "{\"页数\":null}", "{\"页数\":1e999}",
                "{\"搜索词\":\" \"}", "{\"搜索词\":42}", "[]", "{")) denied(()->create(0,0,bad));
        new Request("id",historic,"name","renamed").update();
        check(params(historic).equals(Map.of("old",true)), "rename old task leaves params untouched");
        new Request("id",root,"params","{\"页数\":0,\"__proto__\":\"key\"}").update();
        check(params(root).equals(Map.of("搜索词","沙发","页数",0L,"other",9L,"__proto__","key")), "explicit edit replaces extras");
        denied(()->new Request("id",root,"params","{\"页数\":\"5\"}","name","should roll back").update());
        check("task".equals(Db.cell("SELECT name FROM crawler_task WHERE id=?",root)), "invalid edit has no partial write");
        new Request("id",root,"resetParams",1).update();
        check(params(root).equals(Map.of("搜索词","沙发","页数",0L,"other",9L,"extra",42L)), "reset uses form defaults");

        String need="{\"common\":[{\"key\":\"不可缺\",\"label\":\"必填\",\"type\":\"number\",\"required\":true}],\"levels\":{}}";
        new Business(biz,"required","{}",need).save();
        denied(()->create(0,0,null));
        denied(()->new Request("id",root,"resetParams",1).update());
        new Request("id",root,"name","metadata only").update();
        check(params(root).get("搜索词").equals("沙发"),"historical values are kept after schema revision");
        long zero=create(0,0,"{\"不可缺\":0}");
        check(params(zero).get("不可缺").equals(0L),"supplied zero meets required number");
        for (String tooBig : List.of("9007199254740992", "-9007199254740992", "18446744073709551617")) {
            denied(()->new Business(biz,"oversize","{}",need.replace("\"required\":true","\"defaultValue\":"+tooBig)).save());
        }
        String olderUnsafe = need.replace("\"required\":true","\"defaultValue\":9007199254740993");
        Db.execute("UPDATE crawler_business SET param_schema=? WHERE id=?",olderUnsafe,biz);
        new Business(biz,"old-unchanged","{}",null).save();
        check(olderUnsafe.equals(Db.cell("SELECT param_schema FROM crawler_business WHERE id=?",biz)),
                "legacy-client save must not rewrite previously stored integers");
        check(params(create(0,0,null)).get("不可缺").equals(9007199254740993L),"existing stored integer defaults stay exact");
        new Business(biz,"required","{}",need).save();
        Db.execute("INSERT INTO crawler_device(name,username,enabled) VALUES('fixture','admin',1)");
        Db.execute("UPDATE crawler_task SET status='running',device_name='fixture',run_count=1,last_run_at=? WHERE id=?",
                System.currentTimeMillis()/1000,zero);
        Map<String,Object> spawned=TaskManager.spawnChild("admin","fixture",zero,"auto","form",Map.of("custom",true),0,1);
        check(params(((Number)spawned.get("taskId")).longValue()).equals(Map.of("custom",true)), "automatic spawn remains opaque");
        var detail=CollectionStore.createDetail("admin","fixture-token","fixture",zero,1,"D1","form",0,"","{}","auto-detail");
        var detailParams=params(((Number)detail.get("taskId")).longValue());
        check("D1".equals(detailParams.get("detail_id")) && !detailParams.containsKey("不可缺"), "detail creation keeps its own contract");
        for (String bad : List.of("[]", "{\"levels\":{\"3\":[]}}", "{\"common\":null}", "{\"common\":[{}]}",
            "{\"unknown\":[]}", need.replace("number","bool"), need.replace("true","1"), need.replace("不可缺"," "),
            need.replace("\"required\":true","\"defaultValue\":null"), need.replace("\"required\":true","\"defaultValue\":\"5\""),
            "{\"common\":[{\"key\":\"a\",\"label\":\"a\",\"type\":\"text\"},{\"key\":\" a \",\"label\":\"b\",\"type\":\"number\"}]}",
            need.replace("\"type\":\"number\"","\"type\":\"text\",\"defaultValue\":\" \""))) {
            denied(()->new Business(biz,"bad","{}",bad).save());
        }
        check("required".equals(savedBusiness().get("name")), "malformed schema leaves row intact");
        String big="x".repeat(3900);
        new Business(biz,"size",Json.write(Map.of("large",big)),need).save();
        denied(()->create(0,0,Json.write(Map.of("another","y".repeat(180),"不可缺",0))));
        Db.failSql="INSERT INTO crawler_collection_policy";
        try { new Business(biz,"partial","{}","null").save(); throw new AssertionError("expected failed policy write"); }
        catch(ApiException expected) {
            check("size".equals(savedBusiness().get("name")) && savedBusiness().get("paramSchema")!=null,
                    "Biz.Save transaction rolls back business and schema");
        }
        for(String clear:List.of("null","{\"common\":[],\"levels\":{}}")) {
            new Business(biz,"restore","{\"legacy\":true}",need).save();
            new Business(biz,"cleared","{\"legacy\":true}",clear).save();
            check(savedBusiness().get("paramSchema")==null, "schema clear");
            check(params(create(0,0,"{}")).isEmpty(), "cleared schema restores legacy explicit behavior");
        }
        // Send real form input through storage, discovery and both assignment implementations.
        new Business(biz,"precision","{}",need).save();
        Db.execute("UPDATE crawler_task SET enabled=0,status='success'");
        Db.execute("INSERT INTO crawler_business_device(business_id,device_id) SELECT ?,id FROM crawler_device WHERE name='fixture'",biz);
        String exact = "{\"不可缺\":7,\"nested\":[{\"id\":9007199254740993.0,\"wide\":18446744073709551617,\"decimal\":9.9999999999999991}]}";
        long pulled=create(0,0,exact.replace("7,","6,"));
        new Request("id",pulled,"params",exact).update();
        Object expected=McpJson.read(exact);
        String persisted=(String)Db.cell("SELECT params FROM crawler_task WHERE id=?",pulled);
        check(expected.equals(McpJson.read(persisted)), "save changes only the requested field");
        check(((List<?>)TaskManager.deviceSync("admin","fixture",0,0).get("taskIds")).contains(pulled),"exact numbers do not block discovery");
        Map<String,Object> claim=TaskManager.pullTask("admin",pulled,"fixture");
        check(Boolean.TRUE.equals(claim.get("claimed")), "exact numbers do not block HTTP claim");
        Map<?,?> httpTask=(Map<?,?>)claim.get("task");
        check(expected.equals(McpJson.read(Json.write(httpTask.get("params")))), "HTTP task payload retains exact JSON numbers");
        Db.execute("UPDATE crawler_task SET status='success',enabled=0 WHERE id=?",pulled);
        long pushed=create(0,0,exact);
        var ws=new WsServer(); var wsField=TaskManager.class.getDeclaredField("ws");
        wsField.setAccessible(true); wsField.set(null,ws);
        var connections=TaskManager.class.getDeclaredField("devices"); connections.setAccessible(true);
        var device=new TaskManager.DeviceConn(); device.connId=42; device.name="fixture";
        device.deviceId=((Number)Db.cell("SELECT id FROM crawler_device WHERE name='fixture'")).longValue();
        device.username="admin"; device.token="fixture-token";
        ((Map<Long,TaskManager.DeviceConn>)connections.get(null)).put(device.connId,device);
        var dispatch=TaskManager.class.getDeclaredMethod("dispatch"); dispatch.setAccessible(true); dispatch.invoke(null);
        check(WsServer.sent.size()==1,"push emits one actual run");
        Map<?,?> wsTask=(Map<?,?>)McpJson.read(WsServer.sent.get(0));
        check(expected.equals(wsTask.get("params")) && wsTask.get("taskId").equals(pushed), "WebSocket run payload retains exact JSON numbers");
        denied(()->create(0,0,exact.replace("9.9999999999999991","1e9999999999")));
        System.out.println("PASS "+checks+" business form checks in isolated SQLite");
    }
}
'''


def main():
    backend = Path(__file__).resolve().parents[1]
    # Adapt the MySQL catalog query to SQLite's own column catalog; execute the production ALTER as-is.
    shadow_db = fixtures.DB_FIXTURE.replace("statements++;", '''statements++;
        if (sql.startsWith("SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE()")
                && sql.contains("table_name = 'crawler_business' AND column_name = 'param_schema'"))
            sql = "SELECT 1 FROM pragma_table_info('crawler_business') WHERE name = 'param_schema'";''')
    with tempfile.TemporaryDirectory(prefix="biz-form-test-") as directory:
        work = Path(directory)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        for name, source in {"framework/Db.java": shadow_db, "framework/WsServer.java": WS,
                             "api/BusinessParamSchemaTest.java": TEST}.items():
            path = fixture / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(source, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(production), *sources], check=True, cwd=work)
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture),
                        *fixture.rglob("*.java")], check=True, cwd=work)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", f"-Dfixture.python={sys.executable}",
                        f"-Dfixture.script={Path(fixtures.__file__).resolve()}",
                        "-cp", os.pathsep.join((str(fixture), str(production))), "api.BusinessParamSchemaTest"],
                       check=True, cwd=work, timeout=90)


if __name__ == "__main__":
    main()
