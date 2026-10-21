"""Business-level checks for the Android script package (stdlib unittest only).

Run from the repository root with:
    python -m unittest discover -s backend/examples/scripts/xhs_sofa/tests -v
"""

import importlib
import json
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock


PACKAGE_DIR = Path(__file__).resolve().parents[1]
REPO_DIR = PACKAGE_DIR.parents[3]
RUNTIME_DIR = REPO_DIR / "client-android/app/src/main/assets/python"
sys.path.insert(0, str(PACKAGE_DIR))
sys.path.insert(0, str(RUNTIME_DIR))

app = importlib.import_module("app")
from services.capture import CaptureSession  # noqa: E402
from services.parser import COMMENTS, POSTED, SEARCH  # noqa: E402
from services.storage import save_records  # noqa: E402
from pages.note import NotePage  # noqa: E402
from pages.search import (AccountLoggedOutError, RateLimitError, SearchPage,
                          SecurityChallengeError, read_ui_nodes)  # noqa: E402
from pages.user import UserPage  # noqa: E402


class FakeContext:
    """Only the public methods that BaseTask receives from RunContext."""

    def __init__(self, params):
        self.params = params
        self.lines = []

    def getTaskId(self):
        return 123

    def getBizCode(self):
        return "xhs_sofa"

    def getParamsJson(self):
        return json.dumps(self.params, ensure_ascii=False)

    def getTimeoutSeconds(self):
        return 180

    def getRunCount(self):
        return 1

    def getLevel(self):
        return 0

    def getParentTaskId(self):
        return 0

    def log(self, line):
        self.lines.append(line)

    def timeoutReached(self):
        return False

    def remainingSeconds(self):
        return 180

    def getUi(self):
        raise AssertionError("invalid input must be rejected before UI access")

    def getHook(self):
        raise AssertionError("invalid input must be rejected before HOOK access")


class ActionValidationTests(unittest.TestCase):
    def test_search_requires_keyword(self):
        with self.assertRaisesRegex(ValueError, "keyword"):
            app.TaskClass(FakeContext({"action": "search"})).run()

    def test_note_requires_identifier(self):
        with self.assertRaisesRegex(ValueError, "note_id"):
            app.TaskClass(FakeContext({"action": "note"})).run()

    def test_user_requires_identifier(self):
        with self.assertRaisesRegex(ValueError, "user_id"):
            app.TaskClass(FakeContext({"action": "user"})).run()

    def test_unknown_action_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "action"):
            app.TaskClass(FakeContext({"action": "unknown"})).run()

    def test_identifier_cannot_be_used_as_a_deeplink_path(self):
        with self.assertRaisesRegex(ValueError, "note_id"):
            app.TaskClass(FakeContext({"action": "note", "note_id": "../other"})).run()


class RunnableContext(FakeContext):
    def __init__(self, params):
        super().__init__(params)
        self.ui = mock.Mock()
        self.hook = mock.Mock()
        self.app = mock.Mock()
        self.app.stopApp.return_value = json.dumps({"ok": True, "stoppedConfirmed": True})

    def getApp(self):
        return self.app

    def getUi(self):
        return self.ui

    def getHook(self):
        return self.hook


class StubCaptureSession:
    endpoints = (SEARCH,)

    def __init__(self, task, keyword, target_action="", target_id="", on_response=None):
        self.keyword = keyword
        self.action = app.resolve_action(task.params)
        self.target = app.resolve_target(task.params, self.action)

    def collect_for(self, seconds):
        return None

    def begin_window(self):
        pass

    def assert_no_loss(self):
        pass

    def has_parsed(self, endpoint):
        return True

    def has_seen(self, endpoint):
        return True

    def records(self):
        if self.action == "note":
            return [{"kind": "note", "id": self.target}]
        if self.action == "user":
            return [{"kind": "user", "id": self.target}]
        return []

    def summary(self):
        return {"seen": ["search"], "parsed": ["search"], "missing": [],
                "body_omitted": [], "parse_errors": {}, "records": 0,
                "note_count": 0, "comment_count": 0, "user_count": 0}


