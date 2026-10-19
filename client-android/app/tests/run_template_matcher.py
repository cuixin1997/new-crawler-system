"""Compile and run the production image matcher against real pixel fixtures on the host JVM."""
from pathlib import Path
import subprocess
import tempfile


def main():
    tests = Path(__file__).resolve().parent
    production = tests.parent / "src/main/java/com/crawler/executor/TemplateMatcher.java"
    with tempfile.TemporaryDirectory(prefix="crawler-template-matcher-") as directory:
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", directory,
                        str(production), str(tests / "TemplateMatcherRegression.java")], check=True, timeout=60)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", directory, "com.crawler.executor.TemplateMatcherRegression"],
                       check=True, timeout=30)


if __name__ == "__main__":
    main()
