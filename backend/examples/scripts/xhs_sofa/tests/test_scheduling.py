"""Scheduling business invariants, with no backend, device or queue operations."""

import sys
import unittest
from pathlib import Path


PACKAGE_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(PACKAGE_DIR))
from services.scheduling import DetailScheduler  # noqa: E402


def note(note_id):
    return {"kind": "note", "id": note_id}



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
            "duplicate": False, "collected": False, "level": 1,
            "requestedLevel": 1,
        })


class FakeTask:
    def __init__(self, level=0):
        self.task_id = 10
        self.biz_code = "xhs_sofa"
        self.level = level
        self.tasks = FakeTasks()
        self.spawns = []
        self.expired = False

    def timeout_reached(self):
        return self.expired

    def spawn_child(self, **options):
        raise AssertionError("xhs_sofa must not create a detail_group")


class SchedulingTests(unittest.TestCase):
    def test_root_registers_unique_notes_directly_without_a_group(self):
        task = FakeTask()
        scheduler = DetailScheduler(task, source_word="沙发")
        result = scheduler.schedule([note("A"), note("B"), note("A"),
                                     {"kind": "user", "id": "U"}, note("../bad"), note(123), None])
        scheduler.schedule([note("B"), note("C")])
        self.assertEqual([row[0] for row in task.tasks.details], ["A", "B", "C"])
        self.assertEqual(result, {"created": 2, "reused": 0, "collected": 0})
        self.assertTrue(all("parent_id" not in row[1] for row in task.tasks.details))
        self.assertFalse(task.spawns or task.tasks.queries)

    def test_root_keeps_raw_ids_business_and_source_word(self):
        task = FakeTask()
        DetailScheduler(task, detail_biz_code="note_detail", source_word="明确关联词").schedule([note("Abc_123-x")])
        detail_id, options = task.tasks.details[0]
        self.assertEqual(detail_id, "Abc_123-x")
        self.assertEqual(options["biz_code"], "note_detail")
        self.assertEqual(options["source_word"], "明确关联词")
        self.assertEqual(options["params"], {"action": "note", "note_id": "Abc_123-x", "source_word": "明确关联词", "spawn_details": False})
        self.assertFalse(task.spawns or task.tasks.queries)

    def test_empty_word_is_not_guessed_from_user_or_task_id(self):
        task = FakeTask()
        DetailScheduler(task).schedule([note("N")])
        self.assertEqual(task.tasks.details[0][1]["source_word"], "")

    def test_failure_does_not_mark_id_seen_and_successful_earlier_ids_are_not_repeated(self):
        task = FakeTask(level=0)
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
                task = FakeTask(level=0)
                task.tasks.responses["N"] = bad
                scheduler = DetailScheduler(task)
                with self.assertRaisesRegex(RuntimeError, "回执"):
                    scheduler.schedule([note("N")])
                self.assertEqual(scheduler.summary()["created"], 0)
                del task.tasks.responses["N"]
                scheduler.schedule([note("N")])
                self.assertEqual(len(task.tasks.details), 2)

    def test_reused_and_collected_results_count_as_success_without_uploading(self):
        task = FakeTask(level=0)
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
        for level in (-1, 1, 2, 3):
            with self.assertRaisesRegex(ValueError, "二级"):
                DetailScheduler(FakeTask(level=level), enabled=True)

    def test_no_valid_note_does_not_create_an_empty_container(self):
        task = FakeTask()
        DetailScheduler(task).schedule([{"kind": "user", "id": "U"}, note("/"), {}])
        self.assertFalse(task.tasks.details or task.spawns or task.tasks.queries)

    def test_timeout_before_or_between_records_stops_new_actions(self):
        task = FakeTask(level=0)
        task.expired = True
        with self.assertRaises(TimeoutError):
            DetailScheduler(task).schedule([note("N")])
        self.assertFalse(task.tasks.details)
        task = FakeTask(level=0)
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
        task = FakeTask(level=0)
        value = "A" * 128
        DetailScheduler(task).schedule([note(value)])
        detail_id, options = task.tasks.details[0]
        self.assertEqual(detail_id, value)
        self.assertEqual(options["params"]["note_id"], value)
        self.assertLessEqual(len(options["name"]), 128)


if __name__ == "__main__":
    unittest.main()
