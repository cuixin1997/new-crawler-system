"""Scheduling business invariants, with no backend, device or queue operations."""

import sys
import unittest
from pathlib import Path


PACKAGE_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(PACKAGE_DIR))
from services.scheduling import DetailScheduler  # noqa: E402


def note(note_id):
    return {"kind": "note", "id": note_id}


def group(task_id=101, root=10, enabled=True, biz="xhs_sofa"):
    return {"taskId": task_id, "parentTaskId": root, "bizCode": biz,
            "level": 1, "enabled": enabled,
            "params": {"action": "detail_group", "_xhs_detail_group": 1,
                       "_source_task_id": root}}


class FakeTasks:
    def __init__(self):
        self.rows = []
        self.queries = []
        self.details = []
        self.responses = {}
        self.failures = {}

    def iter(self, **options):
        self.queries.append(options)
        yield from self.rows

    def create_detail(self, detail_id, **options):
        self.details.append((detail_id, options))
        if detail_id in self.failures:
            raise self.failures[detail_id]
        return self.responses.get(detail_id, {
            "taskId": 1000 + len(self.details), "created": True,
            "duplicate": False, "collected": False, "level": 2,
            "requestedLevel": 2,
        })


class FakeTask:
    def __init__(self, level=0):
        self.task_id = 10
        self.biz_code = "xhs_sofa"
        self.level = level
        self.tasks = FakeTasks()
        self.spawns = []
        self.expired = False
        self.spawn_id = 101
        self.spawn_error = None
        self.readback = lambda: group(self.spawn_id, self.task_id)

    def timeout_reached(self):
        return self.expired

    def spawn_child(self, **options):
        self.spawns.append(options)
        if self.spawn_error:
            raise self.spawn_error
        if self.readback:
            self.tasks.rows.append(self.readback())
        return self.spawn_id


