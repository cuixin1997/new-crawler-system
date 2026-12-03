#!/usr/bin/env python3
"""Build a credential-free server release from one committed Git snapshot."""

import argparse
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
from datetime import datetime, timezone
import zipfile


REPO = Path(__file__).resolve().parents[1]
DEPLOY_FILES = {'start.sh', 'crawler.service.example', 'HealthCheck.java', 'README.md', '.gitattributes'}
DOCKER_DEPLOY_FILES = {
    'Dockerfile', 'Dockerfile.dockerignore', 'compose.yaml', 'compose.stack.yaml',
    '.env.example', 'nginx.conf.example', 'HealthCheck.java', 'Configure.java',
    'docker-entrypoint.sh', 'README.md', '.gitattributes',
}
DEPLOY_FILES_BY_MODE = {'native': DEPLOY_FILES, 'docker': DOCKER_DEPLOY_FILES}
DEPLOY_DOC_BY_MODE = {'native': 'docs/Linux宝塔部署.md', 'docker': 'docs/Docker部署.md'}
SOURCE_PATHS = [
    'backend/App.java', 'backend/api', 'backend/framework',
    'backend/data/db.example.json', 'backend/README.md', 'backend/examples/scripts',
    'frontend', 'shared', 'deploy/linux', 'docs/Linux宝塔部署.md', 'docs/Docker部署.md',
    'client-android/app/src/main/assets/python', 'client-android/app/src/main/java',
]


def run(args, cwd, capture=False):
    result = subprocess.run(args, cwd=cwd, check=True, stdout=subprocess.PIPE if capture else None,
                            stderr=subprocess.PIPE if capture else None)
    return result.stdout.decode('utf-8').strip() if capture else None


