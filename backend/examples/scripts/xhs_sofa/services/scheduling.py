"""把调用方已核实的列表笔记派成详情任务，不在这里读取页面或上传数据。"""

import re


_NOTE_ID = re.compile(r"[A-Za-z0-9_-]{1,128}\Z")
_MAX_ID = (1 << 63) - 1


def _positive_id(value):
    return type(value) is int and 0 < value <= _MAX_ID


class DetailScheduler:
    """一次执行内的派发器；跨词/跨轮次资源去重由后端 create_detail 负责。

    schedule 只接收当前 SEARCH/POSTED 响应已验证的 records。跟任务直接
    登记一级笔记，后端在来源根任务成功前阻止领取；不再创建二级分组。
    """

    def __init__(self, task, enabled=True, detail_biz_code="", source_word=""):
        if type(enabled) is not bool:
            raise TypeError("enabled 必须是 bool")
        if not isinstance(detail_biz_code, str) or len(detail_biz_code) > 64:
            raise ValueError("detail_biz_code 必须是不超过64字的业务编码")
        if detail_biz_code and not re.fullmatch(r"[A-Za-z0-9_\-]{2,64}", detail_biz_code):
            raise ValueError("detail_biz_code 格式无效")
        if not isinstance(source_word, str) or len(source_word) > 256:
            raise ValueError("source_word 必须是不超过256字的字符串")
        self.task = task
        self.enabled = enabled
        self.detail_biz_code = detail_biz_code
        self.source_word = source_word
        self._seen = set()
        self._counts = {"created": 0, "reused": 0, "collected": 0}
        if enabled and getattr(task, "level", -1) != 0:
            raise ValueError("只有跟任务可以派发一级笔记详情；一级、二级任务请关闭spawn_details")

    def summary(self):
        return dict(self._counts)

    def schedule(self, records):
        if not self.enabled:
            return self.summary()
        self._check_active()
        if isinstance(records, (str, bytes, dict)):
            raise TypeError("records 必须是已验证列表响应的记录序列")
        for record in records:
            self._check_active()
            if not isinstance(record, dict) or record.get("kind") != "note":
                continue
            note_id = record.get("id")
            if not isinstance(note_id, str) or not _NOTE_ID.fullmatch(note_id) or note_id in self._seen:
                continue
            self._check_active()
            options = {
                "biz_code": self.detail_biz_code,
                "name": ("笔记详情 " + note_id)[:128],
                "params": {"action": "note", "note_id": note_id,
                           "source_word": self.source_word, "spawn_details": False},
                "source_word": self.source_word,
            }
            result = self.task.tasks.create_detail(note_id, **options)
            if (not isinstance(result, dict) or not _positive_id(result.get("taskId"))
                    or type(result.get("created")) is not bool
                    or (not result["created"] and not
                        (result.get("duplicate") is True or result.get("collected") is True))):
                raise RuntimeError("详情任务未获得有效云端回执")
            # Never hide an uncertain/failed API call as a local duplicate.
            self._seen.add(note_id)
            self._counts["created" if result["created"] else "reused"] += 1
            if result.get("collected") is True:
                self._counts["collected"] += 1
        return self.summary()

    def _check_active(self):
        if self.task.timeout_reached():
            raise TimeoutError("任务已取消或超时，停止派发笔记详情")
