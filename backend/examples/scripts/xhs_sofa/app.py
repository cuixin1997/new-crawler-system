"""小红书搜索采集入口。脚本包入口设为 app.py，能力勾选 accessibility,hook。"""

import json

from base_task import BaseTask
from pages.search import SearchPage
from pages.note import NotePage
from pages.user import UserPage
from services.capture import CaptureSession
from services.parser import SEARCH
from services.storage import save_records


class XhsSofaTask(BaseTask):
    name = "小红书沙发搜索采集"

    def run(self):
        keyword = str(self.params.get("keyword") or "沙发").strip()
        if not keyword:
            raise ValueError("搜索词不能为空")
        mode = str(self.params.get("mode") or "auto").lower()
        if mode not in ("auto", "guided", "manual"):
            raise ValueError("mode 只能是 auto、guided 或 manual")

        session = CaptureSession(self, keyword)
        self.hook.clear()  # 只处理本次搜索开始后的镜像
        self.log("开始采集：关键词=%s；目标接口=%d 条" % (keyword, len(session.endpoints)))

        try:
            if mode in ("auto", "guided"):
                search_page = SearchPage(self)
                search_page.search(keyword)
                session.collect_for(14)
                if not session.has_parsed(SEARCH):
                    search_page.retry_sort_bounded(session)
                if mode == "guided":
                    self.log("引导模式：已搜索，请在小红书前台打开图文笔记、评论和作者主页")
                    session.collect_for(45)
                else:
                    note_page = NotePage(self)
                    opened_note = note_page.visit_first_note(session)
                    if opened_note:
                        session.collect_for(9)
                        comments_opened = note_page.open_comments()
                        session.collect_for(8)
                        UserPage(self).open_author(session, opened_note,
                                                   close_overlay=comments_opened)
                        session.collect_for(11)
            else:
                self.log("手动模式：请在小红书前台搜索并浏览结果、笔记、评论和作者主页")
                session.collect_for(45)
        finally:
            # 即使页面操作失败，也保留本轮已经解析出的公开字段。
            session.collect_for(2)
            path = save_records(__file__, self.task_id, session.records())
            self.log("采集文件：%s；解析记录=%d" % (path, len(session.records())))

        summary = {"file": path, **session.summary()}
        self.log("接口命中=%s；成功解析=%s；响应体缺失=%s" % (
            ",".join(summary["seen"]) or "无",
            ",".join(summary["parsed"]) or "无",
            ",".join(summary["body_omitted"]) or "无",
        ))
        self.log("未触发接口=%s" % (",".join(summary["missing"]) or "无"))
        if summary["omitted_bytes"] or summary["parse_errors"]:
            self.log("省略正文长度/解析错误：%s" % json.dumps({
                "omitted_bytes": summary["omitted_bytes"],
                "parse_errors": summary["parse_errors"],
            }, ensure_ascii=False))
        if not session.has_seen(SEARCH):
            raise RuntimeError("未收到沙发搜索接口镜像；请核对 Vector 作用域、目标 App 的 OkHttp 实现和搜索页操作")
        if not session.has_parsed(SEARCH):
            raise RuntimeError("已收到沙发搜索接口镜像，但响应体缺失或结构未识别；详情见任务日志")
        return summary


TaskClass = XhsSofaTask
