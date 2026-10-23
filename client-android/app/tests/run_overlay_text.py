"""Compile real overlay presentation/state/diagnostics with cached Kotlin; no device/network."""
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
    coroutines = jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4")
    compiler = [jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", kotlin), stdlib,
                jar("org.jetbrains.kotlin", "kotlin-script-runtime", kotlin),
                jar("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
                jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", kotlin),
                jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"), coroutines, annotations]
    source = tests.parent / "src/main/java/com/crawler/executor"
    with tempfile.TemporaryDirectory(prefix="crawler-overlay-text-") as temporary:
        work = Path(temporary)
        stub = work / "Collaborators.kt"
        stub.write_text("""package com.crawler.executor
object RootAccessibility { class Result }
object ExecutorFileLog { fun append(line: String) {} }
""", encoding="utf-8")
        output = str(work / "classes")
        classpath = os.pathsep.join([stdlib, annotations, coroutines])
        sources = [source / name for name in ["ExecutorState.kt", "ExecutorDiagnostics.kt", "DailyLogStore.kt", "ExecutorOverlayText.kt"]]
        subprocess.run(["java", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", classpath,
                        "-d", output, *map(str, sources), str(tests / "ExecutorOverlayTextRegression.kt"), str(stub)],
                       check=True, timeout=60)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([output, classpath]),
                        "com.crawler.executor.ExecutorOverlayTextRegression"], check=True, timeout=30)


if __name__ == "__main__":
    main()
