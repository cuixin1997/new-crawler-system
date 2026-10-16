"""Run production ExecutorStartup on the JVM without a device or network.

Uses the Kotlin compiler and its dependencies already cached by Android Gradle.
The Android stubs model only a main-thread callback queue and configuration;
ROOT completion can be held so cancellation races are deterministic.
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
        matches = sorted((cache / group / artifact / version).glob(f"*/{artifact}-{version}.jar"))
        if not matches:
            raise SystemExit(f"Missing cached {group}:{artifact}:{version}; build the Android app offline first.")
        return str(matches[0])

    stdlib = jar("org.jetbrains.kotlin", "kotlin-stdlib", kotlin)
    annotations = jar("org.jetbrains", "annotations", "13.0")
    compiler = [
        jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", kotlin), stdlib,
        jar("org.jetbrains.kotlin", "kotlin-script-runtime", kotlin),
        jar("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
        jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", kotlin),
        jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
        jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4"), annotations,
    ]
    source = tests.parent / "src/main/java/com/crawler/executor"
    sources = [source / "ExecutorStartup.kt", source / "BootReceiver.kt",
               tests / "StartupRegression.kt", *sorted((tests / "stubs").glob("*.kt"))]
    scenarios = ["missing-config", "auto-off", "success", "root-failure", "cancel-late",
                 "cancel-queued", "activity-recreation", "root-only", "http-mode",
                 "manual-http", "start-failure", "root-exception", "boot-off",
                 "boot-missing-config", "boot-success", "boot-irrelevant-action"]
    with tempfile.TemporaryDirectory(prefix="cx-startup-") as output:
        subprocess.run(["java", "-cp", os.pathsep.join(compiler),
                        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
                        "-jvm-target", "17", "-classpath", os.pathsep.join([stdlib, annotations]),
                        "-d", output, *map(str, sources)], check=True, timeout=60)
        for scenario in scenarios:
            subprocess.run(["java", "-cp", os.pathsep.join([output, stdlib, annotations]),
                            "com.crawler.executor.StartupRegressionKt", scenario], check=True, timeout=15)
    print(f"PASS: {len(scenarios)} startup lifecycle scenarios (production ExecutorStartup.kt and BootReceiver.kt)")


if __name__ == "__main__":
    main()