class SchedulingTests(unittest.TestCase):
    def test_root_registers_every_unique_valid_note_under_one_verified_group(self):
        task = FakeTask()
        scheduler = DetailScheduler(task, source_word="沙发")
        result = scheduler.schedule([note("A"), note("B"), note("A"), {"kind": "user", "id": "U"},
                                     note("../bad"), note(""), note(123), None, note("C")])
        scheduler.schedule([note("B"), note("D")])
        self.assertEqual([row[0] for row in task.tasks.details], ["A", "B", "C", "D"])
        self.assertEqual(len(task.spawns), 1)
        self.assertEqual(len(task.tasks.queries), 2)
        self.assertEqual(result, {"created": 3, "reused": 0, "collected": 0})
        self.assertTrue(all(row[1]["parent_id"] == 101 for row in task.tasks.details))
        self.assertEqual(task.spawns[0]["params"], {"action": "detail_group", "_xhs_detail_group": 1, "_source_task_id": 10})
        self.assertEqual(task.spawns[0]["biz_code"], "xhs_sofa")
        self.assertEqual(task.spawns[0]["interval_seconds"], 0)

    def test_level_one_uses_backend_default_parent_and_keeps_raw_ids_and_word(self):
        task = FakeTask(level=1)
        scheduler = DetailScheduler(task, detail_biz_code="note_detail", source_word="明确关联词")
        scheduler.schedule([note("Abc_123-x")])
        detail_id, options = task.tasks.details[0]
        self.assertEqual(detail_id, "Abc_123-x")
        self.assertNotIn("parent_id", options)
        self.assertEqual(options["biz_code"], "note_detail")
        self.assertEqual(options["source_word"], "明确关联词")
        self.assertEqual(options["params"], {"action": "note", "note_id": "Abc_123-x", "source_word": "明确关联词", "spawn_details": False})
        self.assertFalse(task.spawns or task.tasks.queries)

    def test_empty_word_is_not_guessed_from_user_or_task_id(self):
        task = FakeTask(level=1)
        DetailScheduler(task).schedule([note("N")])
        self.assertEqual(task.tasks.details[0][1]["source_word"], "")
        self.assertEqual(task.tasks.details[0][1]["params"]["source_word"], "")

    def test_existing_completed_group_is_reused_without_resetting_or_spawning(self):
        task = FakeTask()
        existing = group(77)
        existing["status"] = "success"
        task.tasks.rows = [existing]
        DetailScheduler(task).schedule([note("N")])
        self.assertEqual(task.tasks.details[0][1]["parent_id"], 77)
        self.assertEqual(existing["status"], "success")
        self.assertFalse(task.spawns)

    def test_disabled_group_is_an_error_not_a_new_parent(self):
        task = FakeTask()
        task.tasks.rows = [group(88, enabled=False), group(90)]
        with self.assertRaisesRegex(RuntimeError, "停用"):
            DetailScheduler(task).schedule([note("N")])
        self.assertFalse(task.spawns or task.tasks.details)

    def test_similar_groups_need_the_actual_parent_business_and_all_markers(self):
        task = FakeTask()
        wrong_root = group(91, root=99)
        wrong_biz = group(92, biz="other_biz")
        wrong_marker = group(93)
        wrong_marker["params"]["_source_task_id"] = 99
        wrong_action = group(94)
        wrong_action["params"]["action"] = "search"
        wrong_marker_type = group(95)
        wrong_marker_type["params"]["_xhs_detail_group"] = True
        task.tasks.rows = [wrong_root, wrong_biz, wrong_marker, wrong_action, wrong_marker_type]
        DetailScheduler(task).schedule([note("N")])
        self.assertEqual(len(task.spawns), 1)
        self.assertEqual(task.tasks.details[0][1]["parent_id"], 101)

    def test_spawn_zero_exception_or_unverified_readback_never_dispatches(self):
        for failure in ("zero", "exception", "missing", "wrong-parent", "disabled"):
            with self.subTest(failure=failure):
                task = FakeTask()
                if failure == "zero":
                    task.spawn_id = 0
                elif failure == "exception":
                    task.spawn_error = RuntimeError("spawn failed")
                elif failure == "missing":
                    task.readback = None
                elif failure == "wrong-parent":
                    task.readback = lambda: group(101, root=999)
                else:
                    task.readback = lambda: group(101, enabled=False)
                with self.assertRaises(RuntimeError):
                    DetailScheduler(task).schedule([note("N")])
                self.assertFalse(task.tasks.details)

    def test_failure_does_not_mark_id_seen_and_successful_earlier_ids_are_not_repeated(self):
        task = FakeTask(level=1)
        scheduler = DetailScheduler(task)
        task.tasks.failures["B"] = RuntimeError("uncertain network result")
        with self.assertRaisesRegex(RuntimeError, "uncertain"):
            scheduler.schedule([note("A"), note("B"), note("C")])
        del task.tasks.failures["B"]
        scheduler.schedule([note("A"), note("B"), note("C")])
        self.assertEqual([entry[0] for entry in task.tasks.details], ["A", "B", "B", "C"])
        self.assertEqual(scheduler.summary(), {"created": 3, "reused": 0, "collected": 0})

    def test_malformed_cloud_receipt_is_not_a_success_or_local_duplicate(self):
        for bad in (None, {}, {"taskId": 0, "created": True}, {"taskId": True, "created": True},
                    {"taskId": 7, "created": False}, {"taskId": 7, "created": "false"}):
            with self.subTest(result=bad):
                task = FakeTask(level=1)
                task.tasks.responses["N"] = bad
                scheduler = DetailScheduler(task)
                with self.assertRaisesRegex(RuntimeError, "回执"):
                    scheduler.schedule([note("N")])
                self.assertEqual(scheduler.summary()["created"], 0)
                del task.tasks.responses["N"]
                scheduler.schedule([note("N")])
                self.assertEqual(len(task.tasks.details), 2)

    def test_reused_and_collected_results_count_as_success_without_uploading(self):
        task = FakeTask(level=1)
        task.tasks.responses = {"A": {"taskId": 8, "created": False, "duplicate": True, "collected": False},
                                "B": {"taskId": 9, "created": False, "duplicate": True, "collected": True, "level": 0}}
        scheduler = DetailScheduler(task)
        scheduler.schedule([note("A"), note("B"), note("A")])
        self.assertEqual(scheduler.summary(), {"created": 0, "reused": 2, "collected": 1})
        summary = scheduler.summary()
        summary["created"] = 99
        self.assertEqual(scheduler.summary()["created"], 0)

    def test_disabled_scheduling_allows_single_layer_without_cloud_calls(self):
        for level in (-1, 0, 1, 2):
            with self.subTest(level=level):
                task = FakeTask(level=level)
                scheduler = DetailScheduler(task, enabled=False)
                self.assertEqual(scheduler.schedule([note("N")]), {"created": 0, "reused": 0, "collected": 0})
                self.assertFalse(task.tasks.details or task.spawns or task.tasks.queries)

    def test_level_two_or_unknown_cannot_be_explicitly_enabled(self):
        for level in (-1, 2, 3):
            with self.assertRaisesRegex(ValueError, "二级"):
                DetailScheduler(FakeTask(level=level), enabled=True)

    def test_no_valid_note_does_not_create_an_empty_container(self):
        task = FakeTask()
        DetailScheduler(task).schedule([{"kind": "user", "id": "U"}, note("/"), {}])
        self.assertFalse(task.tasks.details or task.spawns or task.tasks.queries)

    def test_timeout_before_or_between_records_stops_new_actions(self):
        task = FakeTask(level=1)
        task.expired = True
        with self.assertRaises(TimeoutError):
            DetailScheduler(task).schedule([note("N")])
        self.assertFalse(task.tasks.details)
        task = FakeTask(level=1)
        original = task.tasks.create_detail

        def first_then_cancel(*args, **kwargs):
            result = original(*args, **kwargs)
            task.expired = True
            return result

        task.tasks.create_detail = first_then_cancel
        with self.assertRaises(TimeoutError):
            DetailScheduler(task).schedule([note("A"), note("B")])
        self.assertEqual([entry[0] for entry in task.tasks.details], ["A"])

    def test_long_valid_id_keeps_full_id_and_bounds_only_display_name(self):
        task = FakeTask(level=1)
        value = "A" * 128
        DetailScheduler(task).schedule([note(value)])
        detail_id, options = task.tasks.details[0]
        self.assertEqual(detail_id, value)
        self.assertEqual(options["params"]["note_id"], value)
        self.assertLessEqual(len(options["name"]), 128)


if __name__ == "__main__":
    unittest.main()
