"""Synthetic Tk workflow checks. No network, credentials or real SQL are used."""
from __future__ import annotations

import copy
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
try:
    import tkinter as tk
except ImportError:
    XhsIngestorApp = None
else:
    from xhs_gui import (DEMO_CONFIG, DEMO_MESSAGE, TABLES, XhsIngestorApp,
                         preview_safe, public_settings, safe_text)


@unittest.skipIf(XhsIngestorApp is None, "Tkinter is unavailable")
class XhsSettingsTests(unittest.TestCase):
    def test_settings_export_whitelists_connections_and_drops_passwords(self):
        exported = public_settings(
            {"host": "fixture.invalid", "password": "mq-private", "token": "private", "username": "fixture"},
            {"database": "fixture", "password": "db-private", "unknown": "private"},
            {**copy.deepcopy(DEMO_CONFIG), "password": "xhs-private"})
        self.assertEqual(exported["mode"], "xhs")
        self.assertNotIn("private", json.dumps(exported))
        self.assertEqual(exported["xhs"]["business_rules"][0]["biz_code"], "demo_xhs")

    def test_redaction_removes_raw_json_and_nested_tokens(self):
        row = {"note_id": "synthetic", "raw_json": '{"xsec_token":"raw-private"}',
               "xsec_token": "field-private", "user_json": '{"name":"合成用户","token":"nested-private"}',
               "image_urls": ["https://fixture.invalid/a?xsec_token=url-private&size=2"],
               "content": "password=text-private", "title": "session-private"}
        text = json.dumps(preview_safe(row, ("session-private",)), ensure_ascii=False)
        for value in ("raw-private", "field-private", "nested-private", "url-private", "text-private", "session-private"):
            self.assertNotIn(value, text)
        self.assertNotIn("raw_json", text)
        self.assertIn("合成用户", text)
        self.assertIn("size=2", text)
        self.assertNotIn("private", safe_text("token=private"))


