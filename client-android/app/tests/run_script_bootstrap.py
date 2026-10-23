"""Compile production Bootstrap/Store/Registry and run lifecycle/cache/failure JVM regressions.

Uses only JDK 17 and the Android project's already-cached Kotlin compiler and
org.json jar. Does not download dependencies, connect to a server/device, run
Python scripts through Chaquopy or test Android's AtomicFile crash recovery.
"""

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
        found = sorted((cache / group / artifact / version).glob(f"*/{artifact}-{version}.jar"))
        if not found:
            raise SystemExit(f"Missing cached {group}:{artifact}:{version}")
        return str(found[0])

    stdlib = jar("org.jetbrains.kotlin", "kotlin-stdlib", kotlin)
    annotations = jar("org.jetbrains", "annotations", "13.0")
    compiler = [jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", kotlin), stdlib,
                jar("org.jetbrains.kotlin", "kotlin-script-runtime", kotlin),
                jar("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
                jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", kotlin),
                jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
                jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4"), annotations]
    json_jars = sorted((cache / "org.json/json").glob("*/*/json-*.jar"))
    json_jar = str(json_jars[-1]) if json_jars else os.environ.get("JSON_JAR")
    if not json_jar:
        raise SystemExit("Need a cached org.json jar or JSON_JAR")
    source = tests.parent / "src/main/java/com/crawler/executor"
    sources = [source / name for name in ("ScriptBootstrap.kt", "ScriptStore.kt", "HookRegistry.kt", "TaskScriptPreflight.kt")]
    sources.extend([tests / "ScriptBootstrapRegression.kt", *sorted((tests / "bootstrap_stubs").glob("*.kt"))])
    with tempfile.TemporaryDirectory(prefix="crawler-script-bootstrap-") as temporary:
        work = Path(temporary)
        output = str(work / "classes")
        classpath = os.pathsep.join([stdlib, annotations, json_jar])
        subprocess.run(["java", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", classpath,
                        "-d", output, *map(str, sources)], check=True, timeout=60)
        scenarios = [("lifecycle", "lifecycle"), ("scope", "scope"), ("binding-poll", "binding-poll"),
                     ("cache-seed", "cache"), ("cache-restore", "cache"),
                     ("disabled", "disabled"), ("disabled-restore", "disabled"),
                     ("revoked", "revoked"), ("revoked-restore", "revoked"),
                     ("device-rejected", "device-rejected"), ("device-rejected-restore", "device-rejected"),
                     ("temporary", "temporary"), ("init-failure", "init-failure"),
                     ("legacy", "legacy"), ("preflight", "preflight")]
        for scenario, directory in scenarios:
            subprocess.run(["java", "-cp", os.pathsep.join([output, classpath]),
                            "com.crawler.executor.ScriptBootstrapRegressionKt",
                            str(work / directory), scenario], check=True, timeout=30)


if __name__ == "__main__":
    main()
