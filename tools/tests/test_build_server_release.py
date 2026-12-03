"""Exercise release safety using synthetic files only; never build or touch a DB."""

import hashlib
import importlib.util
import io
from pathlib import Path, PurePosixPath
import stat
import struct
import tarfile
import tempfile
import unittest
import zipfile


SCRIPT = Path(__file__).resolve().parents[1] / 'build_server_release.py'
SPEC = importlib.util.spec_from_file_location('build_server_release', SCRIPT)
release = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(release)


REQUIRED_FILES = (
    'backend/out/App.class',
    'backend/out/release/HealthCheck.class',
    'backend/api/Site.java',
    'backend/data/db.example.json',
    'frontend/dist/index.html',
    'deploy/linux/start.sh',
    'deploy/linux/crawler.service.example',
    'docs/Linux宝塔部署.md',
    'shared/script-sdk.json',
)
DOCKER_REQUIRED_FILES = (
    'backend/out/App.class',
    'backend/out/release/HealthCheck.class',
    'backend/out/release/Configure.class',
    'backend/api/Site.java',
    'backend/data/db.example.json',
    'frontend/dist/index.html',
    'shared/script-sdk.json',
    'docs/Docker部署.md',
    'deploy/linux/Dockerfile',
    'deploy/linux/Dockerfile.dockerignore',
    'deploy/linux/compose.yaml',
    'deploy/linux/compose.stack.yaml',
    'deploy/linux/.env.example',
    'deploy/linux/nginx.conf.example',
    'deploy/linux/HealthCheck.java',
    'deploy/linux/Configure.java',
    'deploy/linux/docker-entrypoint.sh',
    'deploy/linux/README.md',
    'deploy/linux/.gitattributes',
)


def class_header(major=61):
    return struct.pack('>IHH', 0xCAFEBABE, 0, major)


def make_payload(root, mode='native'):
    for name in DOCKER_REQUIRED_FILES if mode == 'docker' else REQUIRED_FILES:
        target = root / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(class_header() if name.endswith('.class') else b'fixture\n')
    return root


def snapshot_bytes(name, body=b'fixture', mode=stat.S_IFREG | 0o644):
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, 'w') as archive:
        entry = zipfile.ZipInfo(name)
        # ZipInfo normalizes the Windows separator during construction. Keep the
        # raw central-directory filename so this fixture exercises a real bad ZIP.
        entry.filename = name
        entry.create_system = 3
        entry.external_attr = mode << 16
        archive.writestr(entry, body)
    return stream.getvalue()


class SnapshotSafetyTests(unittest.TestCase):
    def test_extracts_regular_snapshot_file(self):
        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / 'snapshot'
            release.extract_snapshot(snapshot_bytes('backend/App.java'), destination)
            self.assertEqual((destination / 'backend/App.java').read_bytes(), b'fixture')

    def test_rejects_unsafe_snapshot_paths_before_extracting(self):
        names = (
            '../outside.txt', 'backend/../../outside.txt', '/absolute.txt',
            r'backend\App.java', r'..\outside.txt',
            'C:/outside.txt', 'backend/name:stream.java',
        )
        for name in names:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as temporary:
                destination = Path(temporary) / 'snapshot'
                with self.assertRaises(ValueError):
                    release.extract_snapshot(snapshot_bytes(name), destination)
                self.assertFalse(destination.exists(), 'Rejected snapshot must not be extracted')

    def test_rejects_symbolic_link_without_creating_it(self):
        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / 'snapshot'
            archive = snapshot_bytes('backend/link', b'../../outside', stat.S_IFLNK | 0o777)
            with self.assertRaises(ValueError):
                release.extract_snapshot(archive, destination)
            self.assertFalse(destination.exists())

    def test_valid_entry_before_unsafe_entry_is_not_partially_extracted(self):
        stream = io.BytesIO()
        with zipfile.ZipFile(stream, 'w') as archive:
            archive.writestr('backend/App.java', b'fixture')
            archive.writestr('../outside', b'unsafe')
        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / 'snapshot'
            with self.assertRaises(ValueError):
                release.extract_snapshot(stream.getvalue(), destination)
            self.assertFalse(destination.exists())


