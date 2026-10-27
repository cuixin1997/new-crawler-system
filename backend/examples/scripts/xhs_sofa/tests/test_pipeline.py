"""Synthetic end-to-end checks: page -> real capture/parser -> dispatch/upload.

No phone, platform database, RabbitMQ or real captures are used.
"""

import copy
import importlib
import json
import sys
import time
import unittest
from pathlib import Path
from unittest import mock


PACKAGE_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(PACKAGE_DIR))
sys.path.insert(0, str(PACKAGE_DIR.parents[3] / "client-android/app/src/main/assets/python"))
app = importlib.import_module("app")
from services.capture import CaptureSession
from services.parser import COMMENTS, IMAGEFEED, POSTED, SEARCH, USER


def mirror(endpoint, data, request=None, **response_flags):
    return {
        "app": "com.xingin.xhs", "ts": int(time.time() * 1000),
        "request": {"url": "https://edith.xiaohongshu.com/" + endpoint,
                    "body": json.dumps(request or {}, ensure_ascii=False),
                    "headers": {"Cookie": "PRIVATE_SENTINEL"}},
        "response": {"status": 200, "body": json.dumps({"data": data}, ensure_ascii=False),
                     "headers": {"X-Private": "PRIVATE_SENTINEL"}, **response_flags},
    }


class Tasks:
    def __init__(self):
        self.uploads = []
        self.details = []
        self.fail_comments = False

    def upload_capture(self, capture, **kwargs):
        self.uploads.append((copy.deepcopy(capture), dict(kwargs)))
        if self.fail_comments and COMMENTS in capture["request"]["url"]:
            raise RuntimeError("synthetic broker failure")
        return {"confirmed": True, "exchangeName": "com_xingin_xhs", "queueName": "synthetic_queue"}

    def create_detail(self, detail_id, **kwargs):
        self.details.append((detail_id, kwargs))
        return {"taskId": 800 + len(self.details), "level": 2, "requestedLevel": 2,
                "created": True, "duplicate": False, "collected": False}


class Context:
    def __init__(self, params, level=1, parent=100):
        self.params, self.level, self.parent = params, level, parent
        self.lines = []

    def getTaskId(self): return 123
    def getBizCode(self): return "xhs_sofa"
    def getParamsJson(self): return json.dumps(self.params, ensure_ascii=False)
    def getTimeoutSeconds(self): return 600
    def getRunCount(self): return 3
    def getLevel(self): return self.level
    def getParentTaskId(self): return self.parent
    def timeoutReached(self): return False
    def remainingSeconds(self): return 600
    def log(self, text): self.lines.append(text)
    def sleepSeconds(self, seconds): pass


