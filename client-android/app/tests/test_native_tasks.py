"""Task cloud facade regressions: paging, identities, strict JSON and honest MQ results."""

import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src/main/assets/python"))
from base_task import BaseTask
from native_tasks import NativeTasks, MAX_UPLOAD_BYTES


class FakeContext:
    def __init__(self):
        self.calls = []
        self.pages = [{"items": [{"taskId": 1}], "nextCursor": 1, "hasMore": False}]
        self.active = True
        self.error = None

    def _call(self, name, *arguments):
        if self.error is not None:
            raise self.error
        if not self.active:
            raise RuntimeError("任务已取消")
        self.calls.append((name, arguments))

    def listTasks(self, *arguments):
        self._call("list", *arguments)
        page = self.pages.pop(0)
        return page if isinstance(page, str) else json.dumps(page)

    def createDetailTask(self, *arguments):
        self._call("create", *arguments)
        return '{"taskId":42,"created":true,"duplicate":false,"detailId":"note-1","level":2,"requestedLevel":2,"parentTaskId":7}'

    def uploadTaskData(self, *arguments):
        self._call("upload", *arguments)
        return '{"confirmed":true,"published":true,"duplicate":false,"messageId":"confirmed-message"}'

    def getTaskId(self): return 7
    def getBizCode(self): return "demo"
    def getParamsJson(self): return "{}"
    def getTimeoutSeconds(self): return 60
    def getRunCount(self): return 5
    def getLevel(self): return 1
    def getParentTaskId(self): return 2


