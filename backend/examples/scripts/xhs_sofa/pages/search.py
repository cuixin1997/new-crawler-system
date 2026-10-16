"""搜索页：从当前前台小红书页面进入搜索并输入关键词。"""

import json
import re
import time

from services.parser import SEARCH


class SearchPage:
    def __init__(self, task):
        self.task = task

    def search(self, keyword):
        ui = self.task.ui
        edit = self._first_editable()
        if edit is None and self._has_result_header(keyword):
            # 已在该关键词结果页：点顶部关键词返回可编辑的搜索页。
            ui.click_text(keyword)
            edit = self._wait_editable(3)
        if edit is None:
            # 小红书版本间控件 id 会变，用可见文案/描述进入搜索页。
            opened = ui.click_desc("搜索", True) or ui.click_text("搜索", True)
            if not opened:
                raise RuntimeError("找不到小红书搜索入口；请将小红书打开到首页，或使用 mode=manual")
            edit = self._wait_editable(6)
        if edit is None:
            raise RuntimeError("搜索页没有可编辑输入框；请查看无障碍节点并适配控件")

        view_id = edit.get("id") or ""
        placeholder = edit.get("text") or ""
        entered = False
        if view_id:
            # MuMu 当前版的小红书 EditText 与“搜索”按钮共用一个混淆 id。
            for index in range(4):
                if ui.set_text_by_id(view_id, keyword, index):
                    entered = True
                    break
        if not entered and placeholder:
            entered = ui.set_text_by_text(placeholder, keyword)
        if not view_id and not placeholder:
            raise RuntimeError("搜索输入框没有 id 或文本，当前 UiBridge 无法定位；可使用 mode=manual")
        if not entered:
            raise RuntimeError("输入搜索词失败；请检查小红书当前页面")
        self.task.log("已输入搜索词，提交搜索")
        if not (ui.click_text("搜索") or ui.click_desc("搜索")
                or ui.click_text("搜索", True) or ui.click_desc("搜索", True)):
            raise RuntimeError("找不到搜索提交按钮；请查看无障碍节点并适配控件")

    def retry_sort_bounded(self, session):
        """首轮未解析时最多切换两个排序标签，以正文解析成功为停止条件。"""
        if not self._has_result_header(session.keyword):
            self.task.log("搜索响应未解析，且当前不在结果页；跳过排序重试")
            return False

        # dump() 不暴露 selected 状态。先试“综合”（MuMu 当前停在“最新”），
        # 无论首轮是否产生新请求，只要正文仍未解析，再试“最新”。
        # 最多两次点击；新的镜像若 bodyOmitted，不能当作成功。
        for label in ("综合", "最新"):
            if self.task.timeout_reached() or self.task.remaining_seconds() <= 12:
                break
            before = session.hit_count(SEARCH)
            if not self.task.ui.click_text(label):
                continue
            self.task.log("搜索结果未解析，尝试切换排序：%s" % label)
            session.collect_for(8)
            if session.has_parsed(SEARCH):
                self.task.log("排序切换后已解析沙发搜索响应")
                return True
            if session.hit_count(SEARCH) > before:
                self.task.log("排序切换产生搜索镜像，但正文仍未解析")
        self.task.log("最多两次排序切换后仍未解析沙发搜索响应")
        return False

    def _first_editable(self):
        nodes = json.loads(self.task.ui.dump())
        for node in nodes:
            if "EditText" in (node.get("class") or ""):
                return node
        return None

    def _has_result_header(self, keyword):
        nodes = json.loads(self.task.ui.dump())
        for node in nodes:
            if (node.get("text") != keyword or not node.get("clickable")
                    or "TextView" not in (node.get("class") or "")):
                continue
            # 结果页顶部关键词在 DFS 中可能很靠后（MuMu 实测第 96 个节点），
            # 因此查完整 dump，再用屏幕上方 bounds 排除正文卡片的同名文本。
            coords = re.findall(r"-?\d+", node.get("bounds") or "")
            if len(coords) == 4 and 0 <= int(coords[1]) < 300:
                return True
        return False

    def _wait_editable(self, seconds):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline and not self.task.timeout_reached():
            edit = self._first_editable()
            if edit is not None:
                return edit
            time.sleep(0.3)
        return None
