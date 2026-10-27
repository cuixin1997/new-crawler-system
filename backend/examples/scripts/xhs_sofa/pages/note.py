"""笔记页：打开指定笔记并滚动评论，同时保留搜索结果点击路径。"""

import re
import time

from services.parser import COMMENTS, SEARCH, DETAIL, IMAGEFEED
from services.capture import describe_primary_failure
from pages.search import XHS_PACKAGE, _node_bounds, page_signature, read_ui_nodes


AVATAR_ID = "com.xingin.xhs:id/avatarLayout"
MAX_CANDIDATES = 4
MAX_RESULT_SCROLLS = 4
NOTE_BUDGET_SECONDS = 40
MAX_NOTE_SLIDES = 500
COMMENT_GESTURE_RETRIES = 3
COMMENT_STALL_ATTEMPTS = 8
COMMENT_RETRY_WAIT_SECONDS = 3
_NOTE_BOTTOM_TEXTS = ("- 到底了 -", "到底了")
_NO_COMMENT_TEXTS = ("还没有评论哦", "抢首评", "暂无评论", "还没有人评论")
_INVALID_NOTE_TEXTS = ("笔记不存在", "内容已删除", "该笔记已删除", "内容不可见")
_ACTION_MENU_TEXTS = ("问点点", "复制", "私信")