class NativeTasksTests(unittest.TestCase):
    def setUp(self):
        self.ctx = FakeContext()
        self.tasks = NativeTasks(self.ctx)

    def test_list_default_and_explicit_zero_levels_are_not_confused(self):
        self.assertEqual([{"taskId": 1}], self.tasks.list()["items"])
        self.assertEqual(("list", ("", -1, "", 0, 100)), self.ctx.calls[-1])
        for level in (0, 1, 2):
            self.ctx.pages.append({"items": [], "nextCursor": 10, "hasMore": False})
            self.tasks.list("other", level=level, status="success", cursor=10, limit=2)
            self.assertEqual(("other", level, "success", 10, 2), self.ctx.calls[-1][1])

    def test_invalid_query_inputs_do_not_call_native(self):
        for options in ({"level": True}, {"level": -1}, {"level": 3}, {"limit": 0}, {"limit": 101},
                        {"cursor": True}, {"cursor": -1}, {"cursor": 1 << 63}, {"status": "deleted"}):
            with self.subTest(options=options), self.assertRaises(ValueError):
                self.tasks.list(**options)
        self.assertEqual([], self.ctx.calls)

    def test_iter_yields_all_pages_and_forwards_filters(self):
        self.ctx.pages = [
            {"items": [{"taskId": 5}], "nextCursor": 5, "hasMore": True},
            {"items": [{"taskId": 9}], "nextCursor": 9, "hasMore": False},
        ]
        self.assertEqual([5, 9], [row["taskId"] for row in self.tasks.iter("demo", level=2, limit=1)])
        self.assertEqual([0, 5], [call[1][3] for call in self.ctx.calls])
        self.assertTrue(all(call[1][1] == 2 for call in self.ctx.calls))

    def test_iter_refuses_repeated_reverse_or_empty_continuation(self):
        for page in ({"items": [{"id": 2}], "nextCursor": 0, "hasMore": True},
                     {"items": [], "nextCursor": 4, "hasMore": True}):
            self.ctx.pages = [page]
            with self.subTest(page=page), self.assertRaisesRegex(RuntimeError, "未前进"):
                list(self.tasks.iter())

    def test_bad_query_response_never_looks_like_an_empty_success(self):
        for page in ("not json", "[]", '{"items":[],"hasMore":false,"nextCursor":NaN}',
                     {"items": [], "hasMore": 0, "nextCursor": 0},
                     {"items": [1], "hasMore": False, "nextCursor": 0}):
            self.ctx.pages = [page]
            with self.subTest(page=page), self.assertRaises(RuntimeError):
                self.tasks.list()

    def test_detail_params_and_parent_mapping_do_not_mutate_the_input(self):
        params = {"title": "中文", "detail_id": "note-1"}
        result = self.tasks.create_detail("note-1", parent_id=7, biz_code="detail", name="详情", params=params, source_word="沙发")
        self.assertEqual(42, result["taskId"])
        name, args = self.ctx.calls[-1]
        self.assertEqual("create", name)
        self.assertEqual(("note-1", 7, "detail", "详情"), args[:4])
        self.assertEqual(params, json.loads(args[4]))
        self.assertEqual("沙发", args[5])
        self.tasks.create_detail("note-1")
        self.assertEqual(0, self.ctx.calls[-1][1][1])

    def test_invalid_detail_payload_is_rejected_before_native(self):
        for options in ({"params": []}, {"params": {"detail_id": "other"}}, {"params": {"value": float("nan")}},
                        {"params": {"title": "x" * 4000}}, {"parent_id": True}, {"parent_id": 0}):
            with self.subTest(options=options), self.assertRaises((ValueError, TypeError)):
                self.tasks.create_detail("note-1", **options)
        self.assertEqual([], self.ctx.calls)

    def test_detail_reuse_preserves_the_actual_task_level(self):
        for level in (0, 1, 2):
            response = {"taskId": 42, "created": False, "duplicate": True, "collected": True,
                        "level": level, "requestedLevel": 2, "parentTaskId": 0, "scheduled": False}
            self.ctx.createDetailTask = lambda *args: json.dumps(response)
            with self.subTest(level=level):
                result = self.tasks.create_detail("note-1")
                self.assertEqual(level, result["level"])
                self.assertEqual(2, result["requestedLevel"])
                self.assertIs(False, result["scheduled"])

    def test_root_creates_level_one_and_explicit_old_group_still_creates_level_two(self):
        self.ctx.getLevel = lambda: 0
        for parent, requested in ((None, 1), (7, 1), (99, 2)):
            response = {"taskId": 42, "created": True, "level": requested, "requestedLevel": requested}
            self.ctx.createDetailTask = lambda *args: json.dumps(response)
            self.assertEqual(requested, self.tasks.create_detail("note-1", parent_id=parent)["level"])
        self.ctx.createDetailTask = lambda *args: json.dumps({"taskId": 42, "created": True, "level": 2, "requestedLevel": 2})
        with self.assertRaisesRegex(RuntimeError, "层级"):
            self.tasks.create_detail("note-1")

    def test_root_reuses_existing_level_two_task_without_resetting_it(self):
        self.ctx.getLevel = lambda: 0
        self.ctx.createDetailTask = lambda *args: json.dumps({"taskId": 42, "created": False, "duplicate": True,
                                                             "collected": True, "level": 2, "requestedLevel": 1})
        self.assertEqual(2, self.tasks.create_detail("note-1")["level"])

    def test_detail_response_cannot_mislabel_a_created_task_or_unconfirmed_reuse(self):
        valid = {"taskId": 42, "created": True, "duplicate": False, "level": 2, "requestedLevel": 2}
        for changes in ({"level": 0}, {"level": 1}, {"requestedLevel": 1}, {"requestedLevel": True},
                        {"level": True}, {"taskId": True}, {"taskId": 0}, {"created": False},
                        {"created": False, "duplicate": False, "level": 0}):
            response = dict(valid, **changes)
            self.ctx.createDetailTask = lambda *args: json.dumps(response)
            with self.subTest(changes=changes), self.assertRaisesRegex(RuntimeError, "层级"):
                self.tasks.create_detail("note-1")

    def test_upload_requires_explicit_stable_key_and_preserves_utf8_json(self):
        with self.assertRaises(TypeError):
            self.tasks.upload({"title": "中文"})
        payload = [{"标题": "沙发", "count": 2}]
        result = self.tasks.upload(payload, record_key="note-1:revision-3", resource_id="note-1", source_word="沙发")
        self.assertIs(True, result["confirmed"])
        args = self.ctx.calls[-1][1]
        self.assertEqual(payload, json.loads(args[0]))
        self.assertIn("沙发", args[0])
        self.assertEqual(("note-1", "note-1:revision-3", "沙发", ""), args[1:])

    @staticmethod
    def capture(body='{"items":[{"id":"note-1"}]}', url="https://api.example.com/feed/list?cursor=3#part"):
        return {"type": "req", "request": {"url": url, "headers": {"fixture-header": "not-uploaded"}},
                "response": {"status": 200, "headers": {"fixture-response": "not-uploaded"}, "body": body}}

    def test_upload_capture_extracts_only_its_json_body_and_same_event_url(self):
        first = self.capture()
        original = json.dumps(first)
        self.tasks.upload_capture(first, record_key="stable-first", resource_id="note-1", source_word="沙发")
        args = self.ctx.calls[-1][1]
        self.assertEqual({"items": [{"id": "note-1"}]}, json.loads(args[0]))
        self.assertEqual(first["request"]["url"], args[4])
        self.assertNotIn("headers", json.loads(args[0]))
        self.assertEqual(original, json.dumps(first))
        second = self.capture(body=[{"id": "second"}], url="https://api.example.com/note/detail")
        self.tasks.upload_capture(second, record_key="stable-second")
        self.assertEqual(second["request"]["url"], self.ctx.calls[-1][1][4])
        self.assertEqual([{"id": "second"}], json.loads(self.ctx.calls[-1][1][0]))

    def test_explicit_source_endpoint_must_match_capture_but_can_drop_query_and_default_port(self):
        capture = self.capture(url="https://API.example.com:443/feed/list?cursor=3")
        explicit = "http://api.example.com:80/feed/list?different=1"
        self.tasks.upload_capture(capture, record_key="stable", source_url=explicit)
        self.assertEqual(explicit, self.ctx.calls[-1][1][4])
        for changed in ("https://other.example.com/feed/list", "https://api.example.com/other",
                        "https://api.example.com:8443/feed/list"):
            with self.subTest(changed=changed), self.assertRaisesRegex(ValueError, "冲突"):
                self.tasks.upload_capture(capture, record_key="stable", source_url=changed)
        self.assertEqual(1, len(self.ctx.calls))

    def test_normal_upload_auto_extracts_full_capture_url_without_changing_the_payload(self):
        capture = self.capture()
        self.tasks.upload(capture, record_key="stable")
        args = self.ctx.calls[-1][1]
        self.assertEqual(capture, json.loads(args[0]))
        self.assertEqual(capture["request"]["url"], args[4])
        self.tasks.upload({"items": []}, record_key="plain", source_url="https://api.example.com/feed/list")
        self.assertEqual("https://api.example.com/feed/list", self.ctx.calls[-1][1][4])

    def test_capture_body_is_not_reinterpreted_as_another_capture(self):
        nested = self.capture(url="https://other.example.com/nested")
        outer = self.capture(body=nested)
        self.tasks.upload_capture(outer, record_key="stable")
        self.assertEqual(nested, json.loads(self.ctx.calls[-1][1][0]))
        self.assertEqual(outer["request"]["url"], self.ctx.calls[-1][1][4])

    def test_upload_capture_rejects_missing_non_json_and_incomplete_bodies_without_sending(self):
        for body in (None, "", "not json", "null", "1", '"json string"', '{"invalid":NaN}',
                     {"invalid": float("inf")}, "x" * (MAX_UPLOAD_BYTES + 1)):
            with self.subTest(body_type=type(body).__name__), self.assertRaises((ValueError, TypeError)):
                self.tasks.upload_capture(self.capture(body=body), record_key="stable")
        for flag in ("bodyOmitted", "bodyTruncated", "truncated", "body_omitted", "body_truncated"):
            capture = self.capture(body={"valid": True})
            capture["response"][flag] = True
            with self.subTest(flag=flag), self.assertRaisesRegex(ValueError, "省略或截断"):
                self.tasks.upload_capture(capture, record_key="stable")
        for capture in (None, {}, {"request": {"url": "https://api.example.com/x"}}, self.capture(url="")):
            with self.subTest(capture_type=type(capture).__name__), self.assertRaises(ValueError):
                self.tasks.upload_capture(capture, record_key="stable")
        self.assertEqual([], self.ctx.calls)

    def test_source_url_validation_does_not_echo_query_or_send_invalid_input(self):
        for source in ("x" * 4097, "https://api.example.com/x?private=sentinel\n", "ftp://api.example.com/x",
                       "https://user:secret@api.example.com/x", "https://api.example.com:70000/x"):
            with self.subTest(length=len(source)), self.assertRaises(ValueError) as raised:
                self.tasks.upload({}, record_key="stable", source_url=source)
            self.assertNotIn(source, str(raised.exception))
            self.assertNotIn("private=sentinel", str(raised.exception))
        self.assertEqual([], self.ctx.calls)

    def test_invalid_upload_is_not_sent(self):
        for payload in ("{}", 3, None, {"bad": float("inf")}, {"bad": set()}, {"large": "中" * (MAX_UPLOAD_BYTES // 3 + 1)}):
            with self.subTest(type=type(payload).__name__), self.assertRaises((ValueError, TypeError)):
                self.tasks.upload(payload, record_key="stable")
        with self.assertRaises(ValueError):
            self.tasks.upload({}, record_key=" ")
        self.assertEqual([], self.ctx.calls)

    def test_upload_accepts_exact_twenty_mib_and_rejects_one_more_utf8_byte(self):
        self.assertEqual(20 * 1024 * 1024, MAX_UPLOAD_BYTES)
        # {"x":""} occupies eight UTF-8 bytes with the production compact encoder.
        for value in ("x" * (MAX_UPLOAD_BYTES - 8), "中" * ((MAX_UPLOAD_BYTES - 8) // 3)):
            self.tasks.upload({"x": value}, record_key="exact-limit")
            self.assertEqual(MAX_UPLOAD_BYTES, len(self.ctx.calls[-1][1][0].encode("utf-8")))
            before = len(self.ctx.calls)
            with self.assertRaisesRegex(ValueError, "20 MiB"):
                self.tasks.upload({"x": value + "x"}, record_key="too-large")
            self.assertEqual(before, len(self.ctx.calls))

    def test_upload_capture_uses_the_same_twenty_mib_utf8_limit(self):
        body = '{"x":"' + "x" * (MAX_UPLOAD_BYTES - 8) + '"}'
        self.tasks.upload_capture(self.capture(body=body), record_key="capture-limit")
        self.assertEqual(MAX_UPLOAD_BYTES, len(self.ctx.calls[-1][1][0].encode("utf-8")))
        before = len(self.ctx.calls)
        body = body[:-2] + 'x"}'
        with self.assertRaisesRegex(ValueError, "20 MiB"):
            self.tasks.upload_capture(self.capture(body=body), record_key="capture-too-large")
        self.assertEqual(before, len(self.ctx.calls))

    def test_unconfirmed_upload_and_native_queue_failure_are_not_successful(self):
        self.ctx.uploadTaskData = lambda *args: '{"confirmed":false,"duplicate":false,"message":"没有 broker ack"}'
        with self.assertRaisesRegex(RuntimeError, "broker ack"):
            self.tasks.upload({}, record_key="stable")
        self.ctx.error = RuntimeError("RabbitMQ 未配置")
        self.ctx.uploadTaskData = FakeContext.uploadTaskData.__get__(self.ctx)
        with self.assertRaisesRegex(RuntimeError, "RabbitMQ 未配置"):
            self.tasks.upload({}, record_key="stable")
        self.assertEqual([], self.ctx.calls)

    def test_existing_collected_resource_is_a_skip_not_a_new_confirmed_publication(self):
        self.ctx.uploadTaskData = lambda *args: '{"confirmed":false,"published":false,"duplicate":true,"skipped":true,"reason":"already_collected"}'
        result = self.tasks.upload({}, record_key="stable")
        self.assertIs(False, result["confirmed"])
        self.assertIs(True, result["skipped"])
        self.ctx.uploadTaskData = lambda *args: '{"confirmed":false,"duplicate":true}'
        with self.assertRaisesRegex(RuntimeError, "未获得"):
            self.tasks.upload({}, record_key="stable")

    def test_cached_facade_metadata_and_cancelled_calls_keep_native_lifecycle(self):
        task = BaseTask(self.ctx)
        self.assertEqual((5, 1, 2), (task.run_count, task.level, task.parent_task_id))
        self.assertIs(task.tasks, task.tasks)
        cached = task.tasks
        self.ctx.active = False
        for operation in (cached.list, lambda: cached.create_detail("note-1"),
                          lambda: cached.upload({}, record_key="stable")):
            with self.assertRaisesRegex(RuntimeError, "取消"):
                operation()
        self.assertEqual([], self.ctx.calls)


if __name__ == "__main__":
    unittest.main()