class ActionDispatchTests(unittest.TestCase):
    def setUp(self):
        # 本组只验证页面路由；真实响应/上传/派生的集成另由test_pipeline覆盖。
        delivery = mock.patch.object(app, "ResponseDelivery")
        scheduling = mock.patch.object(app, "DetailScheduler")
        self.delivery = delivery.start()
        self.scheduling = scheduling.start()
        self.addCleanup(delivery.stop)
        self.addCleanup(scheduling.stop)
        self.delivery.return_value.summary.return_value = {"uploaded": 0, "skipped": 0}
        self.scheduling.return_value.summary.return_value = {"created": 0, "reused": 0}

    def test_three_business_actions_route_to_their_pages(self):
        cases = (
            ({"action": "search", "platform_code": "xhs_note_detail", "keyword": "沙发"},
             "search", "沙发", "scroll_to_bottom"),
            ({"platform_code": "xhs_note_detail", "keyword": "note-1"},
             "note", "note-1", "open_note_detail"),
            ({"action": "user", "user_id": "user-1"},
             "user", "user-1", "open_user_detail"),
        )
        for params, action, target, method in cases:
            with self.subTest(action=action):
                ctx = RunnableContext(params)
                with (mock.patch.object(app, "CaptureSession", StubCaptureSession),
                      mock.patch.object(app, "save_records", return_value="/capture/task.jsonl"),
                      mock.patch.object(app, "SearchPage") as search,
                      mock.patch.object(app, "NotePage") as note,
                      mock.patch.object(app, "UserPage") as user):
                    search.return_value.scroll_to_bottom.return_value = (True, 2)
                    note.return_value.open_note_detail.return_value = (True, 3)
                    user.return_value.open_user_detail.return_value = (True, 4)
                    result = app.TaskClass(ctx).run()

                self.assertEqual(result["action"], action)
                self.assertEqual(result["target"], target)
                self.assertTrue(result["bottom_reached"])
                self.assertLess(len(json.dumps(result, ensure_ascii=False)), 900)
                ctx.hook.clear.assert_called_once()
                ctx.app.stopApp.assert_called_once_with("com.xingin.xhs", 10)
                if method == "scroll_to_bottom":
                    search.return_value.search.assert_called_once_with(target)
                    search.return_value.scroll_to_bottom.assert_called_once()
                    note.assert_not_called()
                    user.assert_not_called()
                elif method == "open_note_detail":
                    note.return_value.open_note_detail.assert_called_once()
                    self.assertEqual(note.return_value.open_note_detail.call_args.args[0], target)
                    search.assert_not_called()
                    user.assert_not_called()
                else:
                    user.return_value.open_user_detail.assert_called_once()
                    self.assertEqual(user.return_value.open_user_detail.call_args.args[0], target)
                    search.assert_not_called()
                    note.assert_not_called()

    def test_unfinished_auto_search_is_reported_as_failure_after_saving_records(self):
        ctx = RunnableContext({"action": "search", "keyword": "沙发"})
        with (mock.patch.object(app, "CaptureSession", StubCaptureSession),
              mock.patch.object(app, "save_records", return_value="/capture/task.jsonl") as save,
              mock.patch.object(app, "SearchPage") as search):
            search.return_value.scroll_to_bottom.return_value = (False, 3)
            with self.assertRaisesRegex(RuntimeError, "连续8次"):
                app.TaskClass(ctx).run()
        save.assert_called_once()

    def test_stop_failure_prevents_clearing_hook_or_operating_pages(self):
        for result in ({"ok": False, "message": "ROOT unavailable"},
                       {"ok": True, "stoppedConfirmed": False}):
            ctx = RunnableContext({"keyword": "沙发"})
            ctx.app.stopApp.return_value = json.dumps(result)
            with mock.patch.object(app, "SearchPage") as page, self.assertRaises(RuntimeError):
                app.TaskClass(ctx).run()
            page.assert_not_called()
            ctx.hook.clear.assert_not_called()

    def test_stop_precedes_hook_baseline_and_page_navigation(self):
        ctx = RunnableContext({"keyword": "沙发"})
        order = []
        ctx.app.stopApp.side_effect = lambda *args: order.append("stop") or json.dumps({"ok": True, "stoppedConfirmed": True})
        ctx.hook.clear.side_effect = lambda: order.append("clear")
        class Session(StubCaptureSession):
            def begin_window(self): order.append("baseline")
        with (mock.patch.object(app, "CaptureSession", Session),
              mock.patch.object(app, "save_records", return_value="/capture.jsonl"),
              mock.patch.object(app, "SearchPage") as page):
            page.return_value.search.side_effect = lambda *args: order.append("navigate")
            page.return_value.scroll_to_bottom.return_value = (True, 8)
            app.TaskClass(ctx).run()
        self.assertEqual(order[:4], ["stop", "clear", "baseline", "navigate"])

    def test_detail_response_for_another_note_cannot_complete_target_task(self):
        class WrongNoteSession(StubCaptureSession):
            def records(self):
                return [{"kind": "note", "id": "another-note"}]

        ctx = RunnableContext({"action": "note", "note_id": "target-note"})
        with (mock.patch.object(app, "CaptureSession", WrongNoteSession),
              mock.patch.object(app, "save_records", return_value="/capture/task.jsonl") as save,
              mock.patch.object(app, "NotePage") as note):
            note.return_value.open_note_detail.return_value = (True, 1)
            with self.assertRaisesRegex(RuntimeError, "ID 与本任务目标不符"):
                app.TaskClass(ctx).run()
        save.assert_called_once()


