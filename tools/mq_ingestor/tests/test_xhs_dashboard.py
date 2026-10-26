"""Offline operator-flow checks: no real settings, database, or MQ access."""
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


@unittest.skipIf(XhsIngestorApp is None, "Tkinter is unavailable")
class XhsDashboardTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix="xhs-dashboard-test-")
        self.addCleanup(directory.cleanup)
        self.settings_file = Path(directory.name) / "xhs-settings.json"
        self.mocks = {}
        for target, options in (
            ("local_settings_path", {"return_value": self.settings_file}),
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
            self.skipTest("Tk display is unavailable")
        self.addCleanup(self.app.destroy)
        self.app.demo = False
        for key, value in {"host": "mq.fixture.invalid", "username": "fixture",
                           "password": "synthetic-mq-secret"}.items():
            self.app.rabbit_vars[key].set(value)
        for key, value in {"host": "db.fixture.invalid", "user": "fixture",
                           "database": "fixture_xhs", "password": "synthetic-db-secret"}.items():
            self.app.mysql_vars[key].set(value)
        self.app._queues_loaded(self.queue_rows())
        self.app.queues_tree.selection_set(("0", "1"))
        self.app._queue_selection_changed()
        self.app.show_home()
        self.worker = Mock()
        self.worker.is_alive.return_value = True
        self.mocks["XhsWorker"].return_value = self.worker
        self.tasks = []
        task_patch = patch.object(self.app, "_task", side_effect=self.capture_task)
        task_patch.start()
        self.addCleanup(task_patch.stop)

    @staticmethod
    def queue_rows():
        return [{"name": "fixture_notes", "ready": 3, "unacknowledged": 0, "consumers": 0},
                {"name": "fixture_comments", "ready": 7, "unacknowledged": 0, "consumers": 0}]

    @staticmethod
    def ready_result():
        return {"ok": True, "needs_initialization": False, "missing_tables": [],
                "tables": [], "warnings": []}

    def capture_task(self, label, function, done=None, on_error=None, write=False, write_kind="business"):
        self.app.job_running = True
        self.tasks.append({"label": label, "function": function,
                           "done": done, "on_error": on_error})

    def finish_task(self, result, index=-1):
        self.app.job_running = False
        return self.tasks[index]["done"](result)

    def assert_no_services(self):
        self.mocks["RabbitClient"].assert_not_called()
        self.mocks["XhsStore"].assert_not_called()

    def test_dashboard_is_default_and_diagnostics_are_optional(self):
        self.assertEqual(self.app.tabs.select(), str(self.app.queues_tab))
        self.assertEqual(str(self.app.tabs.tab(self.app.preview_tab, "state")), "hidden")
        self.app.show_connections()
        self.assertEqual(self.app.tabs.select(), str(self.app.connection_tab))
        self.app.show_home()
        self.assertEqual(str(self.app.tabs.tab(self.app.connection_tab, "state")), "hidden")
        self.app.toggle_diagnostics()
        self.assertEqual(str(self.app.tabs.tab(self.app.preview_tab, "state")), "normal")
        self.app.toggle_diagnostics()
        self.assertEqual(self.app.tabs.select(), str(self.app.queues_tab))
        self.assertEqual(str(self.app.tabs.tab(self.app.preview_tab, "state")), "hidden")
        self.assert_no_services()

    def test_start_automatically_checks_then_launches_without_sample_or_manual_preflight(self):
        self.app.sample = self.app.plan = None
        self.app.preview_generation = self.app.preflight_generation = None
        self.app.start_worker()
        self.assertEqual(len(self.tasks), 1)
        self.assertTrue(self.app._preparing)
        self.mocks["XhsWorker"].assert_not_called()
        self.assertTrue(self.app.start_button.instate(["disabled"]))
        self.finish_task(self.ready_result())
        self.worker.start.assert_called_once()
        self.assertEqual(self.mocks["XhsWorker"].call_args.args[3],
                         ["fixture_notes", "fixture_comments"])
        self.assertIsNone(self.app.sample)
        self.assertIsNone(self.app.plan)
        self.assertEqual(self.app.tabs.select(), str(self.app.queues_tab))
        self.assert_no_services()

    def test_missing_tools_require_inline_initialization_action_before_worker(self):
        self.app.start_worker()
        missing = {**self.ready_result(), "needs_initialization": True,
                   "missing_tables": ["_xhs_ingest_inbox", "_xhs_ingest_state"]}
        self.finish_task(missing)
        self.mocks["XhsWorker"].assert_not_called()
        self.assertEqual(len(self.tasks), 1)
        self.assertIn("初始化", self.app.recover_button.cget("text"))
        self.assertEqual(self.app.issue_frame.winfo_manager(), "grid")
        self.app.recover_button.invoke()
        self.assertEqual(len(self.tasks), 2)
        self.mocks["XhsWorker"].assert_not_called()
        self.finish_task(self.ready_result())
        self.worker.start.assert_called_once()
        self.assert_no_services()

    def test_cancel_during_preparation_prevents_late_callback_start(self):
        self.app.start_worker()
        self.app.stop_worker()
        self.assertIsNone(self.app._pending_start)
        self.assertFalse(self.app._preparing)
        self.finish_task(self.ready_result())
        self.mocks["XhsWorker"].assert_not_called()
        self.assertEqual(self.app._selected_queues(), ["fixture_notes", "fixture_comments"])
        self.assertTrue(self.app.start_button.instate(["!disabled"]))

    def test_connection_change_invalidates_pending_start_and_old_callback(self):
        self.app.start_worker()
        self.app.rabbit_vars["host"].set("other-mq.fixture.invalid")
        self.finish_task(self.ready_result())
        self.mocks["XhsWorker"].assert_not_called()
        self.assertIsNone(self.app._pending_start)
        self.assertFalse(self.app._preparing)

    def test_closing_window_prevents_pending_callback_start(self):
        self.app.start_worker()
        self.app.closing = True
        self.finish_task(self.ready_result())
        self.mocks["XhsWorker"].assert_not_called()

    def test_preparation_failure_is_actionable_and_retains_queue_selection(self):
        self.app.start_worker()
        self.app.job_running = False
        self.tasks[0]["on_error"]("synthetic-db-secret connection unavailable")
        self.assertFalse(self.app._preparing)
        self.assertIsNone(self.app._pending_start)
        self.assertEqual(self.app._selected_queues(), ["fixture_notes", "fixture_comments"])
        self.assertEqual(self.app.issue_frame.winfo_manager(), "grid")
        combined = " ".join(variable.get() for variable in
                            (self.app.issue_title, self.app.issue_detail, self.app.issue_outcome))
        self.assertNotIn("synthetic-db-secret", combined)
        self.assertTrue(self.app.start_button.instate(["!disabled"]))
        self.mocks["XhsWorker"].assert_not_called()

    def test_refresh_keeps_selection_by_name_even_when_queue_order_changes(self):
        self.app.queues_tree.selection_set("1")
        self.app._queue_selection_changed()
        self.app._queues_loaded(list(reversed(self.queue_rows())))
        self.assertEqual(self.app._selected_queues(), ["fixture_comments"])
        self.app.clear_queue_selection()
        self.app._queues_loaded(self.queue_rows())
        self.assertEqual(self.app._selected_queues(), [])

    def test_another_mq_profile_does_not_inherit_old_queue_selection(self):
        self.app.rabbit_vars["host"].set("new-mq.fixture.invalid")
        self.app._queues_loaded(self.queue_rows())
        self.assertEqual(self.app._selected_queues(), [])

    def test_saved_selection_restores_only_for_matching_message_source(self):
        self.app.queues_tree.selection_set("1")
        self.app._queue_selection_changed()
        self.assertTrue(self.app.save_settings())
        saved = self.mocks["save_local_settings"].call_args.args[1]
        self.assertEqual(saved["ui"]["selected_queues"], ["fixture_comments"])
        self.assertNotIn("password", saved["ui"]["queue_scope"])
        self.app.apply_settings(saved)
        self.app._queues_loaded(list(reversed(self.queue_rows())))
        self.assertEqual(self.app._selected_queues(), ["fixture_comments"])
        saved["ui"]["queue_scope"] = {"host": "unrelated.fixture.invalid"}
        self.app.apply_settings(saved)
        self.app._queues_loaded(self.queue_rows())
        self.assertEqual(self.app._selected_queues(), [])

    def test_correcting_password_and_management_port_preserves_queue_choices(self):
        generation = self.app.generation
        self.app.rabbit_vars["password"].set("synthetic-corrected-password")
        self.app.rabbit_vars["managementPort"].set("15770")
        self.assertGreater(self.app.generation, generation)
        self.assertEqual(self.app._selected_queues(), ["fixture_notes", "fixture_comments"])
        self.assertEqual(len(self.app.queue_rows), 2)
        self.app._queues_loaded(list(reversed(self.queue_rows())))
        self.assertCountEqual(self.app._selected_queues(), ["fixture_notes", "fixture_comments"])

    def test_active_retry_restarts_failed_and_healthy_selected_queues(self):
        self.app.queues_tree.selection_set("1")
        self.app._queue_selection_changed()
        self.app.worker = self.worker
        self.app._failed_queues = ["fixture_notes"]
        self.app.retry_failed_work()
        self.worker.stop.assert_called_once()
        self.assertEqual(self.tasks, [])
        self.assertEqual(self.app._retry_requested["queues"], ["fixture_comments", "fixture_notes"])
        self.worker.is_alive.return_value = False
        self.app._resume_retry()
        self.assertIsNone(self.app._retry_requested)
        self.assertEqual(len(self.tasks), 1)
        self.finish_task(self.ready_result())
        self.worker.start.assert_called_once()
        self.assertEqual(self.mocks["XhsWorker"].call_args.args[3],
                         ["fixture_comments", "fixture_notes"])
        self.assert_no_services()

    def test_new_message_source_discards_obsolete_failure_and_retry_targets(self):
        self.app._worker_event({"type": "failed", "queue": "obsolete_queue",
                                "error": "synthetic previous-source failure",
                                "phase": "message", "database_outcome": "not_written"})
        self.app._retry_requested = {"queues": ["obsolete_queue"], "generation": self.app.generation}
        self.app.rabbit_vars["host"].set("replacement-mq.fixture.invalid")
        self.assertEqual(self.app._failed_queues, [])
        self.assertIsNone(self.app._retry_requested)
        self.assertEqual(self.app.issue_frame.winfo_manager(), "")
        self.app._queues_loaded([{"name": "replacement_queue", "ready": 1}])
        self.app.queues_tree.selection_set("0")
        self.app._queue_selection_changed()
        self.app.retry_failed_work()
        self.assertEqual(self.app._pending_start["queues"], ["replacement_queue"])
        self.assertNotIn("obsolete_queue", self.app._pending_start["queues"])

    def test_authoritative_worker_stats_do_not_double_count_repeated_failure_events(self):
        stats = {"imported": 2, "duplicates": 1, "failed": 1, "failed_attempts": 3, "rows": 10}
        event = {"type": "failed", "queue": "fixture_notes", "error": "synthetic failure",
                 "phase": "message", "database_outcome": "not_written", "stats": stats}
        self.app._worker_event(event)
        self.app._worker_event(event)
        self.assertEqual(self.app._stats, {"imported": 2, "duplicate": 1, "failed": 1, "failed_attempts": 3, "rows": 10})
        self.assertEqual(self.app.metric_vars["failed"].get(), "1")
        self.assertIn("失败 1", self.app.run_stats.get())
        self.app._worker_event({**event, "stats": {**stats, "failed": 2}})
        self.assertEqual(self.app.metric_vars["failed"].get(), "2")

    def test_delayed_startup_refresh_skips_running_worker(self):
        self.app.worker = self.worker
        with patch.object(self.app, "refresh_queues") as refresh:
            self.app._startup_refresh(self.app.generation)
            refresh.assert_not_called()
            self.worker.is_alive.return_value = False
            self.app._startup_refresh(self.app.generation)
            refresh.assert_called_once_with()
        self.mocks["XhsWorker"].assert_not_called()

    def test_explicit_fresh_start_cancels_previous_retry_request(self):
        self.app._retry_requested = {"queues": ["obsolete_retry"], "generation": self.app.generation}
        self.app.start_worker()
        self.assertIsNone(self.app._retry_requested)
        self.app._resume_retry()
        self.assertEqual(len(self.tasks), 1)
        self.finish_task(self.ready_result())
        self.assertEqual(self.mocks["XhsWorker"].call_args.args[3],
                         ["fixture_notes", "fixture_comments"])
        self.worker.start.assert_called_once()

    def test_failure_outcomes_distinguish_no_commit_commit_and_uncertainty(self):
        for outcome, expected in (("not_written", "本次"),
                                  ("committed", "已提交"),
                                  ("unknown", "")):
            with self.subTest(database_outcome=outcome):
                self.app._worker_event({"type": "failed", "queue": "fixture_notes",
                                        "message_id": "synthetic-message-full-id",
                                        "error": "token=private synthetic-db-secret",
                                        "phase": "message", "outcome": "message_retained",
                                        "database_outcome": outcome, "retryable": False})
                text = self.app.issue_outcome.get()
                self.assertNotIn("从未", text)
                if expected:
                    self.assertIn(expected, text)
                if outcome == "unknown":
                    self.assertRegex(text, "不确定|核对|可能")
                combined = " ".join(variable.get() for variable in
                                    (self.app.issue_title, self.app.issue_detail, self.app.issue_outcome))
                self.assertNotIn("private", combined)
                self.assertNotIn("synthetic-db-secret", combined)
                self.assertIn("fixture_notes", combined)
                self.assertEqual(self.app.tabs.select(), str(self.app.queues_tab))

    def test_background_completion_preserves_next_step_and_cancelled_status(self):
        self.app.status.set("检查中")
        self.app.events.put(("done", self.app.generation,
                             lambda _: self.app.status.set("已就绪，点击开始入库"), {}, "检查"))
        self.app._drain()
        self.assertEqual(self.app.status.get(), "已就绪，点击开始入库")
        self.app.status.set("已取消检查，未启动入库")
        self.app.events.put(("done", self.app.generation, lambda _: False, {}, "旧检查"))
        self.app._drain()
        self.assertEqual(self.app.status.get(), "已取消检查，未启动入库")


if __name__ == "__main__":
    unittest.main()
