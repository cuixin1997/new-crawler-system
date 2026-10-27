"""Run real CloudClient HTTP and RunContext lifecycle tests with cached Kotlin/JDK dependencies."""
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
    source = tests.parent / "src/main/java/com/crawler/executor"
    # Guard the Android-only facade's normal no-match branch without changing its deployed ABI.
    debug_engine = (source / "DeviceDebugEngine.kt").read_text(encoding="utf-8")
    assert re.search(r'if\s*\(found\s*==\s*"null"\)\s*JSONObject\(\)\.put\("found",false\)', debug_engine), "find_image no-match must return found=false before object parsing"
    assert 'else coordinates.visionToDisplay(JSONObject(found)).put("found",true)' in debug_engine, "find_image hit must retain display bounds and found=true"
    production_context = (source / "PyRunner.kt").read_text(encoding="utf-8")
    context_body = production_context.split("class RunContext(", 1)[1].split("/** Startup code", 1)[0]
    context_header = """package com.crawler.executor
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CancellationException
import org.json.JSONObject
import android.os.Looper
class RunContext("""
    with tempfile.TemporaryDirectory(prefix="crawler-task-cloud-") as temporary:
        work = Path(temporary)
        (work / "RunContext.kt").write_text(context_header + context_body, encoding="utf-8")
        limiter_source = (source / "RequestLimiter.kt").read_text(encoding="utf-8")
        exception_body = limiter_source.split("class RequestLimitException(", 1)[1].split("/** Local metadata", 1)[0]
        (work / "RequestLimitException.kt").write_text(
            "package com.crawler.executor\nclass RequestLimitException(" + exception_body, encoding="utf-8")
        (work / "Looper.kt").write_text("""package android.os
object Looper {
    private val main=Any(); private val mainThread=ThreadLocal<Boolean>()
    fun myLooper():Any?=if(mainThread.get()==true) main else null
    fun getMainLooper():Any=main
    fun setMainForTest(value:Boolean) { mainThread.set(value) }
}
""", encoding="utf-8")
        (work / "Capability.kt").write_text("""package com.crawler.executor
object Capability { fun ui(ctx:RunContext):Any?=null; fun hook(ctx:RunContext):Any?=null
fun app(ctx:RunContext):Any?=null; fun vision(ctx:RunContext):Any?=null }
""", encoding="utf-8")
        classpath = os.pathsep.join([stdlib, annotations, json_jar])
        output = str(work / "classes")
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", output,
                        str(source / "TaskWebSocket.java"), str(client.parent / "backend/framework/WsServer.java")], check=True)
        classpath = os.pathsep.join([output, classpath])
        subprocess.run(["java", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", classpath,
                        "-d", output, str(source / "CloudClient.kt"), str(source / "DevicePresence.kt"), str(source / "InstalledAppCatalog.kt"),
                        str(tests / "TaskCloudRegression.kt"), str(tests / "DevicePresenceRegression.kt"),
                        str(source / "TaskCandidates.kt"), str(source / "TaskDiscoveryHints.kt"), str(tests / "TaskCandidatesRegression.kt"),
                        str(tests / "InstalledAppsRegression.kt"), str(source / "LogBuffer.kt"), str(tests / "LogBufferRegression.kt"),
                        str(source / "TaskAwait.kt"), str(source / "TaskRunProgress.kt"), str(source / "TaskLeaseState.kt"), str(source / "ExecutorDiagnostics.kt"), str(tests / "TaskLoggingRegression.kt"), str(tests / "TaskLeaseRegression.kt"),
                        str(source / "IdentityRetry.kt"), str(source / "ExecutorLogSeverity.kt"), str(tests / "IdentityRetryRegression.kt"),
                        str(source / "TaskStatusChannel.kt"), str(tests / "TaskStatusChannelRegression.kt"),
                        str(source / "DeviceOperationArbiter.kt"), str(source / "DeviceControlChannel.kt"), str(source / "DebugCoordinateTransform.kt"), str(tests / "DeviceControlRegression.kt"),
                        *map(str, sorted((tests / "catalog_stubs").glob("*.kt"))),
                        *map(str, work.glob("*.kt"))], check=True, timeout=60)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "--add-modules", "jdk.httpserver", "-cp",
                        os.pathsep.join([output, classpath]), "com.crawler.executor.TaskCloudRegression"],
                       check=True, timeout=35)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.IdentityRetryRegression"], check=True, timeout=15)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "--add-modules", "jdk.httpserver", "-cp",
                        os.pathsep.join([output, classpath]), "com.crawler.executor.DevicePresenceRegression"],
                       check=True, timeout=25)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "--add-modules", "jdk.httpserver", "-cp",
                        os.pathsep.join([output, classpath]), "com.crawler.executor.InstalledAppsRegression"],
                       check=True, timeout=25)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.LogBufferRegression"], check=True, timeout=15)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.TaskLoggingRegression"], check=True, timeout=15)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.TaskLeaseRegression"], check=True, timeout=15)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.TaskStatusChannelRegression"], check=True, timeout=15)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.TaskCandidatesRegression"], check=True, timeout=15)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "--add-modules", "jdk.httpserver", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.DeviceControlRegression"], check=True, timeout=20)


if __name__ == "__main__":
    main()