class NotePage:
    def __init__(self, task):
        self.task = task

    def open_note_detail(self, note_id, session=None, max_scrolls=MAX_NOTE_SLIDES):
        """从笔记 ID 直达详情，滚到明确的评论终点；超时/上限返回 False。"""
        note_id = str(note_id or "").strip()
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", note_id):
            raise ValueError("note_id 格式无效")
        ui = self.task.ui
        if not ui.launch_app(XHS_PACKAGE):
            raise RuntimeError("无法启动小红书，请确认 App 已安装")
        foreground = getattr(ui, "foreground_package", None)
        if callable(foreground):
            launch_deadline = time.monotonic() + 8
            while foreground() != XHS_PACKAGE:
                if time.monotonic() >= launch_deadline or self.task.timeout_reached():
                    raise RuntimeError("小红书未进入前台")
                time.sleep(0.3)
        previous_page = page_signature(read_ui_nodes(self.task))
        if not ui.open_xhs_deeplink("xhsdiscover://item/" + note_id):
            raise RuntimeError("笔记 deeplink 无法打开")
        self.task.log("已唤起笔记详情：%s" % note_id)

        deadline = time.monotonic() + 12
        while True:
            if callable(foreground) and foreground() != XHS_PACKAGE:
                if time.monotonic() >= deadline or self.task.timeout_reached():
                    raise RuntimeError("笔记详情页未进入前台")
                time.sleep(0.4)
                continue
            nodes = read_ui_nodes(self.task)
            if self._invalid_note(nodes):
                raise RuntimeError("笔记不存在、已删除或不可见")
            if self._detail_ready(nodes) and page_signature(nodes) != previous_page:
                break
            if time.monotonic() >= deadline or self.task.timeout_reached():
                raise RuntimeError("笔记详情页加载超时")
            time.sleep(0.4)

        if session is not None:
            session.collect_for(6)
            if not any(session.has_parsed(endpoint) for endpoint in (DETAIL, IMAGEFEED)):
                if self._comment_time_exhausted():
                    return False, 0
                self.task.log("[WARN] 尚未取得目标笔记主记录，重新打开同一笔记并等待一次，不继续空滑")
                if not ui.open_xhs_deeplink("xhsdiscover://item/" + note_id):
                    raise RuntimeError("重试打开目标笔记失败")
                session.collect_for(6)
                retry_nodes = read_ui_nodes(self.task)
                if self._invalid_note(retry_nodes):
                    raise RuntimeError("笔记不存在、已删除或不可见")
                if not any(session.has_parsed(endpoint) for endpoint in (DETAIL, IMAGEFEED)):
                    raise RuntimeError("重试后仍未取得目标笔记主记录：" + describe_primary_failure(
                        session.summary(), (DETAIL, IMAGEFEED)))
        limit = max(0, min(int(max_scrolls), MAX_NOTE_SLIDES))
        attempt_limit = max(COMMENT_GESTURE_RETRIES, limit)
        slides = 0
        attempts = 0
        menu_recoveries = 0
        fold_recoveries = 0
        gesture_failures = 0
        stalled_attempts = 0
        advanced_slides = 0
        next_nodes = None
        while True:
            if self._comment_time_exhausted():
                self.task.log("评论区超时或剩余时间不足，已滚动 %d 次" % slides)
                return False, slides
            nodes = next_nodes if next_nodes is not None else read_ui_nodes(self.task)
            next_nodes = None
            if self._invalid_note(nodes):
                raise RuntimeError("笔记不存在、已删除或不可见")
            end_reason = self._comment_end_reason(nodes, session)
            if end_reason:
                self.task.log("%s，共滚动 %d 次" % (end_reason, slides))
                return True, slides
            if slides >= limit or attempts >= attempt_limit:
                self.task.log("评论区达到滚动保护上限但未确认到底，成功 %d 次，尝试 %d 次" % (slides, attempts))
                return False, slides

            texts = {str(node.get("text") or "").strip() for node in nodes
                     if isinstance(node, dict)}
            if len(texts.intersection(_ACTION_MENU_TEXTS)) >= 2:
                menu_recoveries += 1
                if menu_recoveries > 3:
                    raise RuntimeError("评论操作面板持续遮挡页面")
                ui.back()
                time.sleep(0.4)
                continue
            if any("查看被折叠的评论" in text for text in texts):
                fold_recoveries += 1
                clicked = ui.click_text("查看被折叠的评论", True)
                if not clicked:
                    for node in nodes:
                        if not isinstance(node, dict) or "查看被折叠的评论" not in str(node.get("text") or ""):
                            continue
                        rect = _node_bounds(node)
                        if rect and ui.tap((rect[0] + rect[2]) // 2,
                                           (rect[1] + rect[3]) // 2):
                            clicked = True
                            break
                if fold_recoveries > 4 or not clicked:
                    raise RuntimeError("无法展开折叠评论")
                time.sleep(0.4)
                continue
            before_page = page_signature(nodes)
            before_records = len(session.records()) if session is not None else 0
            attempts += 1
            moved = ui.scroll_down()
            if moved:
                slides += 1
                gesture_failures = 0
            else:
                gesture_failures += 1
                self._wait_comments(None, 0.4)
            if self._comment_time_exhausted():
                return False, slides
            self._wait_comments(session, 2)
            if self._comment_time_exhausted():
                return False, slides
            # A cancelled gesture can race with a delayed final page; use the new
            # snapshot and collected pagination flag before deciding to retry/fail.
            fresh = read_ui_nodes(self.task)
            if self._invalid_note(fresh):
                raise RuntimeError("笔记不存在、已删除或不可见")
            end_reason = self._comment_end_reason(fresh, session)
            if end_reason:
                self.task.log("%s，共滚动 %d 次" % (end_reason, slides))
                return True, slides
            after_records = len(session.records()) if session is not None else 0
            changed = page_signature(fresh) != before_page or after_records > before_records
            stalled_attempts = 0 if changed else stalled_attempts + 1
            if changed:
                # False can mean the gesture callback was cancelled even though
                # delayed content arrived or the viewport actually advanced.
                gesture_failures = 0
                if moved:
                    advanced_slides += 1
                if moved or after_records > before_records:
                    self.task.progress("note", scrolls=advanced_slides, records=after_records)
            if not moved and gesture_failures >= COMMENT_GESTURE_RETRIES:
                raise RuntimeError("笔记评论区连续%d次滑动未完成，重试后仍未确认到底" % COMMENT_GESTURE_RETRIES)
            if stalled_attempts >= COMMENT_STALL_ATTEMPTS:
                raise RuntimeError("笔记评论区连续%d次尝试未加载新内容，网络或页面持续卡住，未确认到底" % COMMENT_STALL_ATTEMPTS)
            if not moved or stalled_attempts >= 3:
                self.task.log("评论区%s，等待延迟响应后补滚（滑动失败 %d/%d，连续无变化 %d/%d）" % (
                    "滑动未完成" if not moved else "未加载新内容", gesture_failures,
                    COMMENT_GESTURE_RETRIES, stalled_attempts, COMMENT_STALL_ATTEMPTS))
                retry_page = page_signature(fresh)
                retry_records = after_records
                self._wait_comments(session, COMMENT_RETRY_WAIT_SECONDS)
                if self._comment_time_exhausted():
                    return False, slides
                fresh = read_ui_nodes(self.task)
                if (page_signature(fresh) != retry_page or
                        (session is not None and len(session.records()) > retry_records)):
                    stalled_attempts = 0
                    gesture_failures = 0
                    if session is not None and len(session.records()) > retry_records:
                        self.task.progress("note", scrolls=advanced_slides, records=len(session.records()))
            next_nodes = fresh
            if moved and slides % 20 == 0:
                self.task.log("笔记评论已滚动 %d 次" % slides)

    def _comment_time_exhausted(self):
        return self.task.timeout_reached() or self.task.remaining_seconds() <= 5

    def _wait_comments(self, session, seconds):
        if session is not None:
            session.collect_for(seconds)
        else:
            # Native task sleep checks cancellation/timeout in short steps.
            self.task.sleep(seconds)

    def _comment_end_reason(self, nodes, session):
        if self._no_comments(nodes):
            return "笔记无评论"
        if self._comments_at_bottom(nodes) or (session is not None and session.reached_end(COMMENTS)):
            return "评论区已到底"
        return None

    @staticmethod
    def _detail_ready(nodes):
        if any(node.get("id") == AVATAR_ID for node in nodes if isinstance(node, dict)):
            return True
        texts = [str(node.get("text") or node.get("desc") or "")
                 for node in nodes if isinstance(node, dict)]
        return any("评论" in text for text in texts) and any(
            "点赞" in text or "收藏" in text for text in texts)

    @staticmethod
    def _invalid_note(nodes):
        return any(any(marker in str(node.get("text") or "") for marker in _INVALID_NOTE_TEXTS)
                   for node in nodes if isinstance(node, dict))

    @staticmethod
    def _no_comments(nodes):
        for node in nodes:
            if not isinstance(node, dict):
                continue
            for text in (str(node.get("text") or "").strip(),
                         str(node.get("desc") or "").strip()):
                if any(marker in text for marker in _NO_COMMENT_TEXTS):
                    return True
                if re.search(r"(?:^|\s)评论\s*0(?:\s*条)?(?:$|\s)", text):
                    return True
        return False

    @staticmethod
    def _comments_at_bottom(nodes):
        return any(str(node.get("text") or "").strip() in _NOTE_BOTTOM_TEXTS
                   for node in nodes if isinstance(node, dict))

    def visit_first_note(self, session):
        ui = self.task.ui
        deadline = time.monotonic() + NOTE_BUDGET_SECONDS
        attempted = set()
        scrolls = 0
        first_view = None

        # 搜索页第一屏可能全是视频。先跨几屏寻找图文卡片；每次滚动后
        # 收集新增搜索响应，否则懒加载卡片没有对应的解析记录。
        for _ in range(MAX_RESULT_SCROLLS + 1):
            if self.task.timeout_reached() or time.monotonic() >= deadline:
                break
            candidates = self._visible_candidates(session.notes(SEARCH), self._nodes())
            fingerprint = tuple(note.get("id") for note, _, _ in candidates)
            if first_view is None:
                first_view = fingerprint

            for note, shown, center in candidates:
                if self._is_video(note) or note.get("id") in attempted:
                    continue
                if self._try_candidate(note, shown, center, session.keyword, attempted, deadline):
                    return note
                if len(attempted) >= MAX_CANDIDATES or time.monotonic() >= deadline:
                    break
                if not self._on_results(session.keyword):
                    break
            if not self._on_results(session.keyword):
                break
            if len(attempted) >= MAX_CANDIDATES or time.monotonic() >= deadline:
                break
            if scrolls >= MAX_RESULT_SCROLLS or not ui.scroll_down():
                break
            scrolls += 1
            session.collect_for(2)
            if not self._on_results(session.keyword):
                break

        # 图文未成功时回到起始结果屏，再从可见视频中有限兜底。
        if scrolls and len(attempted) < MAX_CANDIDATES and time.monotonic() < deadline:
            for _ in range(scrolls):
                if self.task.timeout_reached() or not ui.scroll_up():
                    break
                current = self._visible_candidates(session.notes(SEARCH), self._nodes())
                if first_view and tuple(note.get("id") for note, _, _ in current) == first_view:
                    break
        if self._on_results(session.keyword):
            for note, shown, center in self._visible_candidates(session.notes(SEARCH), self._nodes()):
                if not self._is_video(note) or note.get("id") in attempted:
                    continue
                if self._try_candidate(note, shown, center, session.keyword, attempted, deadline):
                    return note
                if len(attempted) >= MAX_CANDIDATES or time.monotonic() >= deadline:
                    break

        self.task.log("扫描最多 5 屏结果后未进入带作者头像的笔记详情；评论和作者接口需手动触发")
        return None

    def open_comments(self):
        ui = self.task.ui
        if ui.click_text("评论", True) or ui.click_desc("评论", True):
            self.task.log("已尝试打开评论区")
            return True
        self.task.log("未找到评论入口；评论列表接口可能不会触发")
        return False

    def _nodes(self):
        return read_ui_nodes(self.task)

    @staticmethod
    def _is_video(note):
        note_type = (note.get("note_type") or "").lower()
        return "video" in note_type or "视频" in note_type

    def _try_candidate(self, note, shown, center, keyword, attempted, deadline):
        if (len(attempted) >= MAX_CANDIDATES or time.monotonic() >= deadline
                or self.task.timeout_reached()):
            return False
        attempted.add(note.get("id"))
        # 小红书标题节点的 ACTION_CLICK 有时返回成功却不进详情；
        # 实测点标题文字的屏幕坐标可以打开卡片。
        tap = getattr(self.task.ui, "tap", None)
        clicked = False
        if center and callable(tap):
            try:
                clicked = bool(tap(*center))
            except Exception:
                pass
        if not clicked and not self.task.ui.click_text(shown):
            return False
        if self._wait_avatar(min(3, max(0, deadline - time.monotonic()))):
            self.task.log("已进入搜索结果笔记详情，检测到作者头像")
            return True
        self.task.log("笔记点击后未出现详情作者头像，尝试下一张可见卡片")
        self._return_to_results(keyword)
        return False

    @staticmethod
    def _visible_candidates(notes, nodes):
        visible = []
        for node in nodes:
            if "TextView" not in (node.get("class") or ""):
                continue
            title = (node.get("text") or "").strip()
            coords = re.findall(r"-?\d+", node.get("bounds") or "")
            if not title or len(coords) != 4 or int(coords[1]) < 360:
                continue
            left, top, right, bottom = map(int, coords)
            if right <= left or bottom <= top:
                continue
            visible.append((title, ((left + right) // 2, (top + bottom) // 2)))

        candidates = []
        used_titles = set()
        for note in notes:
            title = (note.get("title") or "").strip()
            if not title:
                continue
            for shown, center in visible:
                # 小红书会在屏幕上用省略号截断长标题；只接受从开头匹配的
                # 6 字以上前缀，避免命中评论、作者名或其他卡片。
                prefix = shown.split("…", 1)[0].split("...", 1)[0]
                length = 0
                for left, right in zip(title, prefix):
                    if left != right:
                        break
                    length += 1
                if length < min(6, len(title)) or shown in used_titles:
                    continue
                used_titles.add(shown)
                is_video = NotePage._is_video(note)
                candidates.append((is_video, -length, note, shown, center))
                break
        candidates.sort(key=lambda item: (item[0], item[1]))
        return [(note, shown, center) for _, _, note, shown, center in candidates]

    def _wait_avatar(self, seconds):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline and not self.task.timeout_reached():
            if any(node.get("id") == AVATAR_ID for node in self._nodes()):
                return True
            time.sleep(0.2)
        return False

    def _on_results(self, keyword):
        for node in self._nodes():
            if node.get("text") != keyword or not node.get("clickable"):
                continue
            coords = re.findall(r"-?\d+", node.get("bounds") or "")
            if len(coords) == 4 and 0 <= int(coords[1]) < 300:
                return True
        return False

    def _return_to_results(self, keyword):
        if self._on_results(keyword):
            return True
        self.task.ui.back()
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline and not self.task.timeout_reached():
            if self._on_results(keyword):
                return True
            time.sleep(0.2)
        return False
