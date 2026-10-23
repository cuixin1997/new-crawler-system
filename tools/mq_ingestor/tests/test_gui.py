"""Offline integration checks for the GUI's mapping and asynchronous ownership."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
try:
    import tkinter as tk
    from gui import IngestorApp, DEMO_MESSAGE, public_settings
except ImportError:
    IngestorApp = None


@unittest.skipIf(IngestorApp is None, "Tkinter is unavailable")
class GuiIntegrationTests(unittest.TestCase):
    def setUp(self):
        try:
            self.app = IngestorApp(demo=True)
            self.app.withdraw()
            self.app.update_idletasks()
        except tk.TclError:
            self.skipTest("Tk display is unavailable")

    def tearDown(self):
        if hasattr(self, "app"):
            self.app.destroy()

    def test_demo_previews_two_rows_without_starting_worker(self):
        self.assertIsNone(self.app.worker)
        rows = self.app.preview()
        self.assertEqual(len(rows), 2)
        self.assertEqual(rows[0]["note_id"], "demo-001")
        self.assertEqual(rows[0]["like_count"], 128)
        self.app.save_mapping()
        self.assertEqual(self.app.profiles[0]["record_path"], "data.data.items[]")

    def test_changed_table_blocks_old_schema(self):
        self.app.map_table.set("other_table")
        self.assertIsNone(self.app.preview())
        self.assertIn("读取", self.app.status.get())
        self.app.save_mapping()
        self.assertEqual(self.app.profiles, [])

    def test_changed_queue_rejects_wrong_origin_and_late_result(self):
        self.app.map_queue.set("another_queue")
        self.assertIsNone(self.app.preview())
        self.assertIn("另一队列", self.app.status.get())
        with self.assertRaisesRegex(ValueError, "来源队列已改变"):
            self.app._remote_sample_loaded(DEMO_MESSAGE, "demo_notes_queue")

    def test_setting_export_omits_both_passwords(self):
        exported = public_settings({"password": "mq-private", "host": "fixture.invalid"},
                                   {"password": "mysql-private", "database": "fixture"}, [])
        self.assertNotIn("password", exported["rabbit"])
        self.assertNotIn("password", exported["mysql"])
        self.assertNotIn("private", str(exported))

    def test_delayed_schema_response_does_not_bind_to_another_table(self):
        self.app.map_table.set("new_table")
        with self.assertRaisesRegex(ValueError, "目标表已改变"):
            self.app._columns_loaded(("old_table", {}, []))
        self.assertEqual(self.app.schema, [])


if __name__ == "__main__":
    unittest.main()
