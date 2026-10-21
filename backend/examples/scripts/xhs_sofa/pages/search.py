"""搜索页：唤起小红书、搜索关键词，并滚动结果让 HOOK 采集分页。"""

import json
import re
import time

from services.parser import SEARCH


XHS_PACKAGE = "com.xingin.xhs"
MAX_SEARCH_SLIDES = 2000
SEARCH_IDLE_SLIDES = 8


class AccountLoggedOutError(RuntimeError):
    """目标 App 的登录状态已失效，需要人工恢复。"""


class RateLimitError(RuntimeError):
    """目标 App 明确提示访问或操作频繁。"""


class AccountRestrictedError(RuntimeError):
    """目标 App 显示其他安全限制，继续滚动可能扩大问题。"""


class SecurityChallengeError(RuntimeError):
    """目标 App 要求人工完成安全验证。"""


def read_ui_nodes(task):
    """读取语义节点，并在所有页面共用账号异常检测。"""
    try:
        nodes = json.loads(task.ui.dump())
    except (TypeError, ValueError) as exc:
        raise RuntimeError("无障碍节点不是有效 JSON") from exc
    if not isinstance(nodes, list):
        raise RuntimeError("无障碍节点不是列表")
    texts = [str(value).strip() for node in nodes if isinstance(node, dict)
             for value in (node.get("text"), node.get("desc")) if value]
    if any(any(marker in text for marker in (
            "账号下线提示", "账号已下线", "登录已过期", "登录已失效", "登录状态已失效"
    )) for text in texts):
        raise AccountLoggedOutError("小红书账号已下线或登录失效，需要人工登录")
    challenge_title = any(text == "安全验证" or text.startswith("请完成安全验证")
                          for text in texts)
    if challenge_title and any("滑块" in text or "滑动验证" in text for text in texts):
        raise SecurityChallengeError("小红书要求人工完成安全验证，已停止自动滚动")
    titles = [node for node in nodes if isinstance(node, dict)
              and str(node.get("text") or "").strip() == "安全限制"]
    if titles:
        if any(_is_rate_limit_body_near_title(nodes, title) for title in titles):
            raise RateLimitError("小红书提示访问或操作频繁，请暂停任务")
        raise AccountRestrictedError("小红书显示安全限制，请人工检查")
    return nodes


def _node_bounds(node):
    coords = re.findall(r"-?\d+", str(node.get("bounds") or ""))
    return tuple(map(int, coords)) if len(coords) == 4 else None


def _is_rate_limit_body_near_title(nodes, title):
    title_rect = _node_bounds(title)
    screen_width = max((rect[2] for node in nodes if isinstance(node, dict)
                        if (rect := _node_bounds(node))), default=0)
    screen_height = max((rect[3] for node in nodes if isinstance(node, dict)
                         if (rect := _node_bounds(node))), default=0)
    for node in nodes:
        if not isinstance(node, dict):
            continue
        body = str(node.get("text") or "")
        if not any(word in body for word in ("访问频繁", "操作频繁", "休息")):
            continue
        body_rect = _node_bounds(node)
        if not title_rect or not body_rect or not screen_width or not screen_height:
            return True
        title_x = (title_rect[0] + title_rect[2]) / 2
        title_y = (title_rect[1] + title_rect[3]) / 2
        body_x = (body_rect[0] + body_rect[2]) / 2
        body_y = (body_rect[1] + body_rect[3]) / 2
        if (abs(body_x - title_x) <= screen_width * 0.25
                and -screen_height * 0.10 <= body_y - title_y <= screen_height * 0.20):
            return True
    return False


def page_signature(nodes):
    """用可见语义内容确认 deeplink 离开了先前页面。"""
    return tuple((str(node.get("id") or ""), str(node.get("text") or ""),
                  str(node.get("desc") or ""))
                 for node in nodes if isinstance(node, dict)
                 and (node.get("text") or node.get("desc")))


