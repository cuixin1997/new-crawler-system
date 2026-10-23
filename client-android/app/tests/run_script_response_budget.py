"""Compile CloudClient and verify script/task HTTP response limits on temporary loopback servers."""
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
    source = tests.parent / "src/main/java/com/crawler/executor/CloudClient.kt"
    with tempfile.TemporaryDirectory(prefix="crawler-script-budget-") as temporary:
        classpath = os.pathsep.join([stdlib, annotations, json_jar])
        output = str(Path(temporary) / "classes")
        subprocess.run(["java", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", classpath,
                        "-d", output, str(source), str(tests / "ScriptResponseBudgetRegression.kt")], check=True, timeout=60)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "--add-modules", "jdk.httpserver", "-cp",
                        os.pathsep.join([output, classpath]), "com.crawler.executor.ScriptResponseBudgetRegression"], check=True, timeout=25)


if __name__ == "__main__":
    main()
