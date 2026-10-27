"""Comment loading/gesture recovery with synthetic pages, no device or network."""

import json
import sys
import unittest
from pathlib import Path


PACKAGE_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(PACKAGE_DIR))
from pages.note import COMMENT_STALL_ATTEMPTS, NotePage
from pages.search import SecurityChallengeError


DETAIL = [{"id": "com.xingin.xhs:id/avatarLayout"}, {"text": "评论 10"}]
BOTTOM = [{"text": "- 到底了 -"}]


class PageUi:
    def __init__(self):
        self.page = DETAIL
        self.dumps = 0
        self.scrolls = 0
        self.on_scroll = lambda count: True
        self.opens = 0

    def launch_app(self, package): return True
    def foreground_package(self): return "com.xingin.xhs"
    def open_xhs_deeplink(self, link):
        self.opens += 1
        return True

    def dump(self):
        self.dumps += 1
        return json.dumps([{"text": "首页"}] if self.dumps == 1 else self.page,
                          ensure_ascii=False)

    def scroll_down(self):
        self.scrolls += 1
        return self.on_scroll(self.scrolls)


class Task:
    def __init__(self):
        self.ui = PageUi()
        self.logs = []
        self.progresses = []
        self.sleeps = []
        self.expired = False
        self.remaining = 180
        self.on_sleep = lambda seconds: None

    def timeout_reached(self): return self.expired
    def remaining_seconds(self): return self.remaining
    def log(self, line): self.logs.append(line)
    def progress(self, stage, **counts): self.progresses.append((stage, counts))

    def sleep(self, seconds):
        self.sleeps.append(seconds)
        self.on_sleep(seconds)


class Session:
    def __init__(self):
        self.ended = False
        self.rows = []
        self.collects = []
        self.on_collect = lambda seconds: None
        self.primary_ready = True

    def records(self): return list(self.rows)
    def reached_end(self, endpoint): return self.ended
    def has_parsed(self, endpoint): return self.primary_ready
    def summary(self): return {"seen": ["imagefeed"], "parsed": [], "target_rejections": {"imagefeed": "主响应返回空笔记列表或笔记缺少ID"}}

    def collect_for(self, seconds):
        self.collects.append(seconds)
        self.on_collect(seconds)