class PageStopTests(unittest.TestCase):
    @staticmethod
    def session():
        session = mock.Mock(keyword="")
        session.list_data_count.return_value = 0
        session.notes.return_value = []
        return session

    def test_cancelled_gesture_is_retried_and_eventual_end_is_required(self):
        ctx = RunnableContext({"keyword": "沙发"})
        ctx.ui.dump.return_value = json.dumps([{"text": "搜索结果"}])
        ctx.ui.scroll_down.side_effect = [False] + [True] * 8
        with mock.patch("pages.search.time.sleep"):
            reached, scrolls = SearchPage(app.TaskClass(ctx)).scroll_to_bottom(self.session())
        self.assertEqual((reached, scrolls), (True, 8))
        self.assertEqual(ctx.ui.scroll_down.call_count, 9)

    def test_repeated_cancelled_gestures_do_not_look_like_bottom(self):
        ctx = RunnableContext({"keyword": "沙发"})
        ctx.ui.dump.return_value = json.dumps([{"text": "搜索结果"}])
        ctx.ui.scroll_down.return_value = False
        with mock.patch("pages.search.time.sleep"), self.assertRaisesRegex(RuntimeError, "连续3次"):
            SearchPage(app.TaskClass(ctx)).scroll_to_bottom(self.session(), max_scrolls=3)
        self.assertEqual(ctx.ui.scroll_down.call_count, 3)

    def test_page_end_flag_does_not_replace_eight_successful_slides(self):
        ctx = RunnableContext({"keyword": "沙发"})
        ctx.ui.dump.return_value = json.dumps([{"text": "搜索结果"}])
        ctx.ui.scroll_down.return_value = True
        session = self.session()
        session.reached_end.return_value = True
        with mock.patch("pages.search.time.sleep"):
            reached, scrolls = SearchPage(app.TaskClass(ctx)).scroll_to_bottom(session)
        self.assertEqual((reached, scrolls), (True, 8))
        session.reached_end.assert_not_called()

    def test_new_list_response_resets_consecutive_idle_slides(self):
        ctx = RunnableContext({"keyword": "沙发"})
        ctx.ui.dump.return_value = "[]"
        ctx.ui.scroll_down.return_value = True
        session = self.session()
        def collect(seconds):
            if ctx.ui.scroll_down.call_count == 7:
                session.list_data_count.return_value = 1
        session.collect_for.side_effect = collect
        reached, scrolls = SearchPage(app.TaskClass(ctx)).scroll_to_bottom(session)
        self.assertEqual((reached, scrolls), (True, 15))

    def test_delayed_response_during_final_drain_resets_idle_slides(self):
        ctx = RunnableContext({"keyword": "沙发"})
        ctx.ui.dump.return_value = "[]"
        ctx.ui.scroll_down.return_value = True
        session = self.session()
        def collect(seconds):
            if seconds == 4 and ctx.ui.scroll_down.call_count == 8:
                session.list_data_count.return_value = 1
        session.collect_for.side_effect = collect
        reached, scrolls = SearchPage(app.TaskClass(ctx)).scroll_to_bottom(session)
        self.assertEqual((reached, scrolls), (True, 16))

    def test_timeout_before_idle_confirmation_cannot_succeed(self):
        ctx = RunnableContext({"keyword": "沙发"})
        ctx.ui.dump.return_value = "[]"
        ctx.ui.scroll_down.return_value = True
        ctx.timeoutReached = lambda: ctx.ui.scroll_down.call_count >= 8
        reached, slides = SearchPage(app.TaskClass(ctx)).scroll_to_bottom(self.session())
        self.assertEqual((reached, slides), (False, 8))

    def test_high_density_header_can_delegate_click_to_parent(self):
        ctx = RunnableContext({"keyword": "沙发"})
        ctx.ui.dump.return_value = json.dumps([
            {"class": "android.widget.FrameLayout", "bounds": "[0,0][1440,3200]"},
            {"text": "沙发", "class": "android.widget.TextView", "clickable": False,
             "bounds": "[80,350][1200,470]"},
            {"text": "综合"}, {"text": "最新"},
        ], ensure_ascii=False)
        self.assertTrue(SearchPage(app.TaskClass(ctx))._has_result_header("沙发"))

    def test_keyword_in_input_or_card_does_not_prove_result_page(self):
        for node in (
            {"text": "沙发", "class": "android.widget.EditText", "clickable": True,
             "bounds": "[80,100][1200,200]"},
            {"text": "沙发", "class": "android.widget.TextView", "clickable": True,
             "bounds": "[80,900][1200,1100]"},
        ):
            ctx = RunnableContext({"keyword": "沙发"})
            ctx.ui.dump.return_value = json.dumps([
                {"bounds": "[0,0][1440,3200]"}, node, {"text": "综合"}, {"text": "最新"},
            ], ensure_ascii=False)
            self.assertFalse(SearchPage(app.TaskClass(ctx))._has_result_header("沙发"))

    def test_account_logout_and_rate_limit_stop_page_work(self):
        cases = (
            ([{"text": "账号已下线"}], AccountLoggedOutError),
            ([{"text": "安全限制"}, {"text": "访问频繁，请休息"}], RateLimitError),
            ([{"text": "安全验证"}, {"text": "拖动滑块以验证"}], SecurityChallengeError),
        )
        for nodes, error_type in cases:
            with self.subTest(error=error_type.__name__):
                ctx = RunnableContext({"action": "search", "keyword": "沙发"})
                ctx.ui.dump.return_value = json.dumps(nodes, ensure_ascii=False)
                with self.assertRaises(error_type):
                    read_ui_nodes(app.TaskClass(ctx))

    def test_search_ignores_bottom_marker_and_waits_for_eight_idle_slides(self):
        ctx = RunnableContext({"action": "search", "keyword": "沙发"})
        ctx.ui.dump.return_value = json.dumps([{"text": "无更多内容"}], ensure_ascii=False)
        ctx.ui.scroll_down.return_value = True
        reached, scrolls = SearchPage(app.TaskClass(ctx)).scroll_to_bottom(self.session())
        self.assertEqual((reached, scrolls), (True, 8))

    def test_search_limit_does_not_count_as_bottom(self):
        ctx = RunnableContext({"action": "search", "keyword": "沙发"})
        ctx.ui.dump.return_value = json.dumps([{"text": "仍有更多笔记"}], ensure_ascii=False)
        ctx.ui.scroll_down.return_value = True
        with mock.patch("pages.search.time.sleep"):
            reached, scrolls = SearchPage(app.TaskClass(ctx)).scroll_to_bottom(self.session(), max_scrolls=2)
        self.assertEqual((reached, scrolls), (False, 2))
        self.assertEqual(ctx.ui.scroll_down.call_count, 2)

    def test_security_challenge_interrupts_a_scroll_gesture(self):
        ctx = RunnableContext({"action": "search", "keyword": "沙发"})
        ctx.ui.dump.side_effect = [
            json.dumps([{"text": "一条搜索结果"}], ensure_ascii=False),
            json.dumps([{"text": "安全验证"}, {"text": "拖动滑块以验证"}], ensure_ascii=False),
        ]
        ctx.ui.scroll_down.return_value = False
        with mock.patch("pages.search.time.sleep"):
            with self.assertRaises(SecurityChallengeError):
                SearchPage(app.TaskClass(ctx)).scroll_to_bottom(self.session(), max_scrolls=2)
        ctx.ui.scroll_down.assert_called_once()

    def test_note_with_zero_comments_and_user_with_no_posts_finish_immediately(self):
        def dump_after_navigation(target_nodes):
            first = iter((json.dumps([{"text": "首页"}], ensure_ascii=False),))
            target = json.dumps(target_nodes, ensure_ascii=False)
            return lambda: next(first, target)

        note_ctx = RunnableContext({"action": "note", "note_id": "note-1"})
        note_ctx.ui.launch_app.return_value = True
        note_ctx.ui.open_xhs_deeplink.return_value = True
        note_ctx.ui.foreground_package.return_value = "com.xingin.xhs"
        note_ctx.ui.dump.side_effect = dump_after_navigation([
            {"id": "com.xingin.xhs:id/avatarLayout", "text": ""},
            {"text": "评论 0"},
        ])
        reached, scrolls = NotePage(app.TaskClass(note_ctx)).open_note_detail("note-1", max_scrolls=2)
        self.assertEqual((reached, scrolls), (True, 0))
        note_ctx.ui.open_xhs_deeplink.assert_called_once_with("xhsdiscover://item/note-1")

        user_ctx = RunnableContext({"action": "user", "user_id": "user-1"})
        user_ctx.ui.launch_app.return_value = True
        user_ctx.ui.open_xhs_deeplink.return_value = True
        user_ctx.ui.foreground_package.return_value = "com.xingin.xhs"
        user_ctx.ui.dump.side_effect = dump_after_navigation([
            {"text": "笔记"}, {"text": "粉丝"}, {"text": "关注"}, {"text": "暂无笔记"},
        ])
        reached, scrolls = UserPage(app.TaskClass(user_ctx)).open_user_detail("user-1", max_scrolls=2)
        self.assertEqual((reached, scrolls), (True, 0))
        user_ctx.ui.open_xhs_deeplink.assert_called_once_with("xhsdiscover://user/user-1")