class PipelineTests(unittest.TestCase):
    def execute(self, params, events, *, reached=True, tasks=None, level=0, stats=None):
        ctx = Context(params, level=level)
        task = app.TaskClass(ctx)
        task._native_tasks = tasks or Tasks()
        task._native_hook = mock.Mock()
        task._native_app = mock.Mock()
        task._native_app.stop.return_value = {"stoppedConfirmed": True}
        healthy = {"started": True, "dropped": 0, "buffered": 0, "targetReady": True,
                   "targets": [{"app": "com.xingin.xhs", "dropped": 0}]}
        task._native_hook.stats.side_effect = stats or [healthy, healthy]

        def page_result(*args):
            session = args[-1]
            for event in events:
                session._accept(event)
            return reached, 2

        patches = [
            mock.patch.object(CaptureSession, "collect_for", return_value=None),
            mock.patch.object(app, "save_records", return_value="/private/captures/task.jsonl"),
            mock.patch.object(app, "SearchPage"),
            mock.patch.object(app, "NotePage"),
            mock.patch.object(app, "UserPage"),
        ]
        with patches[0], patches[1], patches[2] as search, patches[3] as note, patches[4] as user:
            search.return_value.scroll_to_bottom.side_effect = page_result
            note.return_value.open_note_detail.side_effect = page_result
            user.return_value.open_user_detail.side_effect = page_result
            result = task.run()
        return result, task._native_tasks, ctx

    @staticmethod
    def note_events():
        return [
            mirror(IMAGEFEED, {"note_list": [{"note_id": "note-1", "title": "公开笔记"}]},
                   {"note_id": "note-1"}),
            mirror(COMMENTS, {"comments": [{"id": "comment-1", "content": "公开评论"}],
                              "has_more": True}, {"note_id": "note-1", "cursor": ""}),
            mirror(COMMENTS, {"comments": [], "has_more": False},
                   {"note_id": "note-1", "cursor": "next"}),
        ]

    def test_note_acknowledges_primary_only_after_all_comment_pages(self):
        result, tasks, _ = self.execute({"action": "note", "note_id": "note-1",
                                         "source_word": "沙发"}, self.note_events())
        resources = [kwargs["resource_id"] for _, kwargs in tasks.uploads]
        self.assertEqual(resources[-1], "note-1")
        self.assertTrue(all(value.startswith("capture:") for value in resources[:-1]))
        self.assertEqual(len(tasks.uploads), 3)
        self.assertEqual(result["uploaded"], 3)
        self.assertEqual(tasks.details, [])
        self.assertLess(len(json.dumps(result, ensure_ascii=False)), 900)
        for capture, kwargs in tasks.uploads:
            self.assertNotIn("PRIVATE_SENTINEL", json.dumps(capture))
            self.assertEqual(kwargs["source_word"], "沙发")

    def test_empty_or_unrelated_primary_reports_exact_reason_without_completing_note(self):
        for data, expected in [({"note_list": []}, "空笔记列表或笔记缺少ID"),
                               ({"note_list": [{"title": "missing ID"}]}, "空笔记列表或笔记缺少ID"),
                               ({"note_list": [{"id": "other-note"}]}, "笔记ID与本任务不匹配")]:
            with self.subTest(data=data):
                tasks = Tasks()
                events = [mirror(IMAGEFEED, data, {"note_id": "note-1"}),
                          mirror(COMMENTS, {"comments": [], "has_more": False}, {"note_id": "note-1"})]
                with self.assertRaisesRegex(RuntimeError, expected):
                    self.execute({"action": "note", "note_id": "note-1"}, events, tasks=tasks)
                self.assertNotIn("note-1", [kwargs["resource_id"] for _, kwargs in tasks.uploads])

    def test_unrelated_prefetch_does_not_poison_later_matching_primary(self):
        events = [mirror(IMAGEFEED, {"note_list": [{"id": "other-note"}]}, {"note_id": "note-1"})]
        result, tasks, _ = self.execute({"action": "note", "note_id": "note-1"}, events + self.note_events())
        self.assertTrue(result["bottom_reached"])
        self.assertEqual([kwargs["resource_id"] for _, kwargs in tasks.uploads][-1], "note-1")

    def test_incomplete_note_never_marks_note_collected(self):
        tasks = Tasks()
        with self.assertRaisesRegex(RuntimeError, "未确认到底"):
            self.execute({"action": "note", "note_id": "note-1"},
                         self.note_events(), reached=False, tasks=tasks)
        self.assertTrue(tasks.uploads)
        self.assertNotIn("note-1", [kwargs["resource_id"] for _, kwargs in tasks.uploads])

    def test_lost_or_buffered_mirrors_block_permanent_note_completion(self):
        healthy = {"started": True, "dropped": 0, "buffered": 0, "targetReady": True,
                   "targets": [{"app": "com.xingin.xhs", "dropped": 0}]}
        damaged = [dict(healthy, dropped=1), dict(healthy, buffered=1),
                   dict(healthy, targetReady=False),
                   dict(healthy, targets=[{"app": "com.xingin.xhs", "dropped": 1}])]
        for final_stats in damaged:
            with self.subTest(stats=final_stats):
                tasks = Tasks()
                with self.assertRaisesRegex(RuntimeError, "HOOK"):
                    self.execute({"action": "note", "note_id": "note-1"},
                                 self.note_events(), tasks=tasks, stats=[healthy, final_stats])
                self.assertNotIn("note-1", [kw["resource_id"] for _, kw in tasks.uploads])

    def test_failed_comment_publish_does_not_complete_primary(self):
        tasks = Tasks()
        tasks.fail_comments = True
        with self.assertRaises(Exception):
            self.execute({"action": "note", "note_id": "note-1"}, self.note_events(), tasks=tasks)
        resources = [kwargs["resource_id"] for _, kwargs in tasks.uploads]
        self.assertTrue(resources)
        self.assertNotIn("note-1", resources)
        self.assertEqual(len({kwargs["record_key"] for _, kwargs in tasks.uploads}), 1)

    def test_search_creates_all_unique_note_details_and_preserves_keyword(self):
        events = [mirror(SEARCH, {"items": [{"note_id": "note-1"}, {"note_id": "note-2"},
                                            {"note_id": "note-1"}], "has_more": False},
                         {"keyword": "沙发"})]
        result, tasks, _ = self.execute({"action": "search", "keyword": "沙发"}, events)
        self.assertEqual([note_id for note_id, _ in tasks.details], ["note-1", "note-2"])
        self.assertEqual(result["details_created"], 2)
        for note_id, kwargs in tasks.details:
            self.assertEqual(kwargs["params"]["note_id"], note_id)
            self.assertEqual(kwargs["params"]["source_word"], "沙发")
            self.assertFalse(kwargs["params"]["spawn_details"])
        self.assertTrue(tasks.uploads[0][1]["resource_id"].startswith("capture:"))

    def test_single_layer_search_uploads_without_creating_children(self):
        event = mirror(SEARCH, {"items": [{"note_id": "note-1"}]}, {"keyword": "沙发"})
        _, tasks, _ = self.execute({"keyword": "沙发", "spawn_details": False}, [event], level=0)
        self.assertEqual(len(tasks.uploads), 1)
        self.assertEqual(tasks.details, [])

    def test_unverified_search_keyword_cannot_upload_or_create_sources(self):
        tasks = Tasks()
        event = mirror(SEARCH, {"items": [{"note_id": "wrong-note"}], "has_more": False})
        with self.assertRaisesRegex(RuntimeError, "解析失败"):
            self.execute({"keyword": "沙发"}, [event], tasks=tasks)
        self.assertEqual(tasks.uploads, [])
        self.assertEqual(tasks.details, [])

    def test_comment_payload_cannot_contradict_explicit_note_request(self):
        tasks = Tasks()
        wrong = mirror(COMMENTS, {"comments": [{"id": "comment-other", "note_id": "wrong-note"}],
                                  "has_more": False}, {"note_id": "note-1"})
        with self.assertRaisesRegex(RuntimeError, "解析失败"):
            self.execute({"action": "note", "note_id": "note-1"},
                         [self.note_events()[0], wrong], tasks=tasks)
        self.assertEqual(tasks.uploads, [])

    def test_posted_author_cannot_contradict_explicit_user_request(self):
        tasks = Tasks()
        wrong = mirror(POSTED, {"items": [{"note_id": "wrong-note", "user": {"user_id": "other"}}],
                               "has_more": False}, {"user_id": "user-1"})
        with self.assertRaisesRegex(RuntimeError, "解析失败"):
            self.execute({"action": "user", "user_id": "user-1"}, [wrong], tasks=tasks)
        self.assertEqual(tasks.uploads, [])
        self.assertEqual(tasks.details, [])

    def test_user_uploads_own_posts_and_completes_profile_last(self):
        events = [mirror(USER, {"user_id": "user-1", "nickname": "公开作者"}, {"user_id": "user-1"}),
                  mirror(POSTED, {"items": [{"note_id": "wrong-note", "user": {"user_id": "other"}}]},
                         {"user_id": "other"}),
                  mirror(POSTED, {"items": [{"note_id": "note-1", "user": {"user_id": "user-1"}}],
                                  "has_more": False}, {"user_id": "user-1"})]
        _, tasks, _ = self.execute({"action": "user", "user_id": "user-1",
                                    "source_word": "沙发"}, events)
        self.assertEqual([note_id for note_id, _ in tasks.details], ["note-1"])
        self.assertEqual(len(tasks.uploads), 2)
        self.assertEqual(tasks.uploads[-1][1]["resource_id"], "user:user-1")

    def test_truncated_page_or_unknown_schema_prevents_primary_completion(self):
        invalid = [mirror(COMMENTS, {"comments": []}, {"note_id": "note-1"}, bodyTruncated=True),
                   mirror(COMMENTS, {"unexpected_schema": True}, {"note_id": "note-1"})]
        for event in invalid:
            with self.subTest(event=event["response"].get("bodyTruncated")):
                tasks = Tasks()
                events = [self.note_events()[0], event, self.note_events()[-1]]
                with self.assertRaisesRegex(RuntimeError, "省略、截断或解析失败"):
                    self.execute({"action": "note", "note_id": "note-1"}, events, tasks=tasks)
                self.assertNotIn("note-1", [kw["resource_id"] for _, kw in tasks.uploads])

    def test_internal_group_finishes_without_accessing_ui_or_hook(self):
        task = app.TaskClass(Context({"action": "detail_group", "_xhs_detail_group": 1,
                                      "_source_task_id": 100}, level=1))
        self.assertEqual(task.run(), {"action": "detail_group", "parent_task_id": 100})

    def test_invalid_dispatch_options_fail_before_page_access(self):
        for params, level in [({"keyword": "沙发", "spawn_details": "false"}, 0),
                              ({"keyword": "沙发", "spawn_details": True}, 2),
                              ({"action": "detail_group", "_xhs_detail_group": 1,
                                "_source_task_id": 999}, 1)]:
            with self.subTest(params=params):
                with self.assertRaises(ValueError):
                    app.TaskClass(Context(params, level)).run()

    def test_callback_value_error_is_not_swallowed_by_hook_collection(self):
        task = mock.Mock()
        task.timeout_reached.return_value = False
        task.remaining_seconds.return_value = 100
        task.hook.wait.return_value = json.dumps(mirror(SEARCH, {"items": []}, {"keyword": "沙发"}))
        session = CaptureSession(task, "沙发", on_response=mock.Mock(side_effect=ValueError("publish failed")))
        with self.assertRaisesRegex(ValueError, "publish failed"):
            session.collect_for(3)


if __name__ == "__main__":
    unittest.main()
