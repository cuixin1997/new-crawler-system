"""Compile production registry/HTTP receiver; run socket and cold-process cache checks without a device."""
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
        files = sorted((cache / group / artifact / version).glob(f"*/{artifact}-{version}.jar"))
        if not files:
            raise SystemExit(f"Missing cached {group}:{artifact}:{version}")
        return str(files[0])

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
        raise SystemExit("Need a cached org.json jar")
    source = tests.parent / "src/main/java/com/crawler/executor"
    sources = [source / "HookRegistry.kt", source / "HookReceiver.kt", tests / "HookChannelRegression.kt",
               tests / "stubs/AndroidLog.kt", *sorted((tests / "hook_stubs").glob("*.kt"))]
    with tempfile.TemporaryDirectory(prefix="crawler-hook-channel-") as work:
        output = str(Path(work) / "classes")
        classpath = os.pathsep.join([stdlib, annotations, json_jar])
        subprocess.run(["java", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", classpath,
                        "-d", output, *map(str, sources)], check=True, timeout=60)
        for scenario in ["socket", "restore", "scope", "lifecycle", "poll", "large"]:
            subprocess.run(["java", "-cp", os.pathsep.join([output, classpath]),
                            "com.crawler.executor.HookChannelRegressionKt", str(Path(work) / "files"), scenario],
                           check=True, timeout=90 if scenario == "large" else 30)


if __name__ == "__main__":
    main()
