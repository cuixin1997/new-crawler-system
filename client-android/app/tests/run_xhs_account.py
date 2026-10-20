"""Compile production read-only identity decoder; no phone/ROOT/real account data."""
from pathlib import Path
import os,subprocess,tempfile

def main():
    tests=Path(__file__).resolve().parent
    source=tests.parent/'src/main/java/com/crawler/executor'
    cache=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
    jar=str(sorted((cache/'org.json/json').glob('*/*/json-*.jar'))[-1])
    with tempfile.TemporaryDirectory(prefix='xhs-identity-') as folder:
        subprocess.run(['javac','-encoding','UTF-8','-cp',jar,'-d',folder,
                        str(source/'XhsAccountStorage.java'),str(tests/'XhsAccountStorageRegression.java')],check=True,timeout=30)
        subprocess.run(['java','-Dfile.encoding=UTF-8','-cp',os.pathsep.join([folder,jar]),
                        'com.crawler.executor.XhsAccountStorageRegression'],check=True,timeout=15)

if __name__=='__main__':main()
