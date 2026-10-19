"""Task-scoped cloud operations; authentication and run identity stay inside the native executor."""

import json


MAX_UPLOAD_BYTES = 256 * 1024
_MAX_ID = (1 << 63) - 1
_STATUSES = ("", "pending", "running", "success", "fail")


def _integer(value, name, low, high):
    if not isinstance(value, int) or isinstance(value, bool) or not low <= value <= high:
        raise ValueError("%s 必须是 %d~%d 之间的整数" % (name, low, high))
    return value


def _text(value, name, maximum, required=False):
    if not isinstance(value, str) or len(value) > maximum or (required and not value.strip()):
        raise ValueError("%s 必须是%s不超过 %d 字的字符串" % (name, "非空、" if required else "", maximum))
    return value


def _reject_constant(value):
    raise ValueError("非有限 JSON 数值：" + value)


def _object(raw, operation):
    try:
        result = json.loads(str(raw), parse_constant=_reject_constant)
    except (ValueError, TypeError) as error:
        raise RuntimeError("任务 API %s 返回无效 JSON" % operation) from error
    if not isinstance(result, dict):
        raise RuntimeError("任务 API %s 返回值必须是对象" % operation)
    return result


def _json(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":"))


class NativeTasks:
    """BaseTask.tasks facade. Native callbacks check lifecycle for every call, including cached facades."""

    def __init__(self, ctx):
        self._ctx = ctx

    def list(self, biz_code="", level=None, status="", cursor=0, limit=100):
        """返回授权任务的一页；空业务编码表示当前业务，level=None 表示全部级别。"""
        _text(biz_code, "biz_code", 64)
        native_level = -1 if level is None else _integer(level, "level", 0, 2)
        if status not in _STATUSES:
            raise ValueError("status 必须是 pending/running/success/fail 或空字符串")
        _integer(cursor, "cursor", 0, _MAX_ID)
        _integer(limit, "limit", 1, 100)
        result = _object(self._ctx.listTasks(biz_code, native_level, status, cursor, limit), "list")
        if (not isinstance(result.get("items"), list)
                or not all(isinstance(item, dict) for item in result["items"])
                or not isinstance(result.get("hasMore"), bool)):
            raise RuntimeError("任务 API list 分页结果无效")
        try:
            _integer(result.get("nextCursor"), "nextCursor", 0, _MAX_ID)
        except ValueError as error:
            raise RuntimeError("任务 API list 游标无效") from error
        return result

    def iter(self, biz_code="", level=None, status="", cursor=0, limit=100):
        """顺序读取各页；服务端游标不前进时停止并报错，避免无限循环。"""
        while True:
            page = self.list(biz_code=biz_code, level=level, status=status, cursor=cursor, limit=limit)
            if page["hasMore"] and (not page["items"] or page["nextCursor"] <= cursor):
                raise RuntimeError("任务 API 分页游标未前进，已停止迭代")
            yield from page["items"]
            if not page["hasMore"]:
                return
            cursor = page["nextCursor"]

    def create_detail(self, detail_id, parent_id=None, biz_code="", name="", params=None, source_word=""):
        """请求二级详情任务；已采集资源可能复用原层级任务，上级与去重策略由后端确认。"""
        _text(detail_id, "detail_id", 256, required=True)
        _text(biz_code, "biz_code", 64)
        _text(name, "name", 128)
        _text(source_word, "source_word", 256)
        parent = 0 if parent_id is None else _integer(parent_id, "parent_id", 1, _MAX_ID)
        if params is None:
            params = {}
        if not isinstance(params, dict):
            raise TypeError("详情任务 params 必须是 dict")
        if "detail_id" in params and params["detail_id"] != detail_id:
            raise ValueError("params.detail_id 与 detail_id 冲突")
        encoded = _json(params)
        if len(encoded) > 4000:
            raise ValueError("详情任务 params JSON 不能超过 4000 字")
        result = _object(self._ctx.createDetailTask(detail_id, parent, biz_code, name, encoded, source_word), "create_detail")
        actual_level = result.get("level")
        created = result.get("created")
        reused = result.get("duplicate") is True or result.get("collected") is True
        if (type(result.get("taskId")) is not int or not 0 < result["taskId"] <= _MAX_ID
                or type(actual_level) is not int or actual_level not in (0, 1, 2)
                or type(result.get("requestedLevel")) is not int or result["requestedLevel"] != 2
                or type(created) is not bool or (created and actual_level != 2)
                or (not created and not reused)):
            raise RuntimeError("创建详情任务返回了无效的任务编号或层级")
        return result

    def upload(self, data, *, record_key, resource_id="", source_word=""):
        """提交 JSON 到后端 RabbitMQ；record_key 必须由业务稳定生成，未获确认会抛错。"""
        _text(record_key, "record_key", 128, required=True)
        _text(resource_id, "resource_id", 256)
        _text(source_word, "source_word", 256)
        if not isinstance(data, (dict, list)):
            raise TypeError("上传 data 必须是 dict 或 list")
        encoded = _json(data)
        if len(encoded.encode("utf-8")) > MAX_UPLOAD_BYTES:
            raise ValueError("上传 JSON 不能超过 256 KiB")
        result = _object(self._ctx.uploadTaskData(encoded, resource_id, record_key, source_word), "upload")
        confirmed = result.get("confirmed") is True
        skipped = (result.get("duplicate") is True and result.get("skipped") is True
                   and result.get("reason") == "already_collected")
        if not confirmed and not skipped:
            raise RuntimeError("上传未获得消息队列确认：" + str(result.get("message") or "后端未确认接收"))
        return result
