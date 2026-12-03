"""Run the source-deployment environment initializer in temporary repositories."""

from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


REPO = Path(__file__).resolve().parents[2]
GIT_BASH = Path('C:/Program Files/Git/bin/bash.exe')
SHELL = shutil.which('sh') or (str(GIT_BASH) if GIT_BASH.is_file() else None)


@unittest.skipUnless(SHELL, 'POSIX shell required')
class SourceEnvironmentTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name) / 'repo with spaces'
        self.script = self.root / 'deploy/docker/init-env.sh'
        self.script.parent.mkdir(parents=True)
        shutil.copy2(REPO / 'deploy/docker/init-env.sh', self.script)
        self.cwd = Path(self.temporary.name) / 'different working directory'
        self.cwd.mkdir()

    def tearDown(self):
        self.temporary.cleanup()

    def invoke(self, environment=None, tools_directory=None):
        env = os.environ.copy()
        env.update(environment or {})
        arguments = [SHELL, self.script.as_posix()]
        if tools_directory is not None:
            # Bash adds system paths during Windows startup; prepend test tools
            # afterwards using positional arguments, without shell interpolation.
            arguments = [SHELL, '-c',
                         'PATH="$(CDPATH= cd "$1" && pwd):$PATH"; export PATH; . "$2"',
                         self.script.as_posix(), tools_directory.as_posix(), self.script.as_posix()]
        return subprocess.run(arguments, cwd=self.cwd, env=env,
                              capture_output=True, text=True, encoding='utf-8')

    def read_settings(self):
        return dict(line.split('=', 1) for line in (self.root / '.env').read_text(encoding='utf-8').splitlines()
                    if line and not line.startswith('#'))

    def test_first_run_generates_independent_passwords_without_logging_them(self):
        result = self.invoke()
        self.assertEqual(result.returncode, 0, result.stderr)
        settings = self.read_settings()
        passwords = [settings[key] for key in ('MYSQL_ROOT_PASSWORD', 'MYSQL_PASSWORD', 'RABBITMQ_PASSWORD')]
        self.assertEqual(len(set(passwords)), 3)
        for secret in passwords:
            self.assertRegex(secret, r'^[0-9a-f]{64}$')
            self.assertNotIn(secret, result.stdout + result.stderr)
        self.assertEqual({key: value for key, value in settings.items() if key not in
                          {'MYSQL_ROOT_PASSWORD', 'MYSQL_PASSWORD', 'RABBITMQ_PASSWORD'}}, {
                              'MYSQL_DATABASE': 'crawler', 'MYSQL_USER': 'crawler',
                              'RABBITMQ_USER': 'crawler', 'RABBITMQ_VHOST': 'crawler',
                              'CRAWLER_BIND_IP': '0.0.0.0', 'CRAWLER_HTTP_PORT': '8080'})
        self.assertFalse((self.cwd / '.env').exists())
        self.assertEqual(list(self.root.glob('.env-init.*')), [])
        if os.name != 'nt':
            self.assertEqual((self.root / '.env').stat().st_mode & 0o777, 0o600)

    def test_existing_file_is_preserved_byte_for_byte(self):
        original = b'# custom\r\nMYSQL_PASSWORD="a$\\b"\r\n\xff'
        (self.root / '.env').write_bytes(original)
        result = self.invoke()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.root / '.env').read_bytes(), original)
        self.assertEqual(result.stdout.strip(), 'Kept existing .env')
        self.assertNotIn('a$', result.stdout + result.stderr)

    def test_directory_is_rejected_without_writing_inside(self):
        (self.root / '.env').mkdir()
        result = self.invoke()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(list((self.root / '.env').iterdir()), [])
        self.assertEqual(list(self.root.glob('.env-init.*')), [])

    @unittest.skipIf(os.name == 'nt', 'Windows symlink creation may require administrator privileges')
    def test_symbolic_links_and_dangling_links_are_rejected(self):
        for dangling in (False, True):
            with self.subTest(dangling=dangling):
                outside = self.cwd / 'private.env'
                if not dangling:
                    outside.write_bytes(b'original')
                (self.root / '.env').symlink_to(outside)
                try:
                    result = self.invoke()
                    self.assertNotEqual(result.returncode, 0)
                    if not dangling:
                        self.assertEqual(outside.read_bytes(), b'original')
                    else:
                        self.assertFalse(outside.exists())
                finally:
                    (self.root / '.env').unlink()
                    outside.unlink(missing_ok=True)

    def test_concurrent_initializers_publish_one_complete_environment(self):
        with ThreadPoolExecutor(max_workers=5) as pool:
            results = list(pool.map(lambda unused: self.invoke(), range(5)))
        self.assertTrue(all(result.returncode == 0 for result in results), [result.stderr for result in results])
        self.assertEqual(sum('Created .env' in result.stdout for result in results), 1)
        settings = self.read_settings()
        self.assertEqual(len(settings), 9)
        for key in ('MYSQL_ROOT_PASSWORD', 'MYSQL_PASSWORD', 'RABBITMQ_PASSWORD'):
            self.assertRegex(settings[key], r'^[0-9a-f]{64}$')
        self.assertEqual(list(self.root.glob('.env-init.*')), [])

    def test_random_failure_or_short_output_does_not_create_environment(self):
        stub_dir = Path(self.temporary.name) / 'stub-tools'
        stub_dir.mkdir()
        stub = stub_dir / 'od'
        for body in ('exit 1\n', "printf ' 00 11\\n'\n"):
            with self.subTest(body=body):
                stub.write_text('#!/bin/sh\n' + body, encoding='utf-8', newline='\n')
                stub.chmod(0o755)
                result = self.invoke(tools_directory=stub_dir)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((self.root / '.env').exists())
                self.assertEqual(list(self.root.glob('.env-init.*')), [])

    def test_script_has_lf_newlines_and_valid_shell_syntax(self):
        self.assertNotIn(b'\r', self.script.read_bytes())
        result = subprocess.run([SHELL, '-n', self.script.as_posix()], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)


if __name__ == '__main__':
    unittest.main()
