"""Compile production hook helpers and run JVM identity/rule/cache/loopback regressions.

Uses the JSON jar already cached by Android Gradle; downloads no test dependencies.
Set JSON_JAR to an existing org.json jar if it is not in the Gradle cache.
"""
from pathlib import Path
import os
import subprocess
import tempfile


def main():
    tests = Path(__file__).resolve().parent
    source = tests.parent / "src/main/java/com/crawler/executor/hook"
    gradle_home = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    json_jars = sorted((gradle_home / "caches/modules-2/files-2.1/org.json/json").glob("*/*/json-*.jar"))
    json_jar = os.environ.get("JSON_JAR") or (str(json_jars[-1]) if json_jars else None)
    if not json_jar or not Path(json_jar).is_file():
        raise SystemExit("A cached org.json jar is required; set JSON_JAR to its path.")
    sources = [source / "HostIdentity.java", source / "MirrorInterceptor.java",
               source / "HookRules.java", source / "HookTransport.java",
               tests / "HostIdentityRegression.java", tests / "HookRulesRegression.java",
               *sorted((tests / "stubs").rglob("*.java"))]
    with tempfile.TemporaryDirectory(prefix="cx-hook-identity-") as output:
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", json_jar,
                        "-d", output, *map(str, sources)], check=True)
        subprocess.run(["java", "-cp", os.pathsep.join([output, json_jar]),
                        "com.crawler.executor.hook.HostIdentityRegression"], check=True)
        subprocess.run(["java", "-cp", os.pathsep.join([output, json_jar]),
                        "com.crawler.executor.hook.HookRulesRegression"], check=True)


if __name__ == "__main__":
    main()
