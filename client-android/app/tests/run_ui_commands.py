"""Run production UI code on JVM seams; no device, network, or newly downloaded dependencies."""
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
            raise SystemExit(f"Missing cached {group}:{artifact}:{version}; build the Android app first.")
        return str(matches[0])

    stdlib = jar("org.jetbrains.kotlin", "kotlin-stdlib", kotlin)
    annotations = jar("org.jetbrains", "annotations", "13.0")
    json_jars = sorted((cache / "org.json/json").glob("*/*/json-*.jar"))
    if not json_jars:
        raise SystemExit("Need the existing cached org.json jar")
    json_jar = str(json_jars[-1])
    compiler = [
        jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", kotlin), stdlib,
        jar("org.jetbrains.kotlin", "kotlin-script-runtime", kotlin),
        jar("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
        jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", kotlin),
        jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
        jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4"), annotations,
    ]
    production = tests.parent / "src/main/java/com/crawler/executor"
    with tempfile.TemporaryDirectory(prefix="crawler-ui-commands-") as work:
        classes = Path(work) / "classes"
        classes.mkdir()
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", json_jar, "-d", str(classes),
                        str(production / "UiCommandSupport.java"), str(tests / "UiCommandSupportRegression.java")],
                       check=True, timeout=60)
        subprocess.run(["java", "-cp", os.pathsep.join([str(classes), json_jar]),
                        "com.crawler.executor.UiCommandSupportRegression"], check=True, timeout=15)
        classpath = os.pathsep.join([str(classes), stdlib, annotations, json_jar])
        sources = [production / "AccessibilityBridge.kt", tests / "UiCommandsRegression.kt",
                   *sorted((tests / "ui_stubs").glob("*.kt"))]
        subprocess.run(["java", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-nowarn", "-jvm-target", "17", "-classpath", classpath,
                        "-d", str(classes), *map(str, sources)], check=True, timeout=60)
        subprocess.run(["java", "-cp", classpath, "com.crawler.executor.UiCommandsRegressionKt", str(Path(work) / "files")],
                       check=True, timeout=20)


if __name__ == "__main__":
    main()