class NoteRecoveryTests(unittest.TestCase):
    def test_failed_gesture_new_snapshot_at_bottom_finishes_without_extra_gesture(self):
        task = Task()
        def gesture(count):
            task.ui.page = BOTTOM
            return False
        task.ui.on_scroll = gesture
        self.assertEqual(NotePage(task).open_note_detail("note-1"), (True, 0))
        self.assertEqual(task.ui.scrolls, 1)
        self.assertEqual(task.ui.dumps, 4)
        self.assertEqual(task.progresses, [])

    def test_failed_gesture_delayed_zero_comments_finishes(self):
        task = Task()
        task.ui.on_scroll = lambda count: setattr(task.ui, "page", [{"text": "评论 0"}]) or False
        self.assertEqual(NotePage(task).open_note_detail("note-1"), (True, 0))
        self.assertEqual(task.ui.scrolls, 1)

    def test_failed_gesture_collects_delayed_matching_pagination_end(self):
        task, session = Task(), Session()
        task.ui.on_scroll = lambda count: False
        session.on_collect = lambda seconds: setattr(session, "ended", True) if seconds == 2 else None
        self.assertEqual(NotePage(task).open_note_detail("note-1", session), (True, 0))
        self.assertEqual(session.collects, [6, 2])
        self.assertEqual(task.progresses, [])

    def test_temporary_gesture_failure_waits_and_retries_until_bottom(self):
        task = Task()
        def gesture(count):
            if count == 2:
                task.ui.page = BOTTOM
                return True
            return False
        task.ui.on_scroll = gesture
        self.assertEqual(NotePage(task).open_note_detail("note-1"), (True, 1))
        self.assertEqual(task.ui.scrolls, 2)
        self.assertTrue(any("补滚" in line for line in task.logs))
        self.assertIn(3, task.sleeps)
        self.assertEqual(task.progresses, [])

    def test_loading_stall_recovers_after_additional_successful_scrolls(self):
        task = Task()
        def gesture(count):
            if count == 5:
                task.ui.page = BOTTOM
            return True
        task.ui.on_scroll = gesture
        self.assertEqual(NotePage(task).open_note_detail("note-1"), (True, 5))
        self.assertIn(3, task.sleeps)
        self.assertEqual(task.progresses, [])

    def test_repeated_gesture_failure_is_bounded_and_never_reports_progress(self):
        task = Task()
        task.ui.on_scroll = lambda count: False
        with self.assertRaisesRegex(RuntimeError, "连续3次滑动未完成"):
            NotePage(task).open_note_detail("note-1")
        self.assertEqual(task.ui.scrolls, 3)
        self.assertTrue(all(item[1]["scrolls"] == 0 for item in task.progresses))

    def test_cancelled_gestures_with_new_visible_comments_do_not_count_as_failures(self):
        task = Task()
        def gesture(count):
            task.ui.page = BOTTOM if count == 4 else DETAIL + [{"text": "comment-%d" % count}]
            return False
        task.ui.on_scroll = gesture
        self.assertEqual(NotePage(task).open_note_detail("note-1"), (True, 0))
        self.assertEqual(task.ui.scrolls, 4)
        self.assertEqual(task.progresses, [])

    def test_cancelled_gestures_with_delayed_records_do_not_count_as_failures(self):
        task, session = Task(), Session()
        def collect(seconds):
            if seconds == 2:
                session.rows.append({"kind": "comment", "id": str(task.ui.scrolls)})
                session.ended = task.ui.scrolls == 4
        task.ui.on_scroll = lambda count: False
        session.on_collect = collect
        self.assertEqual(NotePage(task).open_note_detail("note-1", session), (True, 0))
        self.assertEqual(task.ui.scrolls, 4)
        self.assertEqual(len(session.rows), 4)
        self.assertTrue(all(item[1]["scrolls"] == 0 for item in task.progresses))
        self.assertEqual(task.progresses[-1][1]["records"], 3)

    def test_delayed_progress_during_extra_wait_resets_gesture_failures(self):
        task, session = Task(), Session()
        def collect(seconds):
            if seconds == 3:
                session.rows.append({"kind": "comment", "id": str(task.ui.scrolls)})
                session.ended = task.ui.scrolls == 4
        task.ui.on_scroll = lambda count: False
        session.on_collect = collect
        self.assertEqual(NotePage(task).open_note_detail("note-1", session), (True, 0))
        self.assertEqual(task.ui.scrolls, 4)
        self.assertTrue(all(item[1]["scrolls"] == 0 for item in task.progresses))
        self.assertEqual(task.progresses[-1][1]["records"], 4)

    def test_continuously_cancelled_gestures_with_new_records_hit_total_attempt_limit(self):
        task, session = Task(), Session()
        task.ui.on_scroll = lambda count: False
        def collect(seconds):
            if seconds == 2:
                session.rows.append({"kind": "comment", "id": str(task.ui.scrolls)})
        session.on_collect = collect
        self.assertEqual(NotePage(task).open_note_detail("note-1", session, max_scrolls=4), (False, 0))
        self.assertEqual(task.ui.scrolls, 4)
        self.assertTrue(all(item[1]["scrolls"] == 0 for item in task.progresses))
        self.assertEqual(task.progresses[-1][1]["records"], 4)
        self.assertTrue(any("尝试 4 次" in line for line in task.logs))

    def test_successful_gestures_do_not_keep_unloaded_page_alive_forever(self):
        task = Task()
        with self.assertRaisesRegex(RuntimeError, "未加载新内容"):
            NotePage(task).open_note_detail("note-1")
        self.assertEqual(task.ui.scrolls, COMMENT_STALL_ATTEMPTS)
        self.assertEqual(task.progresses, [])

    def test_missing_primary_retries_same_note_once_without_swiping(self):
        task, session = Task(), Session()
        session.primary_ready = False
        with self.assertRaisesRegex(RuntimeError, "空笔记列表或笔记缺少ID"):
            NotePage(task).open_note_detail("note-1", session)
        self.assertEqual(task.ui.opens, 2)
        self.assertEqual(task.ui.scrolls, 0)
        self.assertEqual(session.collects, [6, 6])

    def test_delayed_primary_after_retry_can_finish(self):
        task, session = Task(), Session()
        session.primary_ready = False
        def collect(seconds):
            if len(session.collects) == 2:
                session.primary_ready = True
                session.ended = True
        session.on_collect = collect
        self.assertEqual(NotePage(task).open_note_detail("note-1", session), (True, 0))
        self.assertEqual(task.ui.opens, 2)

    def test_new_records_reset_stall_counter_even_when_accessibility_page_unchanged(self):
        task, session = Task(), Session()
        def gesture(count):
            if count == 11:
                task.ui.page = BOTTOM
            return True
        def collect(seconds):
            if seconds == 2 and task.ui.scrolls in (5, 10):
                session.rows.append({"kind": "comment", "id": str(task.ui.scrolls)})
        task.ui.on_scroll, session.on_collect = gesture, collect
        self.assertEqual(NotePage(task).open_note_detail("note-1", session), (True, 11))
        self.assertEqual(len(session.rows), 2)

    def test_visible_comments_changing_reset_stall_counter_without_capture_session(self):
        task = Task()
        def gesture(count):
            task.ui.page = BOTTOM if count == 11 else DETAIL + [{"text": "comment-%d" % count}]
            return True
        task.ui.on_scroll = gesture
        self.assertEqual(NotePage(task).open_note_detail("note-1"), (True, 11))

    def test_timeout_after_gesture_stops_without_more_capture_or_progress(self):
        task, session = Task(), Session()
        task.ui.on_scroll = lambda count: setattr(task, "expired", True) or True
        self.assertEqual(NotePage(task).open_note_detail("note-1", session), (False, 1))
        self.assertEqual(session.collects, [6])
        self.assertEqual(task.progresses, [])
        self.assertEqual(task.ui.dumps, 3)

    def test_timeout_during_retry_wait_stops_before_next_gesture(self):
        task, session = Task(), Session()
        task.ui.on_scroll = lambda count: False
        session.on_collect = lambda seconds: setattr(task, "expired", True) if seconds == 3 else None
        self.assertEqual(NotePage(task).open_note_detail("note-1", session), (False, 0))
        self.assertEqual(task.ui.scrolls, 1)

    def test_security_challenge_after_failed_gesture_is_not_retried(self):
        task = Task()
        def gesture(count):
            task.ui.page = [{"text": "安全验证"}, {"text": "拖动滑块以验证"}]
            return False
        task.ui.on_scroll = gesture
        with self.assertRaises(SecurityChallengeError):
            NotePage(task).open_note_detail("note-1")
        self.assertEqual(task.ui.scrolls, 1)

    def test_deleted_note_after_failed_gesture_is_not_retried(self):
        task = Task()
        task.ui.on_scroll = lambda count: setattr(task.ui, "page", [{"text": "笔记不存在"}]) or False
        with self.assertRaisesRegex(RuntimeError, "笔记不存在"):
            NotePage(task).open_note_detail("note-1")
        self.assertEqual(task.ui.scrolls, 1)

    def test_cancelled_sleep_exception_is_not_swallowed(self):
        task = Task()
        task.ui.on_scroll = lambda count: False
        def cancel(seconds): raise RuntimeError("task cancelled")
        task.on_sleep = cancel
        with self.assertRaisesRegex(RuntimeError, "task cancelled"):
            NotePage(task).open_note_detail("note-1")
        self.assertEqual(task.ui.scrolls, 1)

    def test_protection_limit_never_counts_as_end(self):
        task = Task()
        self.assertEqual(NotePage(task).open_note_detail("note-1", max_scrolls=2), (False, 2))
        self.assertEqual(task.ui.scrolls, 2)


if __name__ == "__main__":
    unittest.main()
