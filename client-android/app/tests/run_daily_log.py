"""Compile production daily file logging with cached Kotlin, without a device/network."""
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
        matches = sorted((cache / group / artifact / version).glob(f"*/{artifact}-{version}.jar"))
        if not matches:
            raise SystemExit(f"Missing cached {group}:{artifact}:{version}")
        return str(matches[0])

    stdlib = jar("org.jetbrains.kotlin", "kotlin-stdlib", kotlin)
    annotations = jar("org.jetbrains", "annotations", "13.0")
    compiler = [jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", kotlin), stdlib,
                jar("org.jetbrains.kotlin", "kotlin-script-runtime", kotlin),
                jar("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
                jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", kotlin),
                jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
                jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4"), annotations]
    source = tests.parent / "src/main/java/com/crawler/executor"
    with tempfile.TemporaryDirectory(prefix="crawler-daily-logs-") as temporary:
        work = Path(temporary)
        (work / "Context.kt").write_text('''package android.content
import java.io.File
class Context(val filesDir: File) { val applicationContext: Context get() = this }
''', encoding="utf-8")
        (work / "AndroidOs.kt").write_text('''package android.os
object Build { object VERSION { const val RELEASE = "test"; const val SDK_INT = 35 } }
object Process { fun myPid() = 123 }
''', encoding="utf-8")
        (work / "Log.kt").write_text('''package android.util
import java.io.PrintWriter
import java.io.StringWriter
object Log {
    val errors = mutableListOf<String>()
    fun e(tag:String, line:String):Int { errors.add(line); return 0 }
    fun getStackTraceString(error:Throwable):String = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
}
''', encoding="utf-8")
        output = str(work / "classes")
        classpath = os.pathsep.join([stdlib, annotations])
        sources = [source / "DailyLogStore.kt", source / "ExecutorFileLog.kt", tests / "DailyLogRegression.kt", *work.glob("*.kt")]
        subprocess.run(["java", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", classpath,
                        "-d", output, *map(str, sources)], check=True, timeout=60)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.DailyLogRegression", str(work / "data")], check=True, timeout=35)


if __name__ == "__main__":
    main()
