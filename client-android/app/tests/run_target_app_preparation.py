"""Compile the production pre-claim preparation helper against bounded Android/native seams."""
from pathlib import Path
import os
import re
import subprocess
import tempfile


def main():
    tests = Path(__file__).resolve().parent
    client = tests.parents[1]
    versions = (client / "gradle/libs.versions.toml").read_text(encoding="utf-8")
    kotlin = re.search(r'^kotlin\s*=\s*"([^"]+)"', versions, re.M).group(1)
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"

    def jar(group, artifact, version):
        return str(next((cache / group / artifact / version).glob(f"*/{artifact}-{version}.jar")))

    stdlib = jar("org.jetbrains.kotlin", "kotlin-stdlib", kotlin)
    annotations = jar("org.jetbrains", "annotations", "13.0")
    compiler = [jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", kotlin), stdlib,
                jar("org.jetbrains.kotlin", "kotlin-script-runtime", kotlin),
                jar("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
                jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", kotlin),
                jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
                jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4"), annotations]
    json_jar = str(sorted((cache / "org.json/json").glob("*/*/json-*.jar"))[-1])
    source = tests.parent / "src/main/java/com/crawler/executor/TargetAppPreparation.kt"
    with tempfile.TemporaryDirectory(prefix="crawler-target-preparation-") as temporary:
        work = Path(temporary)
        (work / "Context.kt").write_text("package android.content\nclass Context\n", encoding="utf-8")
        (work / "Collaborators.kt").write_text('''package com.crawler.executor
class RequestLimitException(val app:String,val reason:String):IllegalStateException(reason)
object RequestLimiter {
 var currentBinding="binding-A";var ready=false;var denial="";var fullDenial="";var identityChecks=0;var fullChecks=0
 fun reset(){currentBinding="binding-A";ready=false;denial="";fullDenial="";identityChecks=0;fullChecks=0}
 fun bindingFor(app:String)=currentBinding
 fun checkIdentity(app:String,binding:String){identityChecks++;if(currentBinding!=binding)throw RequestLimitException(app,"ACCOUNT_CHANGED")}
 fun checkAppPreparation(app:String):Boolean{if(denial.isNotEmpty())throw RequestLimitException(app,denial);return ready}
 fun checkAllowed(app:String){fullChecks++;if(fullDenial.isNotEmpty())throw RequestLimitException(app,fullDenial);check(ready)}
}
object ExecutorState{fun log(line:String){}}
class AppCommands(context:android.content.Context,val active:()->Boolean,val log:(String)->Unit,val target:String,val prep:LaunchPreparation){
 interface LaunchPreparation{fun allowed():Boolean;fun ready():Boolean}
 companion object{var calls=0;var success=true;var onStep:(()->Unit)?=null}
 fun openApp(app:String,timeout:Int):String{
  calls++;check(prep.allowed());onStep?.invoke();check(prep.allowed())
  if(!success)return "{\\"ok\\":false,\\"code\\":\\"HOOK_NOT_READY\\"}"
  RequestLimiter.ready=true;check(prep.ready());check(active());return "{\\"ok\\":true}"
 }
}
''', encoding="utf-8")
        output = str(work / "classes")
        classpath = os.pathsep.join([stdlib, annotations, json_jar])
        subprocess.run(["java", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-nowarn", "-jvm-target", "17", "-classpath", classpath,
                        "-d", output, str(source), str(tests / "TargetAppPreparationRegression.kt"),
                        *map(str, work.glob("*.kt"))], check=True, timeout=60)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.TargetAppPreparationRegression"], check=True, timeout=15)


if __name__ == "__main__":
    main()
