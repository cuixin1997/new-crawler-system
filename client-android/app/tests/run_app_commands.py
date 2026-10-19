"""Compile the production Java commands against minimal Android seams and exercise lifecycle/results."""
from pathlib import Path
import os
import subprocess
import tempfile


STUBS = {
    "android/content/Context.java": """package android.content;
public abstract class Context {
 public Context getApplicationContext(){return this;}
 public abstract java.io.File getFilesDir();
 public abstract android.content.pm.PackageManager getPackageManager();
 public abstract String getPackageName();
 public abstract void startActivity(Intent intent);
}""",
    "android/content/Intent.java": """package android.content;
public class Intent {
 public static final int FLAG_ACTIVITY_NEW_TASK=0x10000000,FLAG_ACTIVITY_RESET_TASK_IF_NEEDED=0x00200000,URI_INTENT_SCHEME=1;
 public static final String ACTION_VIEW="android.intent.action.VIEW",ACTION_MAIN="android.intent.action.MAIN",CATEGORY_LAUNCHER="android.intent.category.LAUNCHER";
 public String action,packageName;public android.net.Uri data;public ComponentName component;public int flags,serializationFlag;
 public final java.util.List<String> categories=new java.util.ArrayList<>();
 public Intent(){}public Intent(String action){this.action=action;}public Intent(String action,android.net.Uri data){this.action=action;this.data=data;}
 public Intent setPackage(String pkg){packageName=pkg;return this;}
 public Intent setComponent(ComponentName value){component=value;return this;}
 public Intent addCategory(String value){categories.add(value);return this;}
 public Intent addFlags(int value){flags|=value;return this;}
 public String toUri(int value){serializationFlag=value;StringBuilder out=new StringBuilder("intent:");
  if(data!=null)out.append(data.toString());out.append("#Intent;");if(action!=null)out.append("action=").append(action).append(';');
  for(String category:categories)out.append("category=").append(category).append(';');
  out.append("launchFlags=0x").append(Integer.toHexString(flags)).append(';');
  if(component!=null)out.append("component=").append(component.flattenToString()).append(';');
  if(packageName!=null)out.append("package=").append(packageName).append(';');return out.append("end").toString();}
}""",
    "android/content/ComponentName.java": """package android.content;
public class ComponentName {public final String pkg,cls;public ComponentName(String pkg,String cls){this.pkg=pkg;this.cls=cls;}
 public String flattenToString(){return pkg+"/"+cls;}}""",
    "android/net/Uri.java": """package android.net;
public class Uri {final String value;private Uri(String value){this.value=value;}
 public static Uri parse(String value){return new Uri(value);}public String toString(){return value;}}""",
    "android/content/pm/ApplicationInfo.java": """package android.content.pm;
public class ApplicationInfo {public static final int FLAG_SYSTEM=1,FLAG_UPDATED_SYSTEM_APP=128,FLAG_STOPPED=2097152;
 public int flags,uid=10123;public boolean enabled=true;}""",
    "android/content/pm/PackageInfo.java": """package android.content.pm;
public class PackageInfo {public String versionName="2.0"; public int versionCode=2;
 public long getLongVersionCode(){return 4294967297L;}}""",
    "android/content/pm/PackageManager.java": """package android.content.pm;
public abstract class PackageManager {
 public static class NameNotFoundException extends Exception {}
 public abstract ApplicationInfo getApplicationInfo(String pkg,int flags) throws NameNotFoundException;
 public abstract PackageInfo getPackageInfo(String pkg,int flags) throws NameNotFoundException;
 public abstract android.content.Intent getLaunchIntentForPackage(String pkg);
}""",
    "android/os/Build.java": """package android.os;
public class Build {public static class VERSION {public static int SDK_INT=35;}}""",
    "android/os/Looper.java": """package android.os;
public class Looper {static final Looper MAIN=new Looper();public static boolean main=false;
 public static Looper getMainLooper(){return MAIN;}public static Looper myLooper(){return main?MAIN:null;}}""",
    "android/os/Process.java": """package android.os;
public class Process {public static int uid=10111;public static int myUid(){return uid;}}""",
    "android/view/accessibility/AccessibilityNodeInfo.java": """package android.view.accessibility;
public class AccessibilityNodeInfo {public String pkg;
 public CharSequence getPackageName(){return pkg;}public void recycle(){}}""",
    "com/crawler/executor/AccessibilityBridge.java": """package com.crawler.executor;
public class AccessibilityBridge {
 public static final Companion Companion=new Companion();public static AccessibilityBridge instance;
 public static class Companion {public AccessibilityBridge instance(){return instance;}}
 public String foreground="";public int starts;public boolean reveal=true;public android.content.Intent lastIntent;
 public void startActivity(android.content.Intent intent){starts++;lastIntent=intent;if(reveal)foreground="com.example.target";}
 public android.view.accessibility.AccessibilityNodeInfo getRootInActiveWindow(){
  android.view.accessibility.AccessibilityNodeInfo node=new android.view.accessibility.AccessibilityNodeInfo();node.pkg=foreground;return node;}
}""",
    "com/crawler/executor/HookReceiver.java": """package com.crawler.executor;
public class HookReceiver {public static final HookReceiver INSTANCE=new HookReceiver();
 public boolean started;public boolean getStarted(){return started;}}""",
    "com/crawler/executor/HookRegistry.java": """package com.crawler.executor;
public class HookRegistry {public static final HookRegistry INSTANCE=new HookRegistry();
 public boolean ready;public int invalidations;public boolean ready(String pkg){return ready;}
 public void invalidateProcessState(String pkg){ready=false;invalidations++;}}""",
    "com/crawler/executor/RootMode.java": """package com.crawler.executor;
final class RootMode {static NativeCommandRunner.Result current(){
 return new NativeCommandRunner.Result(false,"ROOT_NOT_CHECKED","startup root result not available");}}
""",
}


def main():
    tests = Path(__file__).resolve().parent
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
    jars = sorted((cache / "org.json/json").glob("*/*/json-*.jar"))
    json_jar = str(jars[-1]) if jars else os.environ.get("JSON_JAR")
    if not json_jar:
        raise SystemExit("Need an existing cached org.json jar")
    production = tests.parent / "src/main/java/com/crawler/executor"
    with tempfile.TemporaryDirectory(prefix="crawler-app-commands-") as work:
        root = Path(work)
        for relative, content in STUBS.items():
            file = root / relative
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(content, encoding="utf-8")
        sources = [*root.rglob("*.java"), production / "AppCommands.java",
                   production / "NativeCommandRunner.java", tests / "AppCommandsRegression.java"]
        classes = root / "classes"
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", json_jar, "-d", str(classes),
                        *map(str, sources)], check=True, timeout=60)
        subprocess.run(["java", "-cp", os.pathsep.join([str(classes), json_jar]),
                        "com.crawler.executor.AppCommandsRegression", str(root / "files")],
                       check=True, timeout=45)


if __name__ == "__main__":
    main()
