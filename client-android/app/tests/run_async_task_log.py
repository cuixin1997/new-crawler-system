"""Compile asynchronous task logging and real CloudClient; use temporary loopback HTTP only."""
from pathlib import Path
import os
import re
import subprocess
import tempfile


def main():
    tests = Path(__file__).resolve().parent
    client = tests.parents[1]
    versions = (client / "gradle/libs.versions.toml").read_text(encoding="utf-8")
    kotlin = re.search(r'^kotlin\s*=\s*"([^\"]+)"', versions, re.M).group(1)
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
    with tempfile.TemporaryDirectory(prefix="crawler-async-logs-") as temporary:
        work = Path(temporary)
        stub = work / "ExecutorState.kt"
        stub.write_text("package com.crawler.executor\nobject ExecutorState { fun log(line:String) {} }\n", encoding="utf-8")
        classpath = os.pathsep.join([stdlib, annotations, json_jar])
        output = str(work / "classes")
        subprocess.run(["java", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", classpath,
                        "-d", output, str(source / "AsyncTaskLog.kt"), str(source / "CloudClient.kt"),
                        str(tests / "AsyncTaskLogRegression.kt"), str(stub)], check=True, timeout=60)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "--add-modules", "jdk.httpserver", "-cp",
                        os.pathsep.join([output, classpath]), "com.crawler.executor.AsyncTaskLogRegression"], check=True, timeout=20)


if __name__ == "__main__":
    main()