class CapturedRecordsTests(unittest.TestCase):
    def test_other_users_final_page_cannot_end_target_users_task(self):
        class Task:
            def log(self, line):
                pass

        session = CaptureSession(Task(), "", target_action="user", target_id="target-user")

        def mirror(user_id):
            return {
                "app": "com.xingin.xhs", "ts": int(time.time() * 1000),
                "request": {"url": "https://edith.xiaohongshu.com/" + POSTED,
                            "body": json.dumps({"user_id": user_id})},
                "response": {"status": 200, "body": json.dumps({"data": {
                    "items": [{"note_id": "note-1", "user": {"user_id": user_id}}],
                    "has_more": False,
                }})},
            }

        session._accept(mirror("other-user"))
        self.assertFalse(session.reached_end(POSTED))
        session._accept(mirror("target-user"))
        self.assertTrue(session.reached_end(POSTED))

    def test_empty_comment_page_needs_matching_note_request_to_end(self):
        class Task:
            pass

        session = CaptureSession(Task(), "", target_action="note", target_id="target-note")

        def mirror(note_id):
            return {
                "app": "com.xingin.xhs", "ts": int(time.time() * 1000),
                "request": {"url": "https://edith.xiaohongshu.com/" + COMMENTS,
                            "body": json.dumps({"note_id": note_id})},
                "response": {"status": 200, "body": json.dumps({"data": {
                    "comments": [], "has_more": False,
                }})},
            }

        session._accept(mirror("other-note"))
        self.assertFalse(session.reached_end(COMMENTS))
        session._accept(mirror("target-note"))
        self.assertTrue(session.reached_end(COMMENTS))

    @staticmethod
    def _search_mirror(data, *, keyword="沙发", status=200, omitted=False):
        return {
            "app": "com.xingin.xhs",
            "ts": int(time.time() * 1000),
            "request": {
                "method": "POST",
                "url": "https://edith.xiaohongshu.com/" + SEARCH,
                "body": json.dumps({"keyword": keyword}, ensure_ascii=False),
            },
            "response": {
                "status": status,
                "bodyOmitted": omitted,
                "body": json.dumps({"data": data}, ensure_ascii=False),
            },
        }

    def test_explicit_final_page_is_recorded_only_after_valid_response(self):
        session = CaptureSession(mock.Mock(), "沙发")
        self.assertFalse(session.reached_end(SEARCH))
        session._accept(self._search_mirror({"items": [], "has_more": True}))
        self.assertTrue(session.has_parsed(SEARCH))
        self.assertFalse(session.reached_end(SEARCH))
        session._accept(self._search_mirror({"items": [], "has_more": False}))
        self.assertTrue(session.reached_end(SEARCH))
        self.assertFalse(session.reached_end("api/sns/v4/note/user/posted"))

    def test_list_data_counter_measures_valid_nonempty_responses_not_unique_ids(self):
        session = CaptureSession(mock.Mock(), "沙发", target_action="search", target_id="沙发")
        valid = self._search_mirror({"items": [{"note_id": "one"}]})
        session._accept(valid)
        session._accept(valid)
        self.assertEqual(session.list_data_count(SEARCH), 2)
        self.assertEqual(len(session.notes()), 1)
        for event in (self._search_mirror({"items": []}),
                      self._search_mirror({"items": [{"note_id": "two"}]}, keyword="餐桌"),
                      self._search_mirror({"items": [{"note_id": "two"}]}, omitted=True),
                      self._search_mirror({"unknown": []}),
                      self._search_mirror({"items": [{"note_id": "two"}]}, status=500)):
            session._accept(event)
        self.assertEqual(session.list_data_count(SEARCH), 2)

    def test_camel_case_numeric_zero_marks_end_but_missing_or_string_does_not(self):
        for data, expected in (
            ({"items": []}, False),
            ({"items": [], "hasMore": "0"}, False),
            ({"items": [], "hasMore": 1}, False),
            ({"items": [], "hasMore": 0}, True),
            ({"items": [], "has_more": False, "hasMore": True}, False),
        ):
            with self.subTest(data=data):
                session = CaptureSession(mock.Mock(), "沙发")
                session._accept(self._search_mirror(data))
                self.assertTrue(session.has_parsed(SEARCH))
                self.assertEqual(session.reached_end(SEARCH), expected)

    def test_unparsed_omitted_and_other_keyword_responses_cannot_end_page(self):
        mirrors = (
            self._search_mirror({"has_more": False}),  # no recognized items structure
            self._search_mirror({"items": [], "has_more": False}, omitted=True),
            self._search_mirror({"items": [], "has_more": False}, status=500),
            self._search_mirror({"items": [], "has_more": False}, keyword="餐桌"),
        )
        for mirror in mirrors:
            with self.subTest(mirror=mirror["request"]["body"]):
                session = CaptureSession(mock.Mock(), "沙发")
                session._accept(mirror)
                self.assertFalse(session.reached_end(SEARCH))

    def test_search_capture_saves_public_records_without_request_secrets(self):
        note = {
            "note_card": {
                "note_id": "note-1",
                "title": "布艺沙发怎么选",
                "desc": "尺寸和面料笔记",
                "user": {"user_id": "author-1", "nickname": "家具作者"},
            }
        }
        mirror = {
            "app": "com.xingin.xhs",
            "ts": int(time.time() * 1000),
            "request": {
                "method": "POST",
                "url": "https://edith.xiaohongshu.com/" + SEARCH,
                "headers": {"Cookie": "SENTINEL_PRIVATE_COOKIE"},
                "body": json.dumps({"keyword": "沙发", "token": "SENTINEL_PRIVATE_TOKEN"}),
            },
            "response": {
                "status": 200,
                "headers": {"X-Private": "SENTINEL_PRIVATE_HEADER"},
                "body": json.dumps({"data": {"items": [note]}}, ensure_ascii=False),
            },
        }

        class Hook:
            def wait(self, host, path, seconds):
                return json.dumps(mirror, ensure_ascii=False)

        class Task:
            hook = Hook()

            def log(self, line):
                pass

            def timeout_reached(self):
                return False

            def remaining_seconds(self):
                return 180

        session = CaptureSession(Task(), "沙发")
        # One mirror is consumed. The fake clock then ends the bounded collection.
        with mock.patch("services.capture.time.monotonic", side_effect=[0, 0, 0, 4]):
            session.collect_for(3)
        self.assertTrue(session.has_parsed(SEARCH))
        self.assertEqual(len(session.records()), 1)

        with tempfile.TemporaryDirectory() as temp:
            entry = Path(temp) / "scripts/xhs_sofa/1/app.py"
            path = Path(save_records(str(entry), 123, session.records()))
            lines = path.read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(lines), 1)
            record = json.loads(lines[0])
            self.assertEqual(record["id"], "note-1")
            self.assertEqual(record["title"], "布艺沙发怎么选")
            self.assertEqual(record["sources"], [SEARCH])
            for secret in ("SENTINEL_PRIVATE_COOKIE", "SENTINEL_PRIVATE_TOKEN",
                           "SENTINEL_PRIVATE_HEADER"):
                self.assertNotIn(secret, lines[0])


if __name__ == "__main__":
    unittest.main()