@unittest.skipIf(XhsIngestorApp is None, "Tkinter is unavailable")
class XhsGuiTests(unittest.TestCase):
    def setUp(self):
        self.rabbit_patch = patch("xhs_gui.RabbitClient", side_effect=AssertionError("unexpected MQ connection"))
        self.store_patch = patch("xhs_gui.XhsStore", side_effect=AssertionError("unexpected SQL connection"))
        self.worker_patch = patch("xhs_gui.XhsWorker", side_effect=AssertionError("unexpected consumer"))
        self.rabbit = self.rabbit_patch.start()
        self.store = self.store_patch.start()
        self.worker_class = self.worker_patch.start()
        self.addCleanup(self.rabbit_patch.stop)
        self.addCleanup(self.store_patch.stop)
        self.addCleanup(self.worker_patch.stop)
        try:
            self.app = XhsIngestorApp(demo=True)
            self.app.withdraw()
            self.app.update_idletasks()
        except tk.TclError:
            self.skipTest("Tk display is unavailable")
        self.addCleanup(self.app.destroy)

    def test_demo_constructs_and_previews_without_network_or_database(self):
        self.assertIsNone(self.app.worker)
        self.assertEqual(self.app.plan["kind"], "search")
        self.assertEqual(len(self.app.plan["rows"]["xhs_note"]), 1)
        self.assertEqual(len(self.app.tables_tree.get_children()), 7)
        self.assertEqual(self.app.preflight_generation, None)
        self.rabbit.assert_not_called()
        self.store.assert_not_called()
        self.worker_class.assert_not_called()

    def test_demo_rejects_every_network_or_write_action(self):
        for method in (self.app.test_rabbit, self.app.test_mysql, self.app.initialize_store,
                       self.app.preflight, self.app.refresh_queues, self.app.sample_queue,
                       self.app.start_worker, self.app.refresh_inbox, self.app.inspect_inbox,
                       self.app.retry_inbox):
            method()
            self.assertIn("离线演示", self.app.status.get())
        with self.assertRaisesRegex(ValueError, "禁止"):
            self.app._rabbit_call({}, "test")
        with self.assertRaisesRegex(ValueError, "禁止"):
            self.app._store_call({}, {}, "test")
        self.rabbit.assert_not_called()
        self.store.assert_not_called()
        self.worker_class.assert_not_called()

    def test_no_auto_mapping_for_historical_biz_code(self):
        message = copy.deepcopy(DEMO_MESSAGE)
        message["bizCode"] = "xhs_sofa"
        message["sources"][0]["sourceBizCode"] = "xhs_sofa"
        self.app._sample_loaded(message, "本地合成样本")
        self.assertIsNone(self.app.plan)
        self.assertIsNone(self.app.preview_generation)
        self.assertIn("显式业务配置", self.app.status.get())
        self.assertEqual(len(self.app.business_rules), 1)
        self.assertEqual(self.app.business_rules[0]["biz_code"], "demo_xhs")

    def test_rule_editor_updates_mapping_and_invalidates_old_evidence(self):
        self.app.preflight_generation = self.app.generation
        for key, value in {"biz_code": "xhs_sofa", "search_category": "A0002", "demand_category": "沙发", "node_id": "0"}.items():
            self.app.rule_vars[key].set(value)
        rule = self.app.apply_rule()
        self.assertEqual(rule["search_category"], "A0002")
        self.assertEqual(rule["node_id"], 0)
        self.assertIsNone(self.app.sample)
        self.assertIsNone(self.app.plan)
        self.assertIsNone(self.app.preflight_generation)
        self.assertEqual(len(self.app.business_rules), 2)
        self.app.rules_tree.selection_set("1")
        self.app.delete_rule()
        self.assertEqual(len(self.app.business_rules), 1)

    def test_changing_connection_discards_sample_preflight_and_queue_choices(self):
        self.app.preflight_generation = self.app.generation
        old_generation = self.app.generation
        self.app.mysql_vars["database"].set("another_fixture")
        self.assertGreater(self.app.generation, old_generation)
        self.assertIsNone(self.app.sample)
        self.assertIsNone(self.app.preflight_generation)
        self.assertIsNone(self.app.preview_generation)
        self.assertEqual(self.app.queue_rows, [])
        self.assertEqual(self.app.queues_tree.selection(), ())

    def test_stale_async_results_and_errors_are_ignored(self):
        original = self.app.generation
        callback = Mock()
        self.app.mysql_vars["host"].set("fixture.invalid")
        self.app.job_running = True
        self.app.events.put(("done", original, callback, {"ok": True}, "旧预检"))
        self.app.events.put(("error", original, "旧连接失败", "旧预检"))
        self.app._drain()
        callback.assert_not_called()
        self.assertFalse(self.app.job_running)
        self.assertIsNone(self.app.preflight_generation)
        self.assertIn("忽略", self.app.status.get())
        self.assertNotIn("旧连接失败", self.app.log_text.get("1.0", "end"))

    def test_import_ignores_passwords_and_invalidates_prior_state(self):
        self.app.rabbit_vars["password"].set("old-mq-session")
        self.app.mysql_vars["password"].set("old-db-session")
        self.app.apply_settings({"rabbit": {"host": "fixture.invalid", "password": "unsafe-import"},
                                 "mysql": {"database": "fixture", "password": "unsafe-import"},
                                 "xhs": copy.deepcopy(DEMO_CONFIG)})
        self.assertEqual(self.app.rabbit_vars["password"].get(), "")
        self.assertEqual(self.app.mysql_vars["password"].get(), "")
        self.assertIsNone(self.app.sample)
        self.assertEqual(self.app.rabbit_vars["host"].get(), "fixture.invalid")
        self.assertEqual(self.app.business_rules[0]["search_category"], "DEMO")

    def test_partial_import_resets_old_destination_and_missing_connection_fields(self):
        self.app.apply_settings({
            "rabbit": {"host": "mq-a.invalid", "port": 5679, "username": "old-user",
                       "virtualHost": "/old-a", "tls": True, "managementPort": 15779,
                       "managementTls": True},
            "mysql": {"host": "mysql-a.invalid", "port": 3309, "user": "old-user",
                      "database": "destination_a"},
            "xhs": copy.deepcopy(DEMO_CONFIG)})
        self.app.apply_settings({"rabbit": {"host": "mq-b.invalid"},
                                 "mysql": {"host": "mysql-b.invalid"},
                                 "xhs": copy.deepcopy(DEMO_CONFIG)})
        rabbit, mysql = self.app._configs()
        self.assertEqual(mysql["host"], "mysql-b.invalid")
        self.assertEqual(mysql["database"], "")
        self.assertEqual(mysql["port"], 3306)
        self.assertEqual(mysql["user"], "")
        self.assertEqual(rabbit["host"], "mq-b.invalid")
        self.assertEqual(rabbit["virtualHost"], "/")
        self.assertEqual(rabbit["port"], 5672)
        self.assertEqual(rabbit["username"], "")
        self.assertEqual(rabbit["managementPort"], 15672)
        self.assertFalse(rabbit["tls"])
        self.assertFalse(rabbit["managementTls"])

    def test_preview_renders_twenty_rows_and_sanitizes_nested_values(self):
        self.app._secrets = ["session-private"]
        rows = [{"note_id": f"synthetic-{i}", "title": "session-private", "xsec_token": "private-token",
                 "raw_json": '{"private":"raw-private"}',
                 "user_json": '{"nickname":"合成用户","token":"nested-private"}'} for i in range(25)]
        self.app.plan = {"rows": {"xhs_note": rows}}
        self.app._render_tables()
        self.app.tables_tree.selection_set("xhs_note")
        self.app._show_table()
        text = self.app.preview_text.get("1.0", "end")
        self.assertIn("显示前 20 行", text)
        self.assertIn("synthetic-19", text)
        self.assertNotIn("synthetic-20", text)
        self.assertNotIn("private", text)
        self.assertNotIn("raw_json", text)

    def test_initialization_and_queue_sample_require_confirmation(self):
        self.app.demo = False
        with patch("xhs_gui.messagebox.askyesno", return_value=False) as confirm:
            self.app.initialize_store()
            self.app.sample_queue()
        self.assertEqual(confirm.call_count, 2)
        self.assertFalse(self.app.job_running)
        self.store.assert_not_called()
        self.rabbit.assert_not_called()

    def test_sample_and_preflight_are_required_before_manual_start(self):
        self.app.demo = False
        self.app.start_worker()
        self.assertIn("预检", self.app.status.get())
        self.worker_class.assert_not_called()
        self.app.preflight_generation = self.app.generation
        self.app.preview_generation = None
        self.app.start_worker()
        self.assertIn("样本", self.app.status.get())
        self.worker_class.assert_not_called()

    def test_manual_start_passes_selected_queues_and_locks_configuration(self):
        self.app.demo = False
        self.app.preflight_generation = self.app.generation
        self.app._queues_loaded([{"name": "synthetic_a", "ready": 1}, {"name": "synthetic_b", "ready": 1}])
        self.app.queues_tree.selection_set(("0", "1"))
        worker = Mock()
        worker.is_alive.return_value = True
        self.worker_class.side_effect = None
        self.worker_class.return_value = worker
        self.app.start_worker()
        worker.start.assert_called_once()
        self.assertEqual(self.worker_class.call_args.args[3], ["synthetic_a", "synthetic_b"])
        self.assertEqual(str(self.app.start_button["state"]), "disabled")
        self.assertTrue(all(widget.instate(["disabled"]) for widget, _ in self.app._locked_widgets))
        self.app.stop_worker()
        worker.stop.assert_called_once()
        self.app._worker_event({"type": "stopped"})
        self.assertEqual(str(self.app.start_button["state"]), "normal")
        self.assertEqual(str(self.app.stop_button["state"]), "disabled")

    def test_worker_counts_tables_and_redacts_errors(self):
        self.app._secrets = ["session-private"]
        self.app._worker_event({"type": "imported", "rows": 3, "table_counts": {"xhs_user": 1, "xhs_note": 1, "xhs_note_source": 1}})
        self.app._worker_event({"type": "duplicate", "rows": 0})
        self.app._worker_event({"type": "failed", "error": "token=private session-private"})
        self.assertIn("成功 1", self.app.run_stats.get())
        self.assertIn("重复 1", self.app.run_stats.get())
        self.assertIn("失败 1", self.app.run_stats.get())
        self.assertIn("写入 3 行", self.app.run_stats.get())
        text = self.app.log_text.get("1.0", "end")
        self.assertIn("xhs_note_source 1", text)
        self.assertNotIn("private", text)

    def test_receipt_filter_uses_store_imported_status(self):
        self.app.demo = False
        self.app.inbox_status.set("成功")
        with patch.object(self.app, "_task") as task:
            self.app.refresh_inbox()
        # Execute the operation with a mocked local call, never a real store.
        with patch.object(self.app, "_store_call", return_value=[]) as store_call:
            task.call_args.args[1]()
        self.assertEqual(store_call.call_args.kwargs["status"], "imported")


if __name__ == "__main__":
    unittest.main()
