"""Compile production ExecutorState with cached Kotlin jars and a temporary file-log sink."""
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
    coroutines = jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4")
    json_jar = str(sorted((cache / "org.json/json").glob("*/*/json-*.jar"))[-1])
    compiler = [jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", kotlin), stdlib,
                jar("org.jetbrains.kotlin", "kotlin-script-runtime", kotlin),
                jar("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
                jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", kotlin),
                jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"), coroutines, annotations]
    source = tests.parent / "src/main/java/com/crawler/executor/ExecutorState.kt"
    with tempfile.TemporaryDirectory(prefix="crawler-executor-state-") as temporary:
        work = Path(temporary)
        stub = work / "Collaborators.kt"
        stub.write_text("""package com.crawler.executor
object RootAccessibility { class Result }
object ExecutorFileLog {
    var lastError: String? = null
    private val lines = mutableListOf<String>()
    @Synchronized fun append(line: String) { lines.add(line) }
    @Synchronized fun reset() { lines.clear() }
    @Synchronized fun snapshot(): List<String> = lines.toList()
}
object SamplerProbe { val threads = java.util.concurrent.CopyOnWriteArrayList<String>() }
object AccessibilityBridge { fun ready(context:android.content.Context):Pair<Boolean,String> { SamplerProbe.threads.add(Thread.currentThread().name);return true to "" } }
object RootMode { data class Result(val code:String);fun current()=Result("ROOT_NOT_CHECKED") }
object HookReceiver { val started=true;fun bufferedCount(app:String)=3;fun droppedCount(app:String)=2L }
object HookRegistry { fun ready(app:String):Boolean { SamplerProbe.threads.add(Thread.currentThread().name);return false } }
object RequestLimiter { fun status(app:String):org.json.JSONObject {
    SamplerProbe.threads.add(Thread.currentThread().name)
    return org.json.JSONObject().put("enabled",true).put("used",9).put("dailyLimit",100).put("reason","COUNTER_NOT_READY")
        .put("cooldownUntil",0).put("account","private-account").put("token","private-token")
} }
""", encoding="utf-8")
        android_context = work / "Context.kt"
        android_context.write_text("package android.content\nclass Context { val applicationContext get()=this }\n",encoding="utf-8")
        classpath = os.pathsep.join([stdlib, annotations, coroutines, json_jar])
        output = str(work / "classes")
        subprocess.run(["java", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", classpath,
                        "-d", output, str(source), str(source.with_name("ExecutorDiagnostics.kt")), str(source.with_name("DailyLogStore.kt")),
                        str(source.with_name("TaskRunProgress.kt")), str(source.with_name("ExecutorDiagnosticsSampler.kt")),
                        str(tests / "ExecutorStateRegression.kt"), str(tests / "ExecutorDiagnosticsRegression.kt"), str(stub), str(android_context)],
                       check=True, timeout=60)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.ExecutorStateRegression"], check=True, timeout=30)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.ExecutorDiagnosticsRegression"], check=True, timeout=30)


if __name__ == "__main__":
    main()
