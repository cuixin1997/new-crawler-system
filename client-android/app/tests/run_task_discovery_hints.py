"""Compile the production hint parser with cached Kotlin/JSON; no Android, device or database."""
from pathlib import Path
import os
import re
import subprocess
import tempfile


def main():
    tests = Path(__file__).resolve().parent
    client = tests.parents[1]
    kotlin = re.search(r'^kotlin\s*=\s*"([^"]+)"', (client/'gradle/libs.versions.toml').read_text(), re.M).group(1)
    cache = Path(os.environ.get('GRADLE_USER_HOME', Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
    def jar(group, artifact, version):
        return str(next((cache/group/artifact/version).glob(f'*/{artifact}-{version}.jar')))
    std = jar('org.jetbrains.kotlin', 'kotlin-stdlib', kotlin)
    ann = jar('org.jetbrains', 'annotations', '13.0')
    compiler = [jar('org.jetbrains.kotlin', 'kotlin-compiler-embeddable', kotlin), std,
                jar('org.jetbrains.kotlin', 'kotlin-script-runtime', kotlin),
                jar('org.jetbrains.kotlin', 'kotlin-reflect', '1.6.10'),
                jar('org.jetbrains.kotlin', 'kotlin-daemon-embeddable', kotlin),
                jar('org.jetbrains.intellij.deps', 'trove4j', '1.0.20200330'),
                jar('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.6.4'), ann]
    json_jar = str(sorted((cache/'org.json/json').glob('*/*/json-*.jar'))[-1])
    with tempfile.TemporaryDirectory(prefix='task-discovery-hints-') as temp:
        output = Path(temp)/'classes'
        cp = os.pathsep.join([std, ann, json_jar])
        source = tests.parent/'src/main/java/com/crawler/executor/TaskDiscoveryHints.kt'
        subprocess.run(['java', '-cp', os.pathsep.join(compiler), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                        '-no-stdlib', '-no-reflect', '-nowarn', '-jvm-target', '17', '-classpath', cp,
                        '-d', str(output), str(source), str(tests/'TaskDiscoveryHintsRegression.kt')],
                       check=True, timeout=45)
        subprocess.run(['java', '-cp', os.pathsep.join([str(output), cp]),
                        'com.crawler.executor.TaskDiscoveryHintsRegressionKt'], check=True, timeout=15)


if __name__ == '__main__':
    main()
