"""Production limiter JVM seams plus real SQLite schema constraints; never touches a device."""
from pathlib import Path
import os,re,sqlite3,subprocess,tempfile

def main():
    tests=Path(__file__).resolve().parent
    client=tests.parents[1]
    source=tests.parent/'src/main/java/com/crawler/executor'
    version=re.search(r'^kotlin\s*=\s*"([^"]+)"',(client/'gradle/libs.versions.toml').read_text(),re.M).group(1)
    cache=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
    def jar(group,artifact,version):return str(next((cache/group/artifact/version).glob(f'*/{artifact}-{version}.jar')))
    std=jar('org.jetbrains.kotlin','kotlin-stdlib',version);ann=jar('org.jetbrains','annotations','13.0')
    compiler=[jar('org.jetbrains.kotlin','kotlin-compiler-embeddable',version),std,
        jar('org.jetbrains.kotlin','kotlin-script-runtime',version),jar('org.jetbrains.kotlin','kotlin-reflect','1.6.10'),
        jar('org.jetbrains.kotlin','kotlin-daemon-embeddable',version),jar('org.jetbrains.intellij.deps','trove4j','1.0.20200330'),
        jar('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.6.4'),ann]
    json_jar=str(sorted((cache/'org.json/json').glob('*/*/json-*.jar'))[-1])
    with tempfile.TemporaryDirectory(prefix='request-limits-') as temporary:
        out=Path(temporary)/'classes';out.mkdir()
        subprocess.run(['javac','-encoding','UTF-8','-d',str(out),str(source/'RequestLimitMath.java')],check=True,timeout=30)
        cp=os.pathsep.join([str(out),std,ann,json_jar])
        subprocess.run(['java','-cp',os.pathsep.join(compiler),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-nowarn','-jvm-target','17','-classpath',cp,'-d',str(out),str(source/'RequestLimiter.kt'),str(tests/'RequestLimiterRegression.kt'),*map(str,(tests/'request_limiter_stubs').glob('*.kt'))],check=True,timeout=60)
        subprocess.run(['java','-cp',cp,'com.crawler.executor.RequestLimiterRegressionKt'],check=True,timeout=20)
        db=sqlite3.connect(':memory:')
        statements=re.findall(r'db\.execSQL\("(CREATE [^"]+)"\)',(source/'RequestLimiter.kt').read_text(encoding='utf-8'))
        for statement in statements:db.execute(statement)
        db.execute('INSERT INTO events VALUES (?,?,?,?)',('id-1','app','binding',1))
        db.execute('INSERT OR IGNORE INTO events VALUES (?,?,?,?)',('id-1','app','binding',1))
        assert db.execute('SELECT COUNT(*) FROM events').fetchone()[0]==1
        db.execute('INSERT INTO counts VALUES (?,?,?,?)',('app','account','2026-10-19',3))
        try:db.execute('INSERT INTO counts VALUES (?,?,?,?)',('app','account','2026-10-19',0))
        except sqlite3.IntegrityError:pass
        else:raise AssertionError('quota uniqueness missing')
        print(f'PASS: {len(statements)} production SQLite DDL statements, durable event and account/day uniqueness')

if __name__=='__main__':main()
