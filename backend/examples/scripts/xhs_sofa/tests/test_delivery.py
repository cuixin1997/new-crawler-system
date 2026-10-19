"""Synthetic response delivery checks; no device, platform tasks or RabbitMQ connection."""

import copy
import json
from concurrent.futures import CancelledError
from pathlib import Path
import sys
import unittest

PACKAGE_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(PACKAGE_DIR))
sys.path.insert(0, str(PACKAGE_DIR.parents[3] / "client-android/app/src/main/assets/python"))

from native_tasks import NativeTasks
from services.delivery import MAX_RESPONSE_BYTES, ResponseDelivery
from services.parser import COMMENTS, DETAIL, IMAGEFEED, POSTED, SEARCH, USER


def capture(endpoint=DETAIL, body=None, query="cursor=first"):
    if body is None:
        body = {"data": {"items": [{"id": "note_1"}]}, "ok": True}
    return {"app": "com.xingin.xhs", "id": "fixture-event", "ts": 1,
            "request": {"url": "https://edith.xiaohongshu.com/" + endpoint + "?" + query,
                        "headers": {"fixture-request": "must-not-be-uploaded"}},
            "response": {"status": 200, "body": body,
                         "headers": {"fixture-response": "must-not-be-uploaded"}}}


class Uploader:
    def __init__(self):
        self.calls = []
        self.outcomes = []
        self.on_call = None

    def upload_capture(self, packet, **arguments):
        self.calls.append((copy.deepcopy(packet), arguments.copy()))
        if self.on_call:
            self.on_call(packet)
        result = self.outcomes.pop(0) if self.outcomes else {
            "confirmed": True, "queueName": "fixture_queue", "exchangeName": "com_xingin_xhs"}
        if isinstance(result, BaseException):
            raise result
        return result


class Task:
    def __init__(self):
        self.tasks = Uploader()
        self.stopped = False
        self.remaining = 60
        self.logs = []
        self.sleeps = []
        self.on_sleep = None

    def timeout_reached(self): return self.stopped
    def remaining_seconds(self): return self.remaining
    def log(self, line): self.logs.append(line)

    def sleep(self, seconds):
        self.sleeps.append(seconds)
        if self.on_sleep:
            self.on_sleep()


