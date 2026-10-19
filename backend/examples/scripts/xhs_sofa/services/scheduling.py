"""把调用方已核实的列表笔记派成详情任务，不在这里读取页面或上传数据。"""

import re


_NOTE_ID = re.compile(r"[A-Za-z0-9_-]{1,128}\Z")
_MAX_ID = (1 << 63) - 1


def _positive_id(value):
    return type(value) is int and 0 < value <= _MAX_ID


class DetailScheduler:
    """一次执行内的派发器；跨词/跨轮次资源去重由后端 create_detail 负责。

    schedule 只接收当前 SEARCH/POSTED 响应已验证的 records。根任务复用一
    个纯一级分组，仍由当前正在执行的根任务把详情注册在该分组下面。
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
        self._parent_id = None
        self._counts = {"created": 0, "reused": 0, "collected": 0}
        if enabled and getattr(task, "level", -1) not in (0, 1):
            raise ValueError("只有跟任务或一级列表任务能派发笔记详情；二级任务请关闭spawn_details")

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
            parent = self._detail_parent()
            self._check_active()
            options = {
                "biz_code": self.detail_biz_code,
                "name": ("笔记详情 " + note_id)[:128],
                "params": {"action": "note", "note_id": note_id,
                           "source_word": self.source_word, "spawn_details": False},
                "source_word": self.source_word,
            }
            if parent is not None:
                options["parent_id"] = parent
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

    def _detail_parent(self):
        if self.task.level == 1:
            return None  # The backend fixes an active level-one source as its own parent.
        if self._parent_id is not None:
            return self._parent_id
        if not _positive_id(getattr(self.task, "task_id", None)):
            raise ValueError("当前跟任务编号无效")
        existing = self._find_group()
        if existing is not None:
            self._parent_id = existing
            return existing
        self._check_active()
        created = self.task.spawn_child(
            name="笔记详情分组 #%s" % self.task.task_id,
            params={"action": "detail_group", "_xhs_detail_group": 1,
                    "_source_task_id": self.task.task_id},
            biz_code=self.task.biz_code,
            interval_seconds=0,
        )
        if not _positive_id(created):
            raise RuntimeError("未成功创建一级详情分组")
        # Do not trust only a positive spawn receipt: verify the actual parent and marker.
        self._check_active()
        confirmed = self._find_group(wanted_id=created)
        if confirmed is None:
            raise RuntimeError("云端未确认一级详情分组与当前跟任务的关联")
        self._parent_id = confirmed
        return confirmed

    def _find_group(self, wanted_id=None):
        matches = []
        for row in self.task.tasks.iter(biz_code=self.task.biz_code, level=1):
            self._check_active()
            if not isinstance(row, dict) or row.get("bizCode") != self.task.biz_code or row.get("level") != 1:
                continue
            parent = row.get("parentTaskId", row.get("parentId"))
            params = row.get("params")
            row_id = row.get("taskId", row.get("id"))
            if (parent != self.task.task_id or not _positive_id(row_id) or not isinstance(params, dict)
                    or params.get("action") != "detail_group"
                    or type(params.get("_xhs_detail_group")) is not int
                    or params["_xhs_detail_group"] != 1
                    or type(params.get("_source_task_id")) is not int
                    or params["_source_task_id"] != self.task.task_id):
                continue
            if row.get("enabled") is not True:
                raise RuntimeError("一级详情分组已被停用，请人工恢复；不会另建分组绕过暂停")
            matches.append(row_id)
        if wanted_id is not None:
            return wanted_id if wanted_id in matches else None
        return min(matches) if matches else None
