"""Device app catalog APIs with real production classes and isolated bound SQLite SQL.

No backend service, MySQL configuration, phone or network is accessed.
Run: python -X utf8 backend/tests/device_apps.py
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
import java.lang.reflect.*;
import java.util.*;
public final class DeviceAppsTest {
    static int checks;
    static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
    static class Request extends Device {
        Request(String user,Object... values){token=user+"-token";session=AuthManager.session(token);for(int i=0;i<values.length;i+=2)params.put((String)values[i],values[i+1]);}
        void expired(){token="expired";}
    }
    static void denied(int ret,Runnable work){try{work.run();throw new AssertionError("Expected "+ret);}catch(ApiException e){check(e.ret==ret,"Wrong denial: "+e.ret);}}
    @SuppressWarnings("unchecked") static Map<String,Object> read(String user,long id){return (Map<String,Object>)new Request(user,"deviceId",id).apps();}
    static Object report(String user,String device,String apps){return new Request(user,"device",device,"apps",apps).reportApps();}
    @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception{
        check("isolated-fixture".equals(Db.info().get("database")),"Db fixture is missing");
        check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"Real Db must never load");
        Field uf=AuthManager.class.getDeclaredField("users");uf.setAccessible(true);List<AuthManager.User> users=(List<AuthManager.User>)uf.get(null);
        Field sf=AuthManager.class.getDeclaredField("sessions");sf.setAccessible(true);Map<String,AuthManager.Session> sessions=(Map<String,AuthManager.Session>)sf.get(null);
        for(String name:List.of("worker","bob","admin")){
            AuthManager.User user=new AuthManager.User();user.username=name;user.group=name.equals("admin")?"admin":"worker";users.add(user);
            AuthManager.Session session=new AuthManager.Session();session.username=name;session.token=name+"-token";session.expireAt=System.currentTimeMillis()/1000+3600;sessions.put(session.token,session);
        }
        Db.execute("PRAGMA foreign_keys=ON");
        Db.execute("INSERT INTO crawler_device(id,name,username,enabled,online) VALUES(1,'phone','worker',1,1),(2,'other','bob',1,0)");
        denied(403,()->read("worker",1));
        check(((List<?>)read("admin",1).get("apps")).isEmpty()&&((Number)read("admin",1).get("updatedAt")).longValue()==0,"Never-synced device must be distinguishable from empty scan");
        String apps="[{\"label\":\"小红书\",\"packageName\":\"com.xingin.xhs\",\"private\":\"must-not-store\"},{\"label\":\"重复\",\"packageName\":\"com.xingin.xhs\"},{\"label\":\"浏览器\",\"packageName\":\"com.example.browser\"}]";
        report("worker","phone",apps);
        Map<String,Object> result=read("admin",1);List<Map<String,Object>> list=(List<Map<String,Object>>)result.get("apps");
        check(list.size()==2,"Duplicate launcher aliases must merge");
        check(list.get(0).get("packageName").equals("com.example.browser")&&list.get(1).get("label").equals("小红书"),"Unicode labels/stable order lost");
        check(list.stream().allMatch(app->app.keySet().equals(Set.of("label","packageName"))),"Extra application data leaked into snapshot");
        check(Boolean.TRUE.equals(result.get("online"))&&((Number)result.get("updatedAt")).longValue()>0,"Freshness metadata missing");
        check(((List<?>)read("admin",2).get("apps")).isEmpty(),"One device inventory leaked into another device");
        String before=Json.write(read("admin",1));
        denied(403,()->report("bob","phone","[]"));
        denied(403,()->report("admin","phone","[]"));
        denied(400,()->report("worker","missing","[]"));
        Request expired=new Request("worker","device","phone","apps","[]");expired.expired();denied(401,expired::reportApps);
        for(String invalid:List.of("{}","null","[1]","[{\"label\":\"test\",\"packageName\":\"a' OR 1=1\"}]","[{\"label\":true,\"packageName\":\"com.example.app\"}]","[{\"label\":\"line\\nfeed\",\"packageName\":\"com.example.app\"}]"))denied(400,()->report("worker","phone",invalid));
        denied(400,()->report("worker","phone"," ".repeat(262145)));
        check(before.equals(Json.write(read("admin",1))),"Invalid or unauthorized write changed snapshot");
        Db.failSql="INSERT INTO crawler_device_app_catalog";denied(500,()->report("worker","phone","[]"));
        check(before.equals(Json.write(read("admin",1))),"Failed atomic update damaged snapshot");
        Db.execute("UPDATE crawler_device SET enabled=0,online=0 WHERE id=1");
        denied(403,()->report("worker","phone","[]"));
        result=read("admin",1);check(Boolean.FALSE.equals(result.get("enabled"))&&Boolean.FALSE.equals(result.get("online"))&&((List<?>)result.get("apps")).size()==2,"Historical offline catalog metadata missing");
        Db.execute("UPDATE crawler_device SET enabled=1 WHERE id=1");report("worker","phone","[]");
        check(((List<?>)read("admin",1).get("apps")).isEmpty()&&((Number)read("admin",1).get("updatedAt")).longValue()>0,"Empty successful scan confused with never-synced device");
        report("worker","phone",apps);Db.execute("DELETE FROM crawler_device WHERE id=1");
        check(Db.cell("SELECT device_id FROM crawler_device_app_catalog WHERE device_id=1")==null,"Deleting a device left its inventory behind");
        denied(400,()->read("admin",1));
        check("login".equals(AuthManager.effective("Device.ReportApps").get("access")),"App reports must require login");
        System.out.println("PASS: "+checks+" device app catalog checks; isolated SQLite, no live DB/device/network");
    }
}
'''

def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="device-app-catalog-") as folder:
        work = Path(folder)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "api").mkdir()
        (fixture / "framework/Db.java").write_text(fixtures.DB_FIXTURE, encoding="utf-8")
        (fixture / "api/DeviceAppsTest.java").write_text(TEST, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-d", str(production), *map(str,sources)], check=True)
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str,fixture.rglob("*.java"))], check=True)
        subprocess.run([shutil.which("java"), "-Dfile.encoding=UTF-8", f"-Dfixture.python={sys.executable}", f"-Dfixture.script={Path(fixtures.__file__).resolve()}",
                        "-cp", os.pathsep.join([str(fixture),str(production)]), "api.DeviceAppsTest"], check=True, timeout=45)

if __name__ == "__main__":
    main()