class RuntimeAllowlistTests(unittest.TestCase):
    def test_allows_required_runtime_and_maintenance_files(self):
        names = REQUIRED_FILES + (
            'backend/App.java', 'backend/framework/Db.java',
            'backend/out/framework/Db$Exec.class', 'backend/README.md',
            'frontend/dist/assets/index-abcd.js', 'frontend/dist/assets/index-abcd.css',
            'deploy/linux/.gitattributes',
            'deploy/linux/HealthCheck.java', 'deploy/linux/README.md',
            'README.md', 'RELEASE.json', 'SHA256SUMS',
        )
        for name in names:
            with self.subTest(name=name):
                self.assertTrue(release.allowed_runtime_path(PurePosixPath(name)))

    def test_native_bundle_rejects_docker_and_nginx_templates(self):
        names = (
            'deploy/linux/Dockerfile', 'deploy/linux/Dockerfile.dockerignore',
            'deploy/linux/compose.yaml', 'deploy/linux/.env.example',
            'deploy/linux/nginx.conf.example',
        )
        for name in names:
            with self.subTest(name=name):
                self.assertFalse(release.allowed_runtime_path(PurePosixPath(name)))

    def test_rejects_credentials_logs_local_tools_and_unbuilt_sources(self):
        names = (
            'backend/data/db.json', 'backend/data/collector.json',
            'backend/data/auth.json', 'backend/data/auth.json.bak',
            'backend/data/backend.lock', 'backend/out/background-service/stdout.log',
            'backend/out/background-service/stderr.log', 'zcode.json',
            '.codex/config.toml', 'deploy/linux/.env', 'deploy/linux/server.pem',
            'frontend/.env', 'frontend/node_modules/library/index.js',
            'client-android/app/build/outputs/apk/debug/app-debug.apk',
            'backend/out/backup.apk', 'backend/out/runtime.json', 'frontend/src/App.jsx',
        )
        for name in names:
            with self.subTest(name=name):
                self.assertFalse(release.allowed_runtime_path(PurePosixPath(name)))

    def test_dist_cannot_smuggle_non_runtime_sensitive_or_binary_artifacts(self):
        names = (
            'frontend/dist/db.json', 'frontend/dist/collector.json',
            'frontend/dist/auth.json', 'frontend/dist/backend.lock',
            'frontend/dist/executor.log', 'frontend/dist/zcode.json',
            'frontend/dist/server.pem', 'frontend/dist/app-debug.apk',
            'frontend/dist/node_modules/library/index.js',
        )
        for name in names:
            with self.subTest(name=name):
                self.assertFalse(release.allowed_runtime_path(PurePosixPath(name)))


