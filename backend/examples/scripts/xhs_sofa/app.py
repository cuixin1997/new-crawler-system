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
from services.capture import CaptureSession, describe_primary_failure
from services.delivery import ResponseDelivery
from services.parser import DETAIL, IMAGEFEED, POSTED, SEARCH, USER
from services.scheduling import DetailScheduler
from services.storage import save_records


ACTION_ALIASES = {
    "search": "search",
    "xhs": "search",
    "note": "note",
    "xhs_note_detail": "note",
    "user": "user",
    "xhs_user_detail": "user",
    "detail_group": "detail_group",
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
        raise ValueError("action 只能是 search、note、user 或内部 detail_group（兼容旧 platform_code）")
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
        if action == "detail_group":
            if (self.level != 1 or self.params.get("_xhs_detail_group") != 1
                    or self.params.get("_source_task_id") != self.parent_task_id
                    or self.parent_task_id <= 0):
                raise ValueError("detail_group 必须是脚本派生的一级详情分组")
            return {"action": action, "parent_task_id": self.parent_task_id}
        target = resolve_target(self.params, action)
        mode = str(self.params.get("mode") or "auto").strip().lower()
        if action == "search" and mode not in ("auto", "guided", "manual"):
            raise ValueError("mode 只能是 auto、guided 或 manual")

        spawn_details = self.params.get("spawn_details", action in ("search", "user") and self.level == 0)
        if not isinstance(spawn_details, bool):
            raise ValueError("spawn_details 必须是 true 或 false")
        if spawn_details and (action not in ("search", "user") or self.level != 0):
            raise ValueError("只有跟任务的搜索或用户列表可以派生一级笔记详情；一级任务不再派生")
        source_word = target if action == "search" else self.params.get("source_word", "")
        if not isinstance(source_word, str) or len(source_word) > 256:
            raise ValueError("source_word 必须是不超过256字的字符串")
        detail_biz = self.params.get("detail_biz_code", "")
        if not isinstance(detail_biz, str) or len(detail_biz) > 64:
            raise ValueError("detail_biz_code 必须是不超过64字的字符串")
        delivery = ResponseDelivery(self, action, target, source_word=source_word)
        scheduling = DetailScheduler(self, enabled=spawn_details,
                                     detail_biz_code=detail_biz, source_word=source_word)

        def on_response(mirror, endpoint, records):
            delivery.accept(mirror, endpoint, records)
            if endpoint in (SEARCH, POSTED):
                scheduling.schedule(records)

        session = CaptureSession(self, target if action == "search" else "",
                                 target_action=action, target_id=target, on_response=on_response)
        self.log("本轮任务先强停小红书，清除上轮页面状态")
        stopped = self.app.stop("com.xingin.xhs")
        if stopped.get("stoppedConfirmed") is not True:
            raise RuntimeError("未确认小红书已强停，停止本轮任务")
        self.hook.clear()  # 隔离上一个任务的镜像，不读取请求头或凭据。
        session.begin_window()
        self.log("开始 %s 任务；目标=%s；监测接口=%d 条" %
                 (action, target, len(session.endpoints)))
        bottom_reached = None
        scrolls = 0
        failure = None
        path = ""
        try:
            self.progress(action)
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
        except Exception as exc:
            failure = exc
        # UI/上传/派生失败时保留已解析的公开字段，不把失败变成成功摘要。
        try:
            if failure is None:
                session.collect_for(4)  # 覆盖模块2秒同步周期，并消费最后一批响应。
        except Exception as exc:
            failure = exc
        records = session.records()
        try:
            path = save_records(__file__, self.task_id, records)
            self.log("采集文件：%s；解析记录=%d" % (path, len(records)))
        except Exception as exc:
            if failure is None:
                failure = exc
            else:
                self.log("公开字段备份失败：%s" % type(exc).__name__)
        if failure is not None:
            raise failure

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
        if summary.get("target_rejections"):
            self.log("目标关联诊断：%s" % json.dumps(summary["target_rejections"], ensure_ascii=False))
        if summary["body_omitted"] or summary["parse_errors"]:
            self.log("响应体省略/解析错误：%s" % json.dumps({
                "body_omitted": summary["body_omitted"],
                "parse_errors": summary["parse_errors"],
            }, ensure_ascii=False))
            raise RuntimeError("响应体省略、截断或解析失败，未确认本轮采集完成")

        if bottom_reached is False:
            if action == "search":
                raise RuntimeError("列表未满足连续8次滑动无新数据的结束条件，已保留已解析记录")
            raise RuntimeError("页面未确认到底：已停止滚动并保留已解析记录，请检查风控、页面结构或任务超时")
        required = REQUIRED_ENDPOINTS[action]
        if not any(session.has_parsed(endpoint) for endpoint in required):
            if any(session.has_seen(endpoint) for endpoint in required):
                raise RuntimeError("未取得本任务目标的有效主记录：" + describe_primary_failure(summary, required))
            raise RuntimeError("未收到目标接口镜像；请核对 Vector 作用域、小红书页面与 HOOK 通道")
        if not has_target_record(records, action, target):
            raise RuntimeError("目标接口已解析，但记录中的笔记或用户 ID 与本任务目标不符")
        # 最后一个主响应确认后，后端才将整篇笔记/用户资料标记为已采。
        session.assert_no_loss()
        delivery.finalize()
        uploaded = delivery.summary()
        dispatched = scheduling.summary()
        self.log("消息投递=%d；历史复用=%d；新详情=%d；详情复用=%d" % (
            uploaded["uploaded"], uploaded["skipped"], dispatched["created"], dispatched["reused"]))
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
            "uploaded": uploaded["uploaded"],
            "skipped": uploaded["skipped"],
            "details_created": dispatched["created"],
            "details_reused": dispatched["reused"],
        }


TaskClass = XhsSofaTask