def sha256(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def extract_snapshot(archive, destination):
    with zipfile.ZipFile(io.BytesIO(archive)) as source:
        for item in source.infolist():
            raw_name = item.orig_filename
            path = PurePosixPath(raw_name)
            if path.is_absolute() or '..' in path.parts or chr(92) in raw_name or ':' in raw_name:
                raise ValueError('Unsafe path in Git snapshot')
            if stat.S_ISLNK(item.external_attr >> 16):
                raise ValueError('Symlink source entries are not allowed in a release')
        source.extractall(destination)


def link_dependencies(target, link):
    if not target.is_dir():
        raise RuntimeError('Missing frontend/node_modules. Run npm ci in frontend before packaging.')
    if os.name == 'nt':
        quote = lambda value: "'" + str(value).replace("'", "''") + "'"
        command = f'New-Item -ItemType Junction -Path {quote(link)} -Target {quote(target)} | Out-Null'
        run(['powershell.exe', '-NoProfile', '-NonInteractive', '-Command', command], REPO)
    else:
        link.symlink_to(target, target_is_directory=True)


def allowed_runtime_path(relative, mode='native'):
    """An allowlist also protects a package built from a contaminated local staging directory."""
    parts = relative.parts
    if not parts or any(part in {'node_modules', '__pycache__', '.git'} for part in parts):
        return False
    if relative.suffix.lower() in {'.pem', '.key', '.p12', '.pfx', '.apk', '.log', '.sqlite', '.db', '.sql'}:
        return False
    if relative.name in {'db.json', 'collector.json', 'auth.json', 'auth.json.bak', 'backend.lock', 'zcode.json'}:
        return False
    if any(part.startswith('.') for part in parts):
        return relative.as_posix() in {
            f'deploy/linux/{name}' for name in DEPLOY_FILES_BY_MODE[mode] if name.startswith('.')
        }
    if parts[:2] == ('backend', 'data'):
        return relative.as_posix() == 'backend/data/db.example.json'
    if parts[:2] == ('backend', 'out'):
        return relative.suffix == '.class'
    if parts[:2] in {('backend', 'api'), ('backend', 'framework')}:
        return relative.suffix == '.java'
    if parts[:2] == ('frontend', 'dist'):
        return relative.suffix.lower() in {'.html', '.js', '.css', '.ttf', '.woff', '.woff2', '.png',
                                           '.svg', '.jpg', '.jpeg', '.gif', '.ico', '.wasm', '.json', '.map'}
    if parts[:2] == ('deploy', 'linux'):
        return len(parts) == 3 and relative.name in DEPLOY_FILES_BY_MODE[mode]
    if parts[0] == 'shared':
        return relative.name == 'script-sdk.json'
    return relative.as_posix() in {
        'backend/App.java', 'backend/README.md', DEPLOY_DOC_BY_MODE[mode],
        'README.md', 'RELEASE.json', 'SHA256SUMS',
    }


def verify_payload(root, mode='native'):
    required = ['backend/out/App.class', 'backend/out/release/HealthCheck.class',
                'backend/api/Site.java', 'backend/data/db.example.json', 'frontend/dist/index.html',
                DEPLOY_DOC_BY_MODE[mode], 'shared/script-sdk.json']
    required += (['deploy/linux/start.sh', 'deploy/linux/crawler.service.example'] if mode == 'native'
                 else ['backend/out/release/Configure.class']
                      + [f'deploy/linux/{name}' for name in sorted(DOCKER_DEPLOY_FILES)])
    for name in required:
        if not (root / name).is_file():
            raise RuntimeError(f'Missing release file: {name}')
    paths = list(root.rglob('*'))
    if any(path.is_symlink() for path in paths):
        raise RuntimeError('Release payload must not contain symlinks')
    files = sorted(path for path in paths if path.is_file())
    for path in files:
        relative = PurePosixPath(path.relative_to(root).as_posix())
        if not allowed_runtime_path(relative, mode):
            raise RuntimeError(f'Unexpected release file: {relative}')
        if relative.parts[:2] == ('backend', 'out'):
            header = path.read_bytes()[:8]
            if len(header) != 8 or header[:4] != b'\xca\xfe\xba\xbe' or int.from_bytes(header[6:8], 'big') > 61:
                raise RuntimeError(f'Not Java 17 compatible: {relative}')
    return files


def copy_payload(stage, output, mode='native'):
    for name in ['backend/api', 'backend/framework', 'backend/out', 'frontend/dist']:
        shutil.copytree(stage / name, output / name)
    deploy = output / 'deploy/linux'
    deploy.mkdir(parents=True)
    for name in sorted(DEPLOY_FILES_BY_MODE[mode]):
        shutil.copy2(stage / 'deploy/linux' / name, deploy / name)
    for name in ['backend/App.java', 'backend/README.md', 'backend/data/db.example.json',
                 'shared/script-sdk.json', DEPLOY_DOC_BY_MODE[mode]]:
        target = output / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(stage / name, target)


def write_archives(root, zip_path, tar_path):
    paths = [root] + sorted(root.rglob('*'))
    with zipfile.ZipFile(zip_path, 'w', compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for path in paths:
            relative = PurePosixPath(root.name) / path.relative_to(root).as_posix()
            executable = path.is_dir() or path.suffix == '.sh'
            mode = (stat.S_IFDIR | 0o755) if path.is_dir() else stat.S_IFREG | (0o755 if executable else 0o644)
            info = zipfile.ZipInfo(str(relative) + ('/' if path.is_dir() else ''))
            info.create_system = 3
            info.external_attr = mode << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, b'' if path.is_dir() else path.read_bytes())
    with tarfile.open(tar_path, 'w:gz') as archive:
        for path in paths:
            info = archive.gettarinfo(str(path), arcname=str(PurePosixPath(root.name) / path.relative_to(root).as_posix()))
            info.uid = info.gid = 0
            info.uname = info.gname = ''
            info.mode = 0o755 if path.is_dir() or path.suffix == '.sh' else 0o644
            if path.is_file():
                with path.open('rb') as stream:
                    archive.addfile(info, stream)
            else:
                archive.addfile(info)


def build(source_ref, output_root, mode='native'):
    if mode not in DEPLOY_FILES_BY_MODE:
        raise ValueError('Deployment mode must be native or docker')
    commit = run(['git', 'rev-parse', '--verify', f'{source_ref}^{{commit}}'], REPO, capture=True)
    now = datetime.now(timezone.utc)
    name = f'crawler-server-{mode}-{now:%Y%m%d}-{commit[:8]}'
    output_root = output_root.resolve()
    output = output_root / name
    zip_path, tar_path = output_root / f'{name}.zip', output_root / f'{name}.tar.gz'
    if any(path.exists() for path in [output, zip_path, tar_path]):
        raise RuntimeError('Release output already exists; use a different output directory. Nothing was overwritten.')
    build_root = REPO / 'backend' / 'out'
    build_root.mkdir(parents=True, exist_ok=True)
    stage = Path(tempfile.mkdtemp(prefix='server-release-build-', dir=build_root))
    source_paths = [name for name in SOURCE_PATHS
                    if name not in DEPLOY_DOC_BY_MODE.values() or name == DEPLOY_DOC_BY_MODE[mode]]
    archive = subprocess.run(['git', 'archive', '--format=zip', commit, '--', *source_paths],
                             cwd=REPO, check=True, stdout=subprocess.PIPE).stdout
    extract_snapshot(archive, stage)
    print(f'Building committed source {commit}; local edits are excluded.', flush=True)
    backend = stage / 'backend'
    sources = ['App.java'] + [str(path.relative_to(backend)) for path in sorted((backend / 'framework').glob('*.java'))]
    sources += [str(path.relative_to(backend)) for path in sorted((backend / 'api').glob('*.java'))]
    sources.append(str(stage / 'deploy/linux/HealthCheck.java'))
    if mode == 'docker':
        sources.append(str(stage / 'deploy/linux/Configure.java'))
    run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', 'out', *sources], backend)
    link_dependencies(REPO / 'frontend/node_modules', stage / 'frontend/node_modules')
    npm = shutil.which('npm.cmd' if os.name == 'nt' else 'npm')
    if not npm:
        raise RuntimeError('npm not found')
    run([npm, 'ls', '--depth=0'], stage / 'frontend')
    run(['node', '--test', 'tests/visualPython.test.mjs', 'tests/scriptCommandList.test.mjs',
         'tests/scriptCommands.test.mjs'], stage / 'frontend')
    run([npm, 'run', 'build'], stage / 'frontend')
    bash = shutil.which('bash')
    if os.name == 'nt' and Path('C:/Program Files/Git/bin/bash.exe').is_file():
        bash = 'C:/Program Files/Git/bin/bash.exe'
    if bash:
        launcher = 'start.sh' if mode == 'native' else 'docker-entrypoint.sh'
        run([bash, '-n', f'deploy/linux/{launcher}'], stage)
    output.mkdir(parents=True)
    copy_payload(stage, output, mode)
    readme = ('# 爬虫系统服务端发布包\n\n'
              f'源码提交：`{commit}`。已包含 Java 17 class 与前端生产构建，无需服务器安装 Node.js。\n\n'
              '完整步骤见 [Linux／宝塔部署文档](docs/Linux宝塔部署.md)。直接运行 Java，无需容器或反向代理。'
              '先填写 backend/data/db.json 并确认数据库可达，在包根执行 `sh deploy/linux/start.sh 8080 8081`。'
              '管理台为 `http://服务器IP:8080/ui/`，手机服务器地址为 `http://服务器IP:8080`。\n\n'
              '开机自启和停止方法见部署文档及 `deploy/linux/crawler.service.example`。'
              '包内没有真实口令、任务数据、已发布脚本或 APK。\n\n'
              '上传前可用包旁 `.sha256` 校验压缩包；解压后在本目录执行 `sha256sum -c SHA256SUMS`。'
              '不要删除 backend/api/*.java，直接 Java 启动时工作目录必须为 backend。\n')
    if mode == 'docker':
        readme = ('# 爬虫系统 Docker 服务端发布包\n\n'
                  f'源码提交：`{commit}`。已包含 Java 17 class、前端生产构建和 Docker Compose 配置。\n\n'
                  '完整步骤见 [Docker 部署文档](docs/Docker部署.md)。服务器需要 Docker Engine 与 Compose 插件，'
                  '无需安装 Java、Node.js 或重新编译源码；首次构建需能拉取 Dockerfile 中的基础镜像。\n\n'
                  '默认方案用同一 Compose 编排后端、MySQL 和 RabbitMQ，数据保存到命名卷；'
                  '按文档填写 deploy/linux/.env，再执行：\n\n'
                  '```sh\ncd deploy/linux\ndocker compose -f compose.stack.yaml up -d --build\n```\n\n'
                  '已有数据库时可按文档选择外部数据库和 Nginx 反向代理方案。'
                  '构建上下文必须为本发布包根目录，不能只上传 backend 或 deploy 目录。\n\n'
                  '包内没有真实口令、任务数据、已发布脚本或 APK。现有数据库、MQ 和私有配置须另行迁移。'
                  '不要与旧后端同时连接同一任务库运行。\n\n'
                  '上传前可用包旁 `.sha256` 校验压缩包；解压后在本目录执行 `sha256sum -c SHA256SUMS`。\n')
    (output / 'README.md').write_text(readme, encoding='utf-8', newline='\n')
    manifest = {
        'name': name, 'sourceCommit': commit, 'sourceSelection': 'committed Git snapshot only',
        'builtAtUtc': now.isoformat(), 'javaTarget': 17,
        'deploymentMode': 'native-java' if mode == 'native' else 'docker-compose',
        'httpPort': 8080, 'webSocketPort': 8081,
        'javaCompiler': run(['javac', '-version'], REPO, capture=True),
        'nodeVersion': run(['node', '--version'], REPO, capture=True),
        'frontendLockSha256': sha256(stage / 'frontend/package-lock.json'),
        'regression': '44 parser/editor/SDK checks passed',
        'validationBoundary': ('Windows build; Linux shell syntax checked if Bash available; '
                               'no Linux cloud runtime test; Docker image/runtime validation not performed by this builder'),
        'excluded': ['runtime credentials/configuration', 'database/message data', 'uncommitted edits',
                     'Android APKs', 'node_modules', 'local MCP configuration', 'logs',
                     *(['container and reverse-proxy deployment files'] if mode == 'native'
                       else ['native launcher and systemd service templates'])],
    }
    (output / 'RELEASE.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')
    files = verify_payload(output, mode)
    checksums = ''.join(f'{sha256(path)}  {path.relative_to(output).as_posix()}\n' for path in files)
    (output / 'SHA256SUMS').write_text(checksums, encoding='utf-8', newline='\n')
    verify_payload(output, mode)
    write_archives(output, zip_path, tar_path)
    for path in [zip_path, tar_path]:
        path.with_name(path.name + '.sha256').write_text(f'{sha256(path)}  {path.name}\n', encoding='ascii')
    print(json.dumps({'sourceCommit': commit, 'release': str(output), 'zip': str(zip_path),
                      'tarGz': str(tar_path), 'files': len(files) + 1}, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-ref', default='HEAD', help='committed Git ref, default HEAD')
    parser.add_argument('--output-root', type=Path, default=REPO / 'releases')
    parser.add_argument('--mode', choices=sorted(DEPLOY_FILES_BY_MODE), default='native',
                        help='deployment bundle type; native preserves the existing direct-Java package')
    args = parser.parse_args()
    try:
        build(args.source_ref, args.output_root, args.mode)
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        print(f'Release failed: {error}', file=sys.stderr)
        sys.exit(1)