class SearchPage:
    def __init__(self, task):
        self.task = task

    def search(self, keyword):
        ui = self.task.ui
        self.keyword = keyword
        if not ui.launch_app(XHS_PACKAGE):
            raise RuntimeError("无法启动小红书，请确认 App 已安装")
        foreground = getattr(ui, "foreground_package", None)
        if callable(foreground):
            deadline = time.monotonic() + 12
            while foreground() != XHS_PACKAGE:
                if time.monotonic() >= deadline or self.task.timeout_reached():
                    raise RuntimeError("小红书未进入前台")
                time.sleep(0.3)
        edit = self._first_editable()
        if edit is None and self._has_result_header(keyword):
            # 已在该关键词结果页：点顶部关键词返回可编辑的搜索页。
            ui.click_text(keyword)
            edit = self._wait_editable(3)
        if edit is None:
            # 小红书版本间控件 id 会变，用可见文案/描述进入搜索页。
            deadline = time.monotonic() + 10
            opened = False
            while time.monotonic() < deadline and not self.task.timeout_reached():
                opened = ui.click_desc("搜索", True) or ui.click_text("搜索", True)
                if opened:
                    break
                time.sleep(0.3)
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

    def scroll_to_bottom(self, session=None, max_scrolls=MAX_SEARCH_SLIDES):
        """连续8次成功滑动未拦截到当前关键词的新列表数据即结束。"""
        if session is None:
            raise RuntimeError("搜索列表结束判断需要 HOOK 采集会话")
        limit = max(0, min(int(max_scrolls), MAX_SEARCH_SLIDES))
        keyword = session.keyword
        if keyword:
            deadline = time.monotonic() + 8
            while not self._has_result_header(keyword):
                if time.monotonic() >= deadline or self.task.timeout_reached():
                    raise RuntimeError("搜索结果页未就绪，无法开始列表采集")
                time.sleep(0.3)

        slides = 0
        idle_slides = 0
        data_count = session.list_data_count(SEARCH)
        gesture_failures = 0
        while True:
            read_ui_nodes(self.task)
            if self.task.timeout_reached() or self.task.remaining_seconds() <= 5:
                self.task.log("搜索列表超时或剩余时间不足；滚动 %d 次；连续无新数据 %d/8" % (slides, idle_slides))
                return False, slides
            if idle_slides >= SEARCH_IDLE_SLIDES:
                # 再收取延迟响应；安全验证、丢包、上传失败仍不能当作成功。
                session.collect_for(4)
                read_ui_nodes(self.task)
                latest = session.list_data_count(SEARCH)
                if latest > data_count:
                    idle_slides = 0
                    data_count = latest
                elif not self.task.timeout_reached() and self.task.remaining_seconds() > 5:
                    self.task.log("搜索列表连续8次滑动无新数据，采集结束；共滚动 %d 次，解析笔记 %d 条" % (
                        slides, len(session.notes())))
                    return True, slides
                else:
                    return False, slides
            if slides >= limit:
                self.task.log("搜索列表达到滚动保护次数，未满足连续8次无新数据条件")
                return False, slides
            moved = self.task.ui.scroll_down()
            if not moved:
                # 手势可能正好被安全验证页面打断，重新读取页面给出真实原因。
                time.sleep(0.4)
                read_ui_nodes(self.task)
                gesture_failures += 1
            else:
                slides += 1
                gesture_failures = 0
                self.task.progress("search", scrolls=slides, records=len(session.notes()))
            session.collect_for(2)
            read_ui_nodes(self.task)
            latest = session.list_data_count(SEARCH)
            if latest > data_count:
                idle_slides = 0
                data_count = latest
            elif moved:
                idle_slides += 1
            self.task.log("搜索列表滚动 %d 次；解析笔记 %d 条；连续无新数据 %d/8" % (
                slides, len(session.notes()), idle_slides))
            if not moved:
                if gesture_failures >= 3:
                    raise RuntimeError("搜索结果页连续3次触屏滑动未完成，未满足列表结束条件；请检查当前窗口和无障碍状态")
                self.task.log("触屏滑动未完成，正在重试（%d/3），继续检查分页响应" % gesture_failures)
                continue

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
                self.task.log("排序切换后已解析当前关键词搜索响应")
                return True
            if session.hit_count(SEARCH) > before:
                self.task.log("排序切换产生搜索镜像，但正文仍未解析")
        self.task.log("最多两次排序切换后仍未解析当前关键词搜索响应")
        return False

    def _first_editable(self):
        nodes = read_ui_nodes(self.task)
        for node in nodes:
            if "EditText" in (node.get("class") or ""):
                return node
        return None

    def _has_result_header(self, keyword):
        if not keyword:
            return False
        nodes = read_ui_nodes(self.task)
        height = max((rect[3] for node in nodes if isinstance(node, dict)
                      if (rect := _node_bounds(node))), default=0)
        texts = {str(node.get("text") or "").strip() for node in nodes if isinstance(node, dict)}
        result_tabs = len(texts.intersection(("综合", "最新", "最热", "图文", "视频", "用户", "商品"))) >= 2
        for node in nodes:
            if not isinstance(node, dict):
                continue
            if (str(node.get("text") or node.get("desc") or "").strip() != keyword
                    or "EditText" in (node.get("class") or "")):
                continue
            # 结果页顶部关键词在 DFS 中可能很靠后（MuMu 实测第 96 个节点），
            # 因此查完整 dump，再用屏幕上方 bounds 排除正文卡片的同名文本。
            # 按当前窗口高度定位顶部，兼容高密度屏和由父节点承接点击的标题。
            # 编辑框/正文同名卡片不能单独证明已进入搜索结果。
            rect = _node_bounds(node)
            if rect and 0 <= rect[1] < max(120, height * 0.20) and (node.get("clickable") or result_tabs):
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
