"""Synthetic write-task and live-counter safety checks; no real services."""
from __future__ import annotations

from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
try:
    import tkinter as tk
    from xhs_gui import XhsIngestorApp
except ImportError:
    XhsIngestorApp = None


@unittest.skipIf(XhsIngestorApp is None, "Tkinter unavailable")
class XhsSafetyUiTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix="xhs-safety-ui-")
        self.addCleanup(directory.cleanup)
        self.mocks = {}
        for target, options in (
            ("local_settings_path", {"return_value": Path(directory.name) / "settings.json"}),
            ("save_local_settings", {}),
            ("RabbitClient", {"side_effect": AssertionError("unexpected MQ connection")}),
            ("XhsStore", {"side_effect": AssertionError("unexpected database connection")}),
            ("XhsWorker", {}),
        ):
            replacement = patch("xhs_gui." + target, **options)
            self.mocks[target] = replacement.start()
            self.addCleanup(replacement.stop)
        try:
            self.app = XhsIngestorApp(demo=True)
            self.app.withdraw()
            self.app.update_idletasks()
        except tk.TclError:
            self.skipTest("Tk display unavailable")
        self.addCleanup(self.app.destroy)
        self.app.demo = False
        for key, value in {"host": "mq.fixture.invalid", "username": "fixture",
                           "password": "synthetic-mq-secret"}.items():
            self.app.rabbit_vars[key].set(value)
        for key, value in {"host": "db.fixture.invalid", "user": "fixture",
                           "database": "target_a", "password": "synthetic-db-secret"}.items():
            self.app.mysql_vars[key].set(value)
        self.rows = [{"name": "fixture_notes", "ready": 10, "unacknowledged": 0, "messages": 10, "consumers": 0},
                     {"name": "fixture_comments", "ready": 4, "unacknowledged": 1, "messages": 5, "consumers": 0}]
        self.app._queues_loaded(self.rows)
        self.app.queues_tree.selection_set("0")
        self.app._queue_selection_changed()
        self.app.show_home()

    def thread_target(self, replacement):
        return replacement.call_args.kwargs["target"]

    def assert_no_services(self):
        self.mocks["RabbitClient"].assert_not_called()
        self.mocks["XhsStore"].assert_not_called()

    def test_write_task_locks_target_and_restores_programmatic_edits(self):
        generation = self.app.generation
        done = Mock()
        captured = {}
        mysql = self.app._configs()[1]
        def write():
            captured["database"] = mysql["database"]
            return {"status": "imported", "rows": 1}
        with patch("xhs_gui.threading.Thread") as thread:
            self.app._task("合成写入", write, done, write=True)
            self.assertTrue(self.app._write_job_running)
            self.assertTrue(all(widget.instate(["disabled"]) for widget, _ in self.app._locked_widgets))
            with self.assertRaises(ValueError):
                self.app._idle()
            self.app.mysql_vars["database"].set("target_b")
            self.app.rabbit_vars["host"].set("other-mq.fixture.invalid")
            self.assertEqual(self.app.mysql_vars["database"].get(), "target_a")
            self.assertEqual(self.app.rabbit_vars["host"].get(), "mq.fixture.invalid")
            self.assertEqual(self.app.generation, generation)
            self.thread_target(thread)()
        self.app._drain()
        self.assertEqual(captured["database"], "target_a")
        done.assert_called_once()
        self.assertFalse(self.app._write_job_running)
        self.assertFalse(self.app.job_running)
        self.assert_no_services()

    def test_write_completion_is_not_discarded_when_generation_is_forced_to_change(self):
        done = Mock(side_effect=lambda _: self.app.status.set("合成写入真实完成"))
        with patch("xhs_gui.threading.Thread") as thread:
            self.app._task("合成写入", lambda: {"status": "imported"}, done, write=True)
            self.app.generation += 1
            self.thread_target(thread)()
        self.app._drain()
        done.assert_called_once()
        self.assertIn("真实完成", self.app.status.get())
        self.assertNotIn("忽略", self.app.status.get())
        self.assertFalse(self.app._write_job_running)

    def test_ambiguous_write_error_keeps_unknown_outcome_and_redacts_details(self):
        error = RuntimeError("synthetic-db-secret token=private commit-response-lost")
        error.database_outcome = "unknown"
        error.ingest_outcome = "unknown"
        error.ingest_phase = "database"
        def write():
            raise error
        with patch("xhs_gui.threading.Thread") as thread:
            self.app._task("合成收据重试", write, write=True)
            self.thread_target(thread)()
        self.app._drain()
        outcome = self.app.issue_outcome.get()
        self.assertRegex(outcome, "不确定|核对|可能")
        self.assertNotIn("没有执行新的入库", outcome)
        text = " ".join(v.get() for v in (self.app.issue_detail, self.app.issue_outcome, self.app.status))
        self.assertNotIn("synthetic-db-secret", text)
        self.assertNotIn("token=private", text)
        self.assertFalse(self.app._write_job_running)

    def test_write_error_callback_receives_structured_sanitized_outcome(self):
        error = RuntimeError("synthetic-db-secret token=private")
        error.database_outcome = "committed"
        error.ingest_outcome = "unknown"
        error.ingest_phase = "mq"
        callback = Mock()
        def write():
            raise error
        with patch("xhs_gui.threading.Thread") as thread:
            self.app._task("合成写入", write, on_error=callback, write=True)
            self.thread_target(thread)()
        self.app._drain()
        callback.assert_called_once()
        payload = callback.call_args.args[0]
        self.assertIsInstance(payload, dict)
        self.assertEqual(payload["database_outcome"], "committed")
        self.assertEqual(payload["outcome"], "unknown")
        self.assertEqual(payload["phase"], "mq")
        self.assertNotIn("synthetic-db-secret", str(payload))

    def test_receipt_retry_is_a_write_capable_task_without_manual_preflight(self):
        self.app.inbox_rows = [{"message_id": "fixture-message", "status": "failed", "queue_name": "fixture_notes"}]
        self.app.inbox_tree.insert("", "end", iid="0", values=("fixture-message", "failed"))
        self.app.inbox_tree.selection_set("0")
        self.app.preflight_generation = None
        with patch("xhs_gui.messagebox.askyesno", return_value=True), patch.object(self.app, "_task") as task:
            self.app.retry_inbox()
        task.assert_called_once()
        self.assertTrue(task.call_args.kwargs["write"])
        self.assert_no_services()

    def test_actual_receipt_retry_success_keeps_captured_target_and_completion(self):
        self.app.inbox_rows = [{"message_id": "fixture-message", "status": "failed", "queue_name": "fixture_notes"}]
        self.app.inbox_tree.insert("", "end", iid="0", values=("fixture-message", "failed"))
        self.app.inbox_tree.selection_set("0")
        result = {"status": "imported", "rows": 1, "table_counts": {"xhs_note": 1}}
        with patch("xhs_gui.messagebox.askyesno", return_value=True), patch("xhs_gui.threading.Thread") as thread, \
             patch.object(self.app, "_store_call", return_value=result) as write:
            self.app.retry_inbox()
            self.assertTrue(self.app._write_job_running)
            self.app.mysql_vars["database"].set("target_b")
            self.assertEqual(self.app.mysql_vars["database"].get(), "target_a")
            self.app.generation += 1
            self.thread_target(thread)()
        self.app._drain()
        write.assert_called_once()
        self.assertEqual(write.call_args.args[0]["database"], "target_a")
        self.assertEqual(write.call_args.args[2:], ("retry", "fixture-message"))
        self.assertIn("手工重试已完成", self.app.status.get())
        self.assertIn("target_a", self.app.status.get())
        self.assertNotIn("target_b", self.app.status.get())
        self.assertEqual(self.app.inbox_rows, [])
        self.assertFalse(self.app._write_job_running)
        self.assert_no_services()

    def test_live_poll_updates_broker_counts_without_resetting_run_or_selection(self):
        worker = Mock()
        worker.is_alive.return_value = True
        self.app.worker = worker
        self.app.job_running = True
        self.app.run_status.set("正在入库，保留此状态")
        self.app.run_help.set("保留此运行提示")
        refreshed = [{**self.rows[0], "ready": 2, "unacknowledged": 1, "messages": 3},
                     {**self.rows[1], "ready": 1, "unacknowledged": 0, "messages": 1}]
        client = Mock()
        client.queues.return_value = refreshed
        self.mocks["RabbitClient"].side_effect = None
        self.mocks["RabbitClient"].return_value = client
        with patch("xhs_gui.threading.Thread") as thread:
            self.app._poll_queue_stats(manual=True)
            self.app._poll_queue_stats(manual=True)
            self.assertEqual(thread.call_count, 1)
            self.thread_target(thread)()
        self.app._drain()
        client.queues.assert_called_once_with()
        client.close.assert_called_once_with()
        client.sample.assert_not_called()
        client.test.assert_not_called()
        self.assertEqual(self.app.queue_rows[0]["ready"], 2)
        self.assertEqual(self.app.queue_rows[0]["unacknowledged"], 1)
        self.assertEqual(self.app._selected_queues(), ["fixture_notes"])
        self.assertEqual(self.app.run_status.get(), "正在入库，保留此状态")
        self.assertEqual(self.app.run_help.get(), "保留此运行提示")
        self.assertTrue(self.app.job_running)
        self.assertTrue(self.app.queue_update_status.get())
        self.mocks["XhsStore"].assert_not_called()

    def test_late_poll_from_old_profile_cannot_replace_new_profile_rows(self):
        client = Mock()
        client.queues.return_value = self.rows
        self.mocks["RabbitClient"].side_effect = None
        self.mocks["RabbitClient"].return_value = client
        with patch("xhs_gui.threading.Thread") as thread:
            self.app._poll_queue_stats(manual=True)
            target = self.thread_target(thread)
            self.app.rabbit_vars["host"].set("other-mq.fixture.invalid")
            self.app._queues_loaded([{"name": "new_profile_queue", "ready": 7, "unacknowledged": 0, "messages": 7}])
            target()
        self.app._drain()
        self.assertEqual([row["name"] for row in self.app.queue_rows], ["new_profile_queue"])
        self.assertEqual(self.app.queue_rows[0]["ready"], 7)
        client.queues.assert_called_once_with()
        client.sample.assert_not_called()
        self.mocks["XhsStore"].assert_not_called()

    def test_failed_poll_keeps_last_counts_marks_stale_and_does_not_fail_worker(self):
        worker = Mock()
        worker.is_alive.return_value = True
        self.app.worker = worker
        self.app.run_status.set("正在同步")
        client = Mock()
        client.queues.side_effect = RuntimeError("synthetic-mq-secret token=private")
        self.mocks["RabbitClient"].side_effect = None
        self.mocks["RabbitClient"].return_value = client
        with patch("xhs_gui.threading.Thread") as thread:
            self.app._poll_queue_stats(manual=True)
            self.thread_target(thread)()
        self.app._drain()
        self.assertEqual(self.app.queue_rows, self.rows)
        self.assertEqual(self.app.run_status.get(), "正在同步")
        self.assertEqual(self.app._stats["failed"], 0)
        self.assertRegex(self.app.queue_update_status.get(), "失败|旧|过期|保留|不可用|未更新")
        self.assertNotIn("synthetic-mq-secret", self.app.queue_update_status.get())
        self.assertNotIn("token=private", self.app.queue_update_status.get())
        client.queues.assert_called_once_with()
        client.sample.assert_not_called()
        client.close.assert_called_once_with()
        self.mocks["XhsStore"].assert_not_called()

    def test_close_cancels_queue_poll_timer(self):
        with patch.object(self.app, "after", return_value="fixture-poll-after"), patch.object(self.app, "after_cancel") as cancel:
            self.app._schedule_queue_poll()
            self.app._close()
        self.assertTrue(any(call.args == ("fixture-poll-after",) for call in cancel.call_args_list))
        self.assertTrue(self.app._destroyed)

    def test_invalid_port_during_edit_does_not_crash_periodic_poll(self):
        self.app.rabbit_vars["port"].set("")
        with patch("xhs_gui.threading.Thread") as thread, patch.object(self.app, "after", return_value="fixture-next-poll"):
            self.app._poll_queue_stats()
        thread.assert_not_called()
        self.assertFalse(self.app._poll_running)
        self.assertTrue(self.app.queue_update_status.get())
        self.assert_no_services()

    def test_manual_refresh_coalesces_existing_periodic_timer(self):
        self.app._poll_after_id = "fixture-existing-poll"
        with patch.object(self.app, "after_cancel") as cancel, patch("xhs_gui.threading.Thread"):
            self.app._poll_queue_stats(manual=True)
        cancel.assert_any_call("fixture-existing-poll")
        self.assert_no_services()

    def test_thread_start_failure_releases_write_lock_and_busy_state(self):
        with patch("xhs_gui.threading.Thread") as thread:
            thread.return_value.start.side_effect = RuntimeError("synthetic-start-failure")
            try:
                self.app._task("合成写入", lambda: {"status": "imported"}, write=True)
            except RuntimeError:
                pass
        self.assertFalse(self.app.job_running)
        self.assertFalse(self.app._write_job_running)
        self.app._idle()
        self.assertTrue(self.app.start_button.instate(["!disabled"]))
        self.assert_no_services()


if __name__ == "__main__":
    unittest.main()
