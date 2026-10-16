"""小红书任务入口：一次执行只处理一个搜索、笔记或用户任务。

任务领取、完成回报、脚本更新由安卓执行器负责。此处只操作小红书页面，
消费本机 HOOK 镜像并保存解析后的公开字段。
"""

import json
import re

from base_task import BaseTask
from pages.note import NotePage
from pages.search import SearchPage
from pages.user import UserPage
from services.capture import CaptureSession
from services.parser import DETAIL, IMAGEFEED, POSTED, SEARCH, USER
from services.storage import save_records


ACTION_ALIASES = {
    "search": "search",
    "xhs": "search",
    "note": "note",
    "xhs_note_detail": "note",
    "user": "user",
    "xhs_user_detail": "user",
}
ID_PATTERN = re.compile(r"[A-Za-z0-9_-]{1,128}\Z")
REQUIRED_ENDPOINTS = {
    "search": (SEARCH,),
    "note": (DETAIL, IMAGEFEED),
    "user": (USER, POSTED),
}


def resolve_action(params):
    raw = str(params.get("action") or params.get("platform_code") or "search").strip().lower()
    action = ACTION_ALIASES.get(raw)
    if action is None:
        raise ValueError("action 只能是 search、note、user（兼容旧 platform_code）")
    return action


def resolve_target(params, action):
    if action == "search":
        value = str(params.get("keyword") or "").strip()
        if not value or len(value) > 100:
            raise ValueError("search 任务需要 1~100 字的 keyword")
        return value

    field = "note_id" if action == "note" else "user_id"
    # 旧服务把笔记/用户 ID 放在 keyword 字段，迁移时仍接受该参数。
    value = str(params.get(field) or params.get("keyword") or "").strip()
    if not ID_PATTERN.fullmatch(value):
        raise ValueError("%s 只能包含字母、数字、下划线或连字符（1~128 位）" % field)
    return value


def has_target_record(records, action, target):
    if action == "note":
        return any(row.get("kind") == "note" and row.get("id") == target
                   for row in records if isinstance(row, dict))
    if action == "user":
        return any((row.get("kind") == "user" and row.get("id") == target)
                   or (row.get("kind") == "note"
                       and isinstance(row.get("author"), dict)
                       and row["author"].get("id") == target)
                   for row in records if isinstance(row, dict))
    return True


class XhsSofaTask(BaseTask):
    name = "小红书搜索、笔记和用户采集"

    def run(self):
        action = resolve_action(self.params)
        target = resolve_target(self.params, action)
        mode = str(self.params.get("mode") or "auto").strip().lower()
        if action == "search" and mode not in ("auto", "guided", "manual"):
            raise ValueError("mode 只能是 auto、guided 或 manual")

        session = CaptureSession(self, target if action == "search" else "",
                                 target_action=action, target_id=target)
        self.hook.clear()  # 隔离上一个任务的镜像，不读取请求头或凭据。
        self.log("开始 %s 任务；目标=%s；监测接口=%d 条" %
                 (action, target, len(session.endpoints)))
        bottom_reached = None
        scrolls = 0
        try:
            if action == "search":
                if mode == "manual":
                    self.ui.launch_app("com.xingin.xhs")
                    self.log("手动模式：请在小红书中搜索并浏览 %s" % target)
                    session.collect_for(45)
                else:
                    page = SearchPage(self)
                    page.search(target)
                    session.collect_for(14)
                    if not session.has_parsed(SEARCH):
                        page.retry_sort_bounded(session)
                    if mode == "guided":
                        self.log("引导模式：已搜索，请手动滚动结果与浏览详情")
                        session.collect_for(45)
                    else:
                        bottom_reached, scrolls = page.scroll_to_bottom(session)
            elif action == "note":
                bottom_reached, scrolls = NotePage(self).open_note_detail(target, session)
            else:
                bottom_reached, scrolls = UserPage(self).open_user_detail(target, session)
        finally:
            # UI 失败时仍保存已解析的记录，任务错误由执行器如实上报。
            try:
                session.collect_for(2)
            except Exception as exc:
                self.log("收尾镜像读取失败：%s" % type(exc).__name__)
            records = session.records()
            path = save_records(__file__, self.task_id, records)
            self.log("采集文件：%s；解析记录=%d" % (path, len(records)))

        summary = {
            "action": action,
            "target": target,
            "mode": mode if action == "search" else "auto",
            "bottom_reached": bottom_reached,
            "scrolls": scrolls,
            "file": path,
            **session.summary(),
        }
        self.log("接口命中=%s；解析=%s；未触发=%s" % (
            ",".join(summary["seen"]) or "无",
            ",".join(summary["parsed"]) or "无",
            ",".join(summary["missing"]) or "无",
        ))
        if summary["body_omitted"] or summary["parse_errors"]:
            self.log("响应体省略/解析错误：%s" % json.dumps({
                "body_omitted": summary["body_omitted"],
                "parse_errors": summary["parse_errors"],
            }, ensure_ascii=False))

        if bottom_reached is False:
            raise RuntimeError("页面未确认到底：已停止滚动并保留已解析记录，请检查风控、页面结构或任务超时")
        required = REQUIRED_ENDPOINTS[action]
        if not any(session.has_parsed(endpoint) for endpoint in required):
            if any(session.has_seen(endpoint) for endpoint in required):
                raise RuntimeError("目标接口已有镜像，但响应体缺失或结构未识别；请检查任务日志")
            raise RuntimeError("未收到目标接口镜像；请核对 Vector 作用域、小红书页面与 HOOK 通道")
        if not has_target_record(records, action, target):
            raise RuntimeError("目标接口已解析，但记录中的笔记或用户 ID 与本任务目标不符")
        # Task.Report.message 最多保存约 900 字；只返回能完整容纳的摘要。
        # 详细错误在任务日志，全部公开记录在 JSONL。
        return {
            "action": action,
            "target": target,
            "bottom_reached": bottom_reached,
            "scrolls": scrolls,
            "file": path,
            "seen": summary["seen"],
            "parsed": summary["parsed"],
            "body_omitted": summary["body_omitted"],
            "records": summary["records"],
            "note_count": summary["note_count"],
            "comment_count": summary["comment_count"],
            "user_count": summary["user_count"],
        }


TaskClass = XhsSofaTask
