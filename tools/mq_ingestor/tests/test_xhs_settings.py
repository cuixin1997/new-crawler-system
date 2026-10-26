"""Offline local-settings checks using temporary files and synthetic credentials."""
from __future__ import annotations

import base64
import copy
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import xhs_settings


class XhsLocalSettingsTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix="xhs-settings-test-")
        self.addCleanup(self.directory.cleanup)
        self.path = Path(self.directory.name) / "settings.json"
        self.data = {
            "version": 2, "mode": "xhs",
            "rabbit": {"host": "mq.fixture.invalid", "port": 5672, "username": "fixture"},
            "mysql": {"host": "db.fixture.invalid", "database": "fixture", "user": "fixture"},
            "xhs": {"source_id": "fixture", "timezone": "+08:00",
                    "image_urls_format": "preserve", "business_rules": []},
        }
        self.passwords = {"rabbit": "synthetic-mq-secret-汉字", "mysql": "synthetic-db-secret-!@"}

    def assert_safe_error(self, operation, hidden):
        with self.assertRaises(xhs_settings.SettingsError) as caught:
            operation()
        self.assertTrue(str(caught.exception))
        for text in hidden:
            self.assertNotIn(text, str(caught.exception))

    def test_no_passwords_round_trip_without_calling_crypto(self):
        with patch.object(xhs_settings, "_protect", side_effect=AssertionError("crypto unnecessary")), \
             patch.object(xhs_settings, "_unprotect", side_effect=AssertionError("crypto unnecessary")):
            xhs_settings.save_local_settings(self.path, self.data, {"rabbit": "", "mysql": ""})
            data, passwords = xhs_settings.load_local_settings(self.path)
        self.assertEqual(data, self.data)
        self.assertIsInstance(passwords, dict)
        self.assertFalse(any(passwords.values()))
        self.assertNotIn("credentials_dpapi", json.loads(self.path.read_text(encoding="utf-8")))

    def test_save_keeps_plaintext_out_of_json_and_restores_private_section_separately(self):
        original = copy.deepcopy(self.data)
        protected = b"synthetic-protected-payload"
        with patch.object(xhs_settings, "_protect", return_value=protected) as protect:
            xhs_settings.save_local_settings(self.path, self.data, self.passwords)
        self.assertEqual(self.data, original)
        contents = self.path.read_text(encoding="utf-8")
        for password in self.passwords.values():
            self.assertNotIn(password, contents)
        stored = json.loads(contents)
        self.assertEqual(base64.b64decode(stored["credentials_dpapi"]), protected)
        self.assertEqual(json.loads(protect.call_args.args[0]), self.passwords)
        with patch.object(xhs_settings, "_unprotect", return_value=json.dumps(self.passwords).encode("utf-8")) as unprotect:
            data, passwords = xhs_settings.load_local_settings(self.path)
        unprotect.assert_called_once_with(protected)
        self.assertEqual(data, self.data)
        self.assertEqual(passwords, self.passwords)

    @unittest.skipUnless(os.name == "nt", "Windows current-user DPAPI requires Windows")
    def test_windows_dpapi_round_trip_with_synthetic_passwords(self):
        xhs_settings.save_local_settings(self.path, self.data, self.passwords)
        contents = self.path.read_text(encoding="utf-8")
        self.assertTrue(json.loads(contents)["credentials_dpapi"])
        for password in self.passwords.values():
            self.assertNotIn(password, contents)
        data, passwords = xhs_settings.load_local_settings(self.path)
        self.assertEqual(data, self.data)
        self.assertEqual(passwords, self.passwords)

    def test_atomic_replacement_failure_preserves_previous_file_and_cleans_temporary_file(self):
        xhs_settings.save_local_settings(self.path, self.data, {})
        old = self.path.read_bytes()
        files = set(self.path.parent.iterdir())
        changed = copy.deepcopy(self.data)
        changed["mysql"]["database"] = "another_fixture"
        with patch.object(xhs_settings.os, "replace", side_effect=OSError("synthetic-private-driver-detail")):
            self.assert_safe_error(lambda: xhs_settings.save_local_settings(self.path, changed, {}),
                                   ("synthetic-private-driver-detail",))
        self.assertEqual(self.path.read_bytes(), old)
        self.assertEqual(set(self.path.parent.iterdir()), files)

    def test_malformed_json_does_not_echo_file_contents(self):
        self.path.write_text('{"password": "synthetic-private-file-body", BROKEN}', encoding="utf-8")
        self.assert_safe_error(lambda: xhs_settings.load_local_settings(self.path),
                               ("synthetic-private-file-body", "BROKEN"))

    def test_oversize_file_is_rejected_without_echoing_contents(self):
        self.path.write_text("synthetic-private-oversize" + " " * (2 * 1024 * 1024), encoding="utf-8")
        self.assert_safe_error(lambda: xhs_settings.load_local_settings(self.path),
                               ("synthetic-private-oversize",))

    def test_non_object_json_and_non_string_credential_blob_are_rejected(self):
        for invalid in (["synthetic-private-value"],
                        {**self.data, "credentials_dpapi": ["synthetic-private-value"]}):
            with self.subTest(invalid_type=type(invalid).__name__):
                self.path.write_text(json.dumps(invalid), encoding="utf-8")
                self.assert_safe_error(lambda: xhs_settings.load_local_settings(self.path),
                                       ("synthetic-private-value",))

    def test_invalid_base64_is_rejected_before_decrypting(self):
        self.path.write_text(json.dumps({**self.data, "credentials_dpapi": "%%%synthetic-private-invalid%%%"}),
                             encoding="utf-8")
        with patch.object(xhs_settings, "_unprotect", side_effect=AssertionError("invalid base64 reached crypto")) as decrypt:
            self.assert_safe_error(lambda: xhs_settings.load_local_settings(self.path),
                                   ("synthetic-private-invalid",))
        decrypt.assert_not_called()

    def test_decryption_failure_does_not_echo_private_error(self):
        blob = base64.b64encode(b"synthetic-corrupt-blob").decode("ascii")
        self.path.write_text(json.dumps({**self.data, "credentials_dpapi": blob}), encoding="utf-8")
        with patch.object(xhs_settings, "_unprotect", side_effect=OSError("synthetic-private-crypto-error")):
            self.assert_safe_error(lambda: xhs_settings.load_local_settings(self.path),
                                   ("synthetic-private-crypto-error", blob))

    def test_decrypted_invalid_json_or_password_value_type_is_rejected(self):
        blob = base64.b64encode(b"synthetic-protected-blob").decode("ascii")
        self.path.write_text(json.dumps({**self.data, "credentials_dpapi": blob}), encoding="utf-8")
        for decoded in (b"synthetic-private-bad-json", b'["synthetic-private-list"]',
                        b'{"rabbit":123,"mysql":"synthetic-private-string"}'):
            with self.subTest(decoded_type=decoded[:12]):
                with patch.object(xhs_settings, "_unprotect", return_value=decoded):
                    self.assert_safe_error(lambda: xhs_settings.load_local_settings(self.path),
                                           ("synthetic-private-bad-json", "synthetic-private-list",
                                            "synthetic-private-string"))

    @unittest.skipUnless(os.name == "nt", "Windows current-user DPAPI requires Windows")
    def test_windows_dpapi_rejects_corrupt_ciphertext(self):
        blob = base64.b64encode(b"synthetic-data-is-not-a-dpapi-ciphertext").decode("ascii")
        self.path.write_text(json.dumps({**self.data, "credentials_dpapi": blob}), encoding="utf-8")
        self.assert_safe_error(lambda: xhs_settings.load_local_settings(self.path), (blob,))


if __name__ == "__main__":
    unittest.main()