class PayloadVerificationTests(unittest.TestCase):
    def test_complete_synthetic_java17_payload_passes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = make_payload(Path(temporary))
            files = release.verify_payload(root)
            self.assertEqual({path.relative_to(root).as_posix() for path in files}, set(REQUIRED_FILES))

    def test_each_required_file_is_mandatory(self):
        for name in REQUIRED_FILES:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as temporary:
                root = make_payload(Path(temporary))
                (root / name).unlink()
                with self.assertRaisesRegex(RuntimeError, 'Missing release file'):
                    release.verify_payload(root)

    def test_rejects_java18_and_later_classes(self):
        for major in (62, 65, 255):
            with self.subTest(major=major), tempfile.TemporaryDirectory() as temporary:
                root = make_payload(Path(temporary))
                (root / 'backend/out/App.class').write_bytes(class_header(major))
                with self.assertRaisesRegex(RuntimeError, 'Not Java 17 compatible'):
                    release.verify_payload(root)

    def test_rejects_invalid_class_magic(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = make_payload(Path(temporary))
            (root / 'backend/out/App.class').write_bytes(b'notclass')
            with self.assertRaisesRegex(RuntimeError, 'Not Java 17 compatible'):
                release.verify_payload(root)

    def test_rejects_truncated_class_headers(self):
        for size in range(8):
            with self.subTest(size=size), tempfile.TemporaryDirectory() as temporary:
                root = make_payload(Path(temporary))
                (root / 'backend/out/App.class').write_bytes(class_header()[:size])
                with self.assertRaisesRegex(RuntimeError, 'Not Java 17 compatible'):
                    release.verify_payload(root)

    def test_rejects_unexpected_file_even_with_required_files_present(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = make_payload(Path(temporary))
            (root / 'backend/data/db.json').write_text('{}', encoding='utf-8')
            with self.assertRaisesRegex(RuntimeError, 'Unexpected release file'):
                release.verify_payload(root)

    def test_native_payload_rejects_docker_and_nginx_templates(self):
        names = (
            'deploy/linux/Dockerfile', 'deploy/linux/Dockerfile.dockerignore',
            'deploy/linux/compose.yaml', 'deploy/linux/.env.example',
            'deploy/linux/nginx.conf.example',
        )
        for name in names:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as temporary:
                root = make_payload(Path(temporary))
                (root / name).write_text('excluded fixture\n', encoding='utf-8')
                with self.assertRaisesRegex(RuntimeError, 'Unexpected release file'):
                    release.verify_payload(root)


class DockerPayloadTests(unittest.TestCase):
    def test_required_docker_payload_is_allowed(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = make_payload(Path(temporary), 'docker')
            files = release.verify_payload(root, 'docker')
            self.assertEqual({path.relative_to(root).as_posix() for path in files}, set(DOCKER_REQUIRED_FILES))

    def test_each_required_docker_file_is_mandatory(self):
        for name in DOCKER_REQUIRED_FILES:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as temporary:
                root = make_payload(Path(temporary), 'docker')
                (root / name).unlink()
                with self.assertRaisesRegex(RuntimeError, 'Missing release file'):
                    release.verify_payload(root, 'docker')

    def test_docker_allowlist_rejects_real_configuration_and_native_files(self):
        names = (
            'backend/data/db.json', 'backend/data/collector.json', 'backend/data/auth.json',
            'backend/data/auth.json.bak', 'backend/data/backend.lock', 'deploy/linux/.env',
            'deploy/linux/server.key', 'deploy/linux/start.sh', 'deploy/linux/crawler.service.example',
            'docs/Linux宝塔部署.md', 'zcode.json', '.codex/config.toml',
            'frontend/.env', 'frontend/dist/db.json', 'backend/out/server.log',
            'frontend/node_modules/library/index.js', 'backend/out/backup.apk',
        )
        for name in names:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as temporary:
                self.assertFalse(release.allowed_runtime_path(PurePosixPath(name), 'docker'))
                root = make_payload(Path(temporary), 'docker')
                target = root / name
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text('private fixture\n', encoding='utf-8')
                with self.assertRaisesRegex(RuntimeError, 'Unexpected release file'):
                    release.verify_payload(root, 'docker')

    def test_docker_bundle_still_rejects_unsupported_java_classes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = make_payload(Path(temporary), 'docker')
            (root / 'backend/out/App.class').write_bytes(class_header(65))
            with self.assertRaisesRegex(RuntimeError, 'Not Java 17 compatible'):
                release.verify_payload(root, 'docker')

    def test_copy_selects_docker_templates_without_private_configuration(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            stage = make_payload(directory / 'stage', 'docker')
            for name in ('backend/framework/Db.java', 'backend/App.java', 'backend/README.md',
                         'backend/data/db.json', 'deploy/linux/.env', 'deploy/linux/start.sh',
                         'deploy/linux/crawler.service.example'):
                target = stage / name
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text('fixture\n', encoding='utf-8')
            output = directory / 'output'
            release.copy_payload(stage, output, 'docker')
            release.verify_payload(output, 'docker')
            self.assertTrue((output / 'deploy/linux/.env.example').is_file())
            self.assertFalse((output / 'backend/data/db.json').exists())
            self.assertFalse((output / 'deploy/linux/.env').exists())
            self.assertFalse((output / 'deploy/linux/start.sh').exists())

    def test_docker_archives_keep_templates_and_checksums_without_native_launcher(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            root = make_payload(directory / 'crawler-server-docker-fixture', 'docker')
            files = release.verify_payload(root, 'docker')
            checksums = ''.join(f'{release.sha256(path)}  {path.relative_to(root).as_posix()}\n' for path in files)
            (root / 'SHA256SUMS').write_text(checksums, encoding='utf-8', newline='\n')
            zip_path, tar_path = directory / 'docker.zip', directory / 'docker.tar.gz'
            release.write_archives(root, zip_path, tar_path)
            with zipfile.ZipFile(zip_path) as zipped, tarfile.open(tar_path, 'r:gz') as tarred:
                names = {entry.filename.rstrip('/') for entry in zipped.infolist()}
                self.assertEqual(names, {entry.name.rstrip('/') for entry in tarred.getmembers()})
                self.assertNotIn(f'{root.name}/deploy/linux/start.sh', names)
                self.assertNotIn(f'{root.name}/deploy/linux/.env', names)
                for name in DOCKER_REQUIRED_FILES:
                    member = f'{root.name}/{name}'
                    self.assertIn(member, names)
                    expected_mode = 0o755 if name.endswith('.sh') else 0o644
                    self.assertEqual(stat.S_IMODE(zipped.getinfo(member).external_attr >> 16), expected_mode)
                    with tarred.extractfile(member) as stream:
                        self.assertEqual(zipped.read(member), stream.read())
                self.assertEqual(zipped.read(f'{root.name}/SHA256SUMS').decode('utf-8'), checksums)


class ArchiveContractTests(unittest.TestCase):
    def test_archives_share_root_contents_checksums_and_shell_modes(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            root = make_payload(directory / 'crawler-server-fixture')
            files = release.verify_payload(root)
            expected_checksums = {
                path.relative_to(root).as_posix(): hashlib.sha256(path.read_bytes()).hexdigest()
                for path in files
            }
            checksum_text = ''.join(f'{digest}  {name}\n' for name, digest in sorted(expected_checksums.items()))
            (root / 'SHA256SUMS').write_text(checksum_text, encoding='utf-8', newline='\n')
            zip_path, tar_path = directory / 'release.zip', directory / 'release.tar.gz'
            release.write_archives(root, zip_path, tar_path)
            with zipfile.ZipFile(zip_path) as zipped, tarfile.open(tar_path, 'r:gz') as tarred:
                zip_names = {entry.filename.rstrip('/') for entry in zipped.infolist()}
                tar_names = {entry.name.rstrip('/') for entry in tarred.getmembers()}
                self.assertEqual(zip_names, tar_names)
                self.assertEqual({name.split('/')[0] for name in zip_names}, {root.name})
                script_name = f'{root.name}/deploy/linux/start.sh'
                zip_script = zipped.getinfo(script_name)
                self.assertEqual(stat.S_IMODE(zip_script.external_attr >> 16), 0o755)
                self.assertEqual(tarred.getmember(script_name).mode, 0o755)
                source_name = f'{root.name}/backend/api/Site.java'
                self.assertEqual(stat.S_IMODE(zipped.getinfo(source_name).external_attr >> 16), 0o644)
                self.assertEqual(tarred.getmember(source_name).mode, 0o644)
                checksum_name = f'{root.name}/SHA256SUMS'
                zip_checksums = zipped.read(checksum_name).decode('utf-8')
                with tarred.extractfile(checksum_name) as stream:
                    tar_checksums = stream.read().decode('utf-8')
                self.assertEqual(zip_checksums, checksum_text)
                self.assertEqual(tar_checksums, checksum_text)
                for line in zip_checksums.splitlines():
                    digest, name = line.split('  ', 1)
                    member = f'{root.name}/{name}'
                    self.assertEqual(hashlib.sha256(zipped.read(member)).hexdigest(), digest)
                    with tarred.extractfile(member) as stream:
                        self.assertEqual(hashlib.sha256(stream.read()).hexdigest(), digest)
            self.assertEqual(release.sha256(zip_path), hashlib.sha256(zip_path.read_bytes()).hexdigest())


if __name__ == '__main__':
    unittest.main()
