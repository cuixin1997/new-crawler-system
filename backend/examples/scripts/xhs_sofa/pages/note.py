"""笔记页：优先打开当前可见的图文搜索结果，并尝试展开评论。"""

import json
import re
import time

from services.parser import SEARCH


AVATAR_ID = "com.xingin.xhs:id/avatarLayout"
MAX_CANDIDATES = 4
MAX_RESULT_SCROLLS = 4
NOTE_BUDGET_SECONDS = 40


class NotePage:
    def __init__(self, task):
        self.task = task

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
        return json.loads(self.task.ui.dump())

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
