"""Compile and exercise first-run configuration in isolated temporary directories."""

import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor


REPO = Path(__file__).resolve().parents[2]
VARIABLES = ('MYSQL_DATABASE', 'MYSQL_USER', 'MYSQL_PASSWORD',
             'RABBITMQ_USER', 'RABBITMQ_PASSWORD', 'RABBITMQ_VHOST')


@unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'JDK 17 required')
class ContainerConfigurationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.build = tempfile.TemporaryDirectory()
        cls.classes = Path(cls.build.name) / 'classes'
        subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', str(cls.classes),
                        str(REPO / 'backend/framework/Json.java'),
                        str(REPO / 'deploy/linux/Configure.java')], check=True, capture_output=True)

    @classmethod
    def tearDownClass(cls):
        cls.build.cleanup()

    def invoke(self, root, values=None):
        environment = {key: value for key, value in os.environ.items() if key not in VARIABLES}
        environment.update(values or {})
        return subprocess.run(['java', '-cp', str(self.classes), 'release.Configure', str(root)],
                              env=environment, capture_output=True, text=True, encoding='utf-8')

    def test_first_start_json_escapes_credentials_and_uses_internal_hosts(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / 'data'
            mysql_secret, rabbit_secret = 'sql-"\\$字', 'mq-"\\$字'
            result = self.invoke(root, {'MYSQL_PASSWORD': mysql_secret, 'RABBITMQ_PASSWORD': rabbit_secret})
            self.assertEqual(result.returncode, 0, result.stderr)
            db = json.loads((root / 'db.json').read_text(encoding='utf-8'))
            collector = json.loads((root / 'collector.json').read_text(encoding='utf-8'))
            self.assertEqual((db['host'], db['port'], db['password']), ('mysql', 3306, mysql_secret))
            self.assertEqual((db['database'], db['user']), ('crawler', 'crawler'))
            rabbit = collector['rabbit']
            self.assertEqual((rabbit['host'], rabbit['password'], rabbit['queueMode']),
                             ('rabbitmq', rabbit_secret, 'url'))
            self.assertEqual((rabbit['username'], rabbit['virtualHost']), ('crawler', 'crawler'))
            self.assertEqual(rabbit['managementPort'], 15672)
            self.assertFalse(collector['ding']['enabled'])
            self.assertEqual(collector['limits'], [])
            self.assertNotIn(mysql_secret, result.stdout + result.stderr)
            self.assertNotIn(rabbit_secret, result.stdout + result.stderr)
            self.assertEqual({item.name for item in root.iterdir()}, {'db.json', 'collector.json'})
            if os.name != 'nt':
                self.assertEqual(root.stat().st_mode & 0o777, 0o700)
                self.assertEqual((root / 'db.json').stat().st_mode & 0o777, 0o600)
                self.assertEqual((root / 'collector.json').stat().st_mode & 0o777, 0o600)

    def test_custom_names_and_vhost_are_preserved(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / 'data'
            result = self.invoke(root, {'MYSQL_PASSWORD': 's1', 'RABBITMQ_PASSWORD': 's2',
                                       'MYSQL_DATABASE': 'platform', 'MYSQL_USER': 'application',
                                       'RABBITMQ_USER': 'publisher', 'RABBITMQ_VHOST': '/production'})
            self.assertEqual(result.returncode, 0, result.stderr)
            db = json.loads((root / 'db.json').read_text(encoding='utf-8'))
            rabbit = json.loads((root / 'collector.json').read_text(encoding='utf-8'))['rabbit']
            self.assertEqual((db['database'], db['user']), ('platform', 'application'))
            self.assertEqual((rabbit['username'], rabbit['virtualHost']), ('publisher', '/production'))

    def test_missing_either_password_creates_neither_configuration(self):
        for values, missing in (({}, 'MYSQL_PASSWORD'),
                                ({'MYSQL_PASSWORD': 'sql-secret'}, 'RABBITMQ_PASSWORD'),
                                ({'RABBITMQ_PASSWORD': 'mq-secret'}, 'MYSQL_PASSWORD')):
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary) / 'data'
                result = self.invoke(root, values)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(missing, result.stderr)
                self.assertFalse(root.exists())
                self.assertNotIn('sql-secret', result.stderr)
                self.assertNotIn('mq-secret', result.stderr)

    def test_existing_configs_are_preserved_without_environment(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            old_db, old_collector = b'{"original":"db"}\n', b'{"custom":"settings"}\n'
            (root / 'db.json').write_bytes(old_db)
            (root / 'collector.json').write_bytes(old_collector)
            result = self.invoke(root)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual((root / 'db.json').read_bytes(), old_db)
            self.assertEqual((root / 'collector.json').read_bytes(), old_collector)

    def test_partial_existing_configs_only_require_missing_file_password(self):
        for existing in ('db.json', 'collector.json'):
            with self.subTest(existing=existing), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                (root / existing).write_text('{"retained":true}', encoding='utf-8')
                values = {'RABBITMQ_PASSWORD': 'mq-secret'} if existing == 'db.json' else {'MYSQL_PASSWORD': 'sql-secret'}
                result = self.invoke(root, values)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual((root / existing).read_text(encoding='utf-8'), '{"retained":true}')
                self.assertTrue((root / 'collector.json').is_file())
                self.assertTrue((root / 'db.json').is_file())

    def test_restart_preserves_ui_edits_despite_changed_environment(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.assertEqual(self.invoke(root, {'MYSQL_PASSWORD': 'first', 'RABBITMQ_PASSWORD': 'second'}).returncode, 0)
            custom = '{"rabbit":{"enabled":false},"ding":{"enabled":false},"limits":[]}'
            (root / 'collector.json').write_text(custom, encoding='utf-8')
            old_db = (root / 'db.json').read_bytes()
            result = self.invoke(root, {'MYSQL_PASSWORD': 'changed', 'RABBITMQ_PASSWORD': 'changed'})
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual((root / 'db.json').read_bytes(), old_db)
            self.assertEqual((root / 'collector.json').read_text(encoding='utf-8'), custom)

    def test_concurrent_starts_publish_complete_json_and_remove_temporary_files(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / 'data'
            values = {'MYSQL_PASSWORD': 'sql-value', 'RABBITMQ_PASSWORD': 'mq-value'}
            with ThreadPoolExecutor(max_workers=4) as pool:
                results = list(pool.map(lambda unused: self.invoke(root, values), range(4)))
            self.assertTrue(all(result.returncode == 0 for result in results),
                            [result.stderr for result in results])
            self.assertEqual(json.loads((root / 'db.json').read_text(encoding='utf-8'))['password'], 'sql-value')
            self.assertEqual(json.loads((root / 'collector.json').read_text(encoding='utf-8'))['rabbit']['password'], 'mq-value')
            self.assertEqual({item.name for item in root.iterdir()}, {'db.json', 'collector.json'})

    def test_directory_in_place_of_config_fails_without_logging_its_path(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / 'secret-path'
            (root / 'db.json').mkdir(parents=True)
            result = self.invoke(root, {'MYSQL_PASSWORD': 'secret-value', 'RABBITMQ_PASSWORD': 'mq-value'})
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn('secret-path', result.stderr)
            self.assertNotIn('secret-value', result.stderr)
            self.assertFalse((root / 'collector.json').exists())


if __name__ == '__main__':
    unittest.main()
