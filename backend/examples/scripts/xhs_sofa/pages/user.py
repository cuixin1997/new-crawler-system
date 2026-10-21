"""作者主页：支持指定用户直达与滚动，并保留搜索结果中的作者入口。"""

import re
import time

from services.parser import POSTED, USER
from pages.search import XHS_PACKAGE, page_signature, read_ui_nodes


AVATAR_ID = "com.xingin.xhs:id/avatarLayout"
MAX_USER_SLIDES = 2000
_USER_BOTTOM_TEXTS = ("无更多内容", "没有更多内容", "没有更多了", "到底了")
_NO_POSTS_TEXTS = ("暂无笔记", "还没有发布笔记", "还没有笔记")


class UserPage:
    def __init__(self, task):
        self.task = task

    def open_user_detail(self, user_id, session=None, max_scrolls=MAX_USER_SLIDES):
        """直达作者主页，直到页面出现明确的列表终点。"""
        user_id = str(user_id or "").strip()
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", user_id):
            raise ValueError("user_id 格式无效")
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
        if not ui.open_xhs_deeplink("xhsdiscover://user/" + user_id):
            raise RuntimeError("用户主页 deeplink 无法打开")
        self.task.log("已唤起作者主页：%s" % user_id)

        deadline = time.monotonic() + 12
        while True:
            if callable(foreground) and foreground() != XHS_PACKAGE:
                if time.monotonic() >= deadline or self.task.timeout_reached():
                    raise RuntimeError("作者主页未进入前台")
                time.sleep(0.4)
                continue
            nodes = read_ui_nodes(self.task)
            if self._user_page_loaded(nodes) and page_signature(nodes) != previous_page:
                break
            if time.monotonic() >= deadline or self.task.timeout_reached():
                raise RuntimeError("作者主页加载超时")
            time.sleep(0.4)

        if session is not None:
            session.collect_for(6)
        limit = max(0, min(int(max_scrolls), MAX_USER_SLIDES))
        slides = 0
        while True:
            nodes = read_ui_nodes(self.task)
            if self._user_at_bottom(nodes) or (session is not None and session.reached_end(POSTED)):
                self.task.log("作者笔记列表已到底，共滚动 %d 次" % slides)
                return True, slides
            if slides >= limit or self.task.timeout_reached() or self.task.remaining_seconds() <= 5:
                self.task.log("作者笔记列表未确认到底，已滚动 %d 次" % slides)
                return False, slides
            if not ui.scroll_down():
                time.sleep(0.4)
                read_ui_nodes(self.task)
                raise RuntimeError("作者笔记列表无法继续滚动")
            slides += 1
            self.task.progress("user", scrolls=slides, records=len(session.records()) if session is not None else 0)
            if session is not None:
                session.collect_for(2)
            else:
                time.sleep(0.4)
            nodes = read_ui_nodes(self.task)
            if self._user_at_bottom(nodes) or (session is not None and session.reached_end(POSTED)):
                self.task.log("作者笔记列表已到底，共滚动 %d 次" % slides)
                return True, slides
            if slides % 20 == 0:
                self.task.log("作者笔记列表已滚动 %d 次" % slides)

    @staticmethod
    def _user_page_loaded(nodes):
        texts = {str(node.get("text") or "").strip() for node in nodes
                 if isinstance(node, dict)}
        return "笔记" in texts and (
            "获赞与收藏" in texts or {"粉丝", "关注"}.issubset(texts))

    @staticmethod
    def _user_at_bottom(nodes):
        texts = [str(node.get("text") or "").strip() for node in nodes
                 if isinstance(node, dict)]
        return any(text in _USER_BOTTOM_TEXTS or any(marker in text for marker in _NO_POSTS_TEXTS)
                   for text in texts)

    def open_author(self, session, note, close_overlay=False):
        ui = self.task.ui
        nickname = ((note.get("author") or {}).get("nickname") or "").strip()
        # “评论”点击也可能只是滚动到评论区；头像仍在节点树时，
        # 直接返回会把详情页关掉。只有确实找不到头像才尝试关一层遮罩。
        if close_overlay and not self._avatar_visible():
            ui.back()

        before = self._author_hits(session)
        if self._click_avatar():
            self.task.log("已尝试点击详情页作者头像，等待用户接口确认")
            session.collect_for(5)
            if self._author_hits(session) > before:
                self.task.log("头像点击后收到作者主页接口，确认进入作者页")
                return True
            self.task.log("头像点击未产生新的作者接口，回搜索结果页尝试作者昵称")
        else:
            self.task.log("详情页未找到可点作者头像，回搜索结果页尝试作者昵称")

        if not nickname:
            self.task.log("搜索结果缺少作者昵称，无法尝试作者页备用入口")
            return False
        if not self._return_to_search_results(session.keyword):
            self.task.log("未能回到搜索结果页，跳过作者主页")
            return False
        before = self._author_hits(session)
        if not ui.click_text(nickname):
            self.task.log("搜索结果中未找到可点击作者昵称，跳过作者主页")
            return False

        # 点击动作成功不等于页面真的跳转；必须看到目标接口镜像。
        session.collect_for(5)
        if self._author_hits(session) > before:
            self.task.log("已收到作者主页接口，确认进入作者页")
            return True
        self.task.log("已点作者，但尚未收到作者主页接口；继续等待后续流量")
        return False

    def _click_avatar(self):
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline and not self.task.timeout_reached():
            avatar = self._avatar_node()
            center = self._bounds_center(avatar.get("bounds")) if avatar else None
            tap = getattr(self.task.ui, "tap", None)
            if center and callable(tap):
                try:
                    if tap(*center):
                        return True
                except Exception:
                    # 兼容尚未提供 tap 的旧执行器，以及手势不可用的设备。
                    pass
            if self.task.ui.click_id(AVATAR_ID):
                return True
            time.sleep(0.2)
        return False

    def _avatar_visible(self):
        return self._avatar_node() is not None

    def _avatar_node(self):
        nodes = read_ui_nodes(self.task)
        return next((node for node in nodes if node.get("id") == AVATAR_ID), None)

    @staticmethod
    def _bounds_center(bounds):
        if not isinstance(bounds, str):
            return None
        match = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", bounds)
        if not match:
            return None
        left, top, right, bottom = map(int, match.groups())
        if right <= left or bottom <= top:
            return None
        return ((left + right) // 2, (top + bottom) // 2)

    @staticmethod
    def _author_hits(session):
        return session.hit_count(USER) + session.hit_count(POSTED)

    def _return_to_search_results(self, keyword):
        # 头像动作可能停在详情页，也可能进入作者页但命中缓存。
        # 最多返回 3 层，每一步都检查结果页，避免盲目多次返回。
        for _ in range(3):
            if self._wait_search_results(keyword, 1):
                return True
            if self.task.timeout_reached():
                break
            self.task.ui.back()
        return self._wait_search_results(keyword, 2)

    def _on_search_results(self, keyword):
        nodes = read_ui_nodes(self.task)
        has_keyword = any(node.get("text") == keyword and node.get("clickable")
                          for node in nodes)
        has_button = any(node.get("text") == "搜索" and node.get("clickable")
                         for node in nodes)
        return has_keyword and has_button

    def _wait_search_results(self, keyword, seconds):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline and not self.task.timeout_reached():
            if self._on_search_results(keyword):
                return True
            time.sleep(0.2)
        return False