class DeliveryTests(unittest.TestCase):
    def setUp(self):
        self.task = Task()
        self.delivery = ResponseDelivery(self.task, "note", "note_1", source_word="沙发")
        self.note_records = [{"kind": "note", "id": "note_1"}]

    def test_note_primary_is_sent_last_after_comment_pages(self):
        self.delivery.accept(capture(), DETAIL, self.note_records)
        self.assertEqual([], self.task.tasks.calls)
        self.assertIs(True, self.delivery.summary()["pending_primary"])
        self.delivery.accept(capture(COMMENTS, {"data": {"comments": [{"id": "c1"}]}}), COMMENTS, [])
        self.delivery.accept(capture(COMMENTS, {"data": {"comments": [{"id": "c2"}]}}), COMMENTS, [])
        self.assertTrue(all(args["resource_id"].startswith("capture:") for _, args in self.task.tasks.calls))
        result = self.delivery.finalize()
        self.assertEqual(3, len(self.task.tasks.calls))
        self.assertEqual("note_1", self.task.tasks.calls[-1][1]["resource_id"])
        self.assertEqual("沙发", self.task.tasks.calls[-1][1]["source_word"])
        self.assertEqual((3, True, False), (result["uploaded"], result["primary_complete"], result["pending_primary"]))
        self.assertEqual(["fixture_queue"], result["queue_names"])
        self.assertEqual(["com_xingin_xhs"], result["exchange_names"])
        self.assertEqual(result, self.delivery.finalize())
        self.assertEqual(3, len(self.task.tasks.calls))

    def test_identical_primary_does_not_leak_as_an_auxiliary_resource(self):
        first = capture(body=' {"ok":true,"data":{"id":"note_1"}} ')
        repeat = capture(body={"data": {"id": "note_1"}, "ok": True}, query="different=second#fragment")
        repeat["request"]["url"] = repeat["request"]["url"].replace("https://edith", "http://EDITH").replace(".com/", ".com:80/")
        self.delivery.accept(first, DETAIL, self.note_records)
        self.delivery.accept(repeat, DETAIL, self.note_records)
        self.assertEqual([], self.task.tasks.calls)
        self.assertEqual(1, self.delivery.summary()["duplicates"])
        self.delivery.finalize()
        self.assertEqual(1, len(self.task.tasks.calls))
        self.assertEqual("note_1", self.task.tasks.calls[0][1]["resource_id"])

    def test_later_different_detail_response_is_auxiliary(self):
        self.delivery.accept(capture(), DETAIL, self.note_records)
        self.delivery.accept(capture(IMAGEFEED, {"data": {"id": "note_1", "extra": 1}}), IMAGEFEED, self.note_records)
        self.assertTrue(self.task.tasks.calls[0][1]["resource_id"].startswith("capture:"))
        self.delivery.finalize()
        self.assertEqual("note_1", self.task.tasks.calls[-1][1]["resource_id"])

    def test_search_uses_only_capture_resources_and_stable_canonical_deduplication(self):
        delivery = ResponseDelivery(self.task, "search", "沙发")
        first = capture(SEARCH, '{"b":2,"a":1}')
        second = capture(SEARCH, {"a": 1, "b": 2}, query="cursor=other")
        delivery.accept(first, SEARCH, [])
        delivery.accept(second, SEARCH, [])
        delivery.accept(capture(SEARCH, {"a": 1, "b": 3}), SEARCH, [])
        self.assertEqual(2, len(self.task.tasks.calls))
        ids = [args["resource_id"] for _, args in self.task.tasks.calls]
        self.assertEqual(2, len(set(ids)))
        self.assertTrue(all(value.startswith("capture:") for value in ids))
        self.assertEqual(1, delivery.finalize()["duplicates"])

    def test_same_json_at_different_endpoints_has_independent_capture_resources(self):
        delivery = ResponseDelivery(self.task, "search", "沙发")
        for endpoint in (SEARCH, COMMENTS):
            delivery.accept(capture(endpoint, {"items": []}), endpoint, [])
        self.assertNotEqual(self.task.tasks.calls[0][1]["resource_id"], self.task.tasks.calls[1][1]["resource_id"])

    def test_auxiliary_resources_are_scoped_to_the_logical_target(self):
        for target in ("note_1", "note_2"):
            ResponseDelivery(self.task, "note", target).accept(capture(COMMENTS, {"comments": []}), COMMENTS, [])
        first, second = [args for _, args in self.task.tasks.calls]
        self.assertTrue(first["resource_id"].startswith("capture:note:note_1:"))
        self.assertTrue(second["resource_id"].startswith("capture:note:note_2:"))
        self.assertNotEqual(first["resource_id"], second["resource_id"])
        self.assertNotEqual(first["record_key"], second["record_key"])
        self.assertEqual(first["resource_id"].split(":")[-1], second["resource_id"].split(":")[-1])
        third = ResponseDelivery(self.task, "note", "note_1", source_word="另一个来源词")
        third.accept(capture(COMMENTS, {"comments": []}), COMMENTS, [])
        self.assertEqual(first["resource_id"], self.task.tasks.calls[-1][1]["resource_id"])

    def test_search_scope_hashes_the_keyword_and_keeps_resource_ids_bounded(self):
        for keyword in ("沙发", "桌子"):
            ResponseDelivery(self.task, "search", keyword).accept(capture(SEARCH, {"items": []}), SEARCH, [])
        first, second = [args["resource_id"] for _, args in self.task.tasks.calls]
        self.assertTrue(first.startswith("capture:search:"))
        self.assertNotIn("沙发", first)
        self.assertNotEqual(first, second)
        self.assertLessEqual(len(first), 256)
        ResponseDelivery(self.task, "note", "n" * 128).accept(capture(COMMENTS), COMMENTS, [])
        self.assertLessEqual(len(self.task.tasks.calls[-1][1]["resource_id"]), 256)

    def test_user_primary_has_its_own_prefix_and_does_not_complete_note_resources(self):
        delivery = ResponseDelivery(self.task, "user", "user_1")
        delivery.accept(capture(USER), USER, [{"kind": "user", "id": "user_1"}])
        delivery.accept(capture(POSTED), POSTED, self.note_records)
        self.assertTrue(self.task.tasks.calls[0][1]["resource_id"].startswith("capture:"))
        delivery.finalize()
        self.assertEqual("user:user_1", self.task.tasks.calls[-1][1]["resource_id"])

    def test_wrong_or_missing_primary_prevents_completion(self):
        for action, endpoint, records in (("note", DETAIL, [{"kind": "note", "id": "other"}]),
                                          ("user", USER, [{"kind": "user", "id": "other"}])):
            task = Task()
            delivery = ResponseDelivery(task, action, "expected")
            delivery.accept(capture(endpoint), endpoint, records)
            with self.subTest(action=action), self.assertRaisesRegex(RuntimeError, "主响应"):
                delivery.finalize()
            self.assertTrue(all(args["resource_id"].startswith("capture:") for _, args in task.tasks.calls))

    def test_deferred_primary_freezes_body_and_origin_without_headers(self):
        packet = capture()
        original_url = packet["request"]["url"]
        original_body = copy.deepcopy(packet["response"]["body"])
        self.delivery.accept(packet, DETAIL, self.note_records)
        packet["request"]["url"] = "https://other.example.com/changed"
        packet["response"]["body"]["ok"] = False
        self.delivery.finalize()
        sent, _ = self.task.tasks.calls[0]
        self.assertEqual(original_url, sent["request"]["url"])
        self.assertEqual(original_body, sent["response"]["body"])
        self.assertEqual({"request", "response"}, set(sent))
        self.assertEqual({"url"}, set(sent["request"]))
        self.assertEqual({"status", "body"}, set(sent["response"]))

    def test_transient_retries_keep_the_same_key_resource_body_and_word(self):
        self.task.tasks.outcomes = [OSError("private fixture message"), RuntimeError("another private message")]
        self.task.tasks.on_call = lambda packet: packet["response"]["body"].update({"mutation": True})
        delivery = ResponseDelivery(self.task, "search", "沙发", source_word="继承词")
        delivery.accept(capture(SEARCH, {"items": []}), SEARCH, [])
        self.assertEqual(3, len(self.task.tasks.calls))
        self.assertTrue(all(call == self.task.tasks.calls[0] for call in self.task.tasks.calls))
        self.assertEqual("继承词", self.task.tasks.calls[0][1]["source_word"])
        self.assertEqual([0.25, 0.5], self.task.sleeps)
        self.assertEqual(2, delivery.summary()["retries"])
        self.assertTrue(all("private" not in line for line in self.task.logs))
        self.assertTrue(any("OSError" in line for line in self.task.logs))

    def test_exhausted_auxiliary_delivery_failure_cannot_finalize_the_primary(self):
        self.delivery.accept(capture(), DETAIL, self.note_records)
        errors = [RuntimeError("temporary 1"), RuntimeError("temporary 2"), RuntimeError("final failure")]
        self.task.tasks.outcomes = errors.copy()
        with self.assertRaises(RuntimeError) as accepted:
            self.delivery.accept(capture(COMMENTS), COMMENTS, [])
        self.assertIs(errors[-1], accepted.exception)
        with self.assertRaises(RuntimeError) as finalized:
            self.delivery.finalize()
        self.assertIs(errors[-1], finalized.exception)
        self.assertEqual(3, len(self.task.tasks.calls))
        self.assertTrue(all(args["resource_id"].startswith("capture:") for _, args in self.task.tasks.calls))
        self.assertIs(False, self.delivery.summary()["primary_complete"])

    def test_non_retryable_errors_and_lifecycle_stop_do_not_retry(self):
        class BusinessError(RuntimeError):
            code = 400
        for error in (ValueError("invalid"), TypeError("invalid"), BusinessError("denied"),
                      CancelledError("cancelled"), InterruptedError("interrupted")):
            task = Task()
            task.tasks.outcomes = [error]
            delivery = ResponseDelivery(task, "search", "沙发")
            with self.subTest(kind=type(error).__name__), self.assertRaises(type(error)):
                delivery.accept(capture(SEARCH), SEARCH, [])
            self.assertEqual(1, len(task.tasks.calls))
            self.assertEqual([], task.sleeps)
        self.task.tasks.outcomes = [RuntimeError("native call stopped")]
        self.task.tasks.on_call = lambda _: setattr(self.task, "stopped", True)
        with self.assertRaisesRegex(RuntimeError, "stopped"):
            self.delivery.accept(capture(COMMENTS), COMMENTS, [])
        self.assertEqual(1, len(self.task.tasks.calls))
        self.assertEqual([], self.task.sleeps)

    def test_preexpired_task_and_cancelled_retry_wait_never_start_another_upload(self):
        self.task.remaining = 0
        with self.assertRaises(CancelledError):
            self.delivery.accept(capture(), DETAIL, self.note_records)
        self.assertEqual([], self.task.tasks.calls)
        task = Task()
        task.tasks.outcomes = [RuntimeError("transient")]
        task.on_sleep = lambda: setattr(task, "stopped", True)
        delivery = ResponseDelivery(task, "search", "沙发")
        with self.assertRaises(CancelledError):
            delivery.accept(capture(SEARCH), SEARCH, [])
        self.assertEqual(1, len(task.tasks.calls))

    def test_invalid_response_is_rejected_before_upload_and_latches_failure(self):
        invalid = []
        for body in ("", "invalid JSON", "null", "42", '"text"', '{"bad":NaN}', {"bad": float("inf")},
                     {"large": "中" * (MAX_RESPONSE_BYTES // 3 + 1)}):
            invalid.append(capture(COMMENTS, body))
        for flag in ("bodyOmitted", "bodyTruncated", "truncated", "body_omitted", "body_truncated"):
            packet = capture(COMMENTS)
            packet["response"][flag] = True
            invalid.append(packet)
        packet = capture(COMMENTS)
        packet["response"]["status"] = 500
        invalid.append(packet)
        for packet in invalid:
            task = Task()
            delivery = ResponseDelivery(task, "search", "沙发")
            with self.subTest(packet_status=packet["response"]["status"]), self.assertRaises(ValueError) as initial:
                delivery.accept(packet, COMMENTS, [])
            with self.assertRaises(ValueError) as final:
                delivery.finalize()
            self.assertIs(initial.exception, final.exception)
            self.assertEqual([], task.tasks.calls)

    def test_twenty_mib_exact_utf8_boundary_and_one_extra_byte(self):
        self.assertEqual(20 * 1024 * 1024, MAX_RESPONSE_BYTES)
        overhead = len(json.dumps({"pad": ""}, separators=(",", ":")).encode("utf-8"))
        available = MAX_RESPONSE_BYTES - overhead
        for multibyte in (False, True):
            if multibyte:
                padding = "中" * (available // 3) + "x" * (available % 3)
            else:
                padding = "x" * available
            body = {"pad": padding}
            self.assertEqual(MAX_RESPONSE_BYTES, len(json.dumps(body, ensure_ascii=False,
                                                               separators=(",", ":")).encode("utf-8")))
            task = Task()
            delivery = ResponseDelivery(task, "search", "沙发")
            delivery.accept(capture(SEARCH, body), SEARCH, [])
            delivery.finalize()
            self.assertEqual(1, delivery.summary()["uploaded"])
            task.tasks.calls.clear()
            body["pad"] += "x"
            rejected = ResponseDelivery(Task(), "search", "沙发")
            with self.assertRaisesRegex(ValueError, "20 MiB"):
                rejected.accept(capture(SEARCH, body), SEARCH, [])
            self.assertEqual(0, rejected.summary()["uploaded"])

    def test_bom_json_is_complete_and_url_validation_never_echoes_query(self):
        delivery = ResponseDelivery(self.task, "search", "沙发")
        delivery.accept(capture(SEARCH, '\ufeff{"items":[]}'), SEARCH, [])
        self.assertEqual({"items": []}, self.task.tasks.calls[0][0]["response"]["body"])
        packet = capture(SEARCH)
        packet["request"]["url"] += "\nprivate-query"
        with self.assertRaises(ValueError) as raised:
            delivery.accept(packet, SEARCH, [])
        self.assertNotIn("private-query", str(raised.exception))

    def test_known_collected_skip_is_honest_but_unconfirmed_reply_never_completes(self):
        self.delivery.accept(capture(), DETAIL, self.note_records)
        self.task.tasks.outcomes = [{"confirmed": False, "duplicate": True, "skipped": True, "reason": "already_collected"}]
        result = self.delivery.finalize()
        self.assertEqual((0, 1, True), (result["uploaded"], result["skipped"], result["primary_complete"]))
        task = Task()
        task.tasks.outcomes = [{"accepted": True}] * 3
        delivery = ResponseDelivery(task, "note", "note_1")
        delivery.accept(capture(), DETAIL, self.note_records)
        with self.assertRaisesRegex(RuntimeError, "确认"):
            delivery.finalize()
        self.assertIs(False, delivery.summary()["primary_complete"])

    def test_real_native_facade_uploads_only_body_and_carries_url_as_routing_metadata(self):
        class Context:
            def __init__(self): self.calls = []
            def uploadTaskData(self, *arguments):
                self.calls.append(arguments)
                return '{"confirmed":true,"queueName":"api_notes","exchangeName":"com_xingin_xhs"}'
        context = Context()
        self.task.tasks = NativeTasks(context)
        packet = capture()
        self.delivery.accept(packet, DETAIL, self.note_records)
        self.delivery.finalize()
        args = context.calls[0]
        self.assertEqual(packet["response"]["body"], json.loads(args[0]))
        self.assertEqual("note_1", args[1])
        self.assertEqual("沙发", args[3])
        self.assertEqual(packet["request"]["url"], args[4])
        self.assertNotIn("must-not-be-uploaded", args[0])
        self.assertNotIn("cursor=first", args[0])

    def test_constructor_and_post_finalization_admission_are_bounded(self):
        for attempts in (0, 4, True):
            with self.subTest(attempts=attempts), self.assertRaises(ValueError):
                ResponseDelivery(self.task, "search", "沙发", attempts=attempts)
        for action, target in (("note", "capture:reserved"), ("note", "user:reserved"), ("user", "bad/id")):
            with self.subTest(action=action, target=target), self.assertRaisesRegex(ValueError, "目标 ID"):
                ResponseDelivery(self.task, action, target)
        delivery = ResponseDelivery(self.task, "search", "沙发")
        delivery.finalize()
        with self.assertRaisesRegex(RuntimeError, "已经结束"):
            delivery.accept(capture(SEARCH), SEARCH, [])
        self.assertEqual([], self.task.tasks.calls)


if __name__ == "__main__":
    unittest.main()
