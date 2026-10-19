"""Deliver complete response JSON; defer the task resource's completion until finalize."""

import hashlib
import json
import re
from concurrent.futures import CancelledError
from urllib.parse import urlsplit

from services.parser import DETAIL, ENDPOINTS, IMAGEFEED, USER


MAX_RESPONSE_BYTES = 20 * 1024 * 1024


def _reject_constant(_value):
    raise ValueError("响应 JSON 包含非有限数值")


def _source(url, endpoint):
    if (not isinstance(url, str) or not url or len(url) > 4096
            or any(char.isspace() or ord(char) < 32 or 127 <= ord(char) <= 159 for char in url)):
        raise ValueError("响应来源 URL 无效")
    try:
        parsed = urlsplit(url)
        scheme, host, port = parsed.scheme.lower(), parsed.hostname, parsed.port
        if (scheme not in ("http", "https") or not host or not host.isascii()
                or parsed.username is not None or parsed.password is not None
                or (port is not None and not 1 <= port <= 65535)):
            raise ValueError()
        path = parsed.path or "/"
        if endpoint not in ENDPOINTS or path.strip("/") != endpoint:
            raise ValueError()
    except ValueError:
        raise ValueError("响应来源 URL 或接口不匹配") from None
    host = host.lower()
    if ":" in host:
        host = "[" + host + "]"
    default_port = port is None or port == (80 if scheme == "http" else 443)
    return host + ("" if default_port else ":" + str(port)) + path


def _snapshot(capture, endpoint):
    if not isinstance(capture, dict):
        raise ValueError("响应镜像必须是完整 HOOK 事件")
    request, response = capture.get("request"), capture.get("response")
    if not isinstance(request, dict) or not isinstance(response, dict):
        raise ValueError("响应镜像缺少 request/response")
    flags = ("bodyOmitted", "bodyTruncated", "truncated", "body_omitted", "body_truncated")
    if any(response.get(flag) or capture.get(flag) for flag in flags):
        raise ValueError("响应体已省略或截断，不能上传为完整结果")
    if type(response.get("status")) is not int or response["status"] != 200:
        raise ValueError("响应 HTTP 状态不是 200")
    url = request.get("url")
    source_endpoint = _source(url, endpoint)
    body = response.get("body")
    if isinstance(body, str):
        try:
            body = json.loads(body.lstrip("\ufeff"), parse_constant=_reject_constant)
        except (ValueError, TypeError):
            raise ValueError("响应体不是有效 JSON 对象或数组") from None
    if not isinstance(body, (dict, list)):
        raise ValueError("响应体必须是 JSON 对象或数组")
    try:
        canonical = json.dumps(body, ensure_ascii=False, allow_nan=False, sort_keys=True, separators=(",", ":"))
        encoded = canonical.encode("utf-8")
    except (ValueError, TypeError, UnicodeError):
        raise ValueError("响应体不能序列化为有限 JSON") from None
    if len(encoded) > MAX_RESPONSE_BYTES:
        raise ValueError("完整响应 JSON 超过 20 MiB，未截断或上传")
    fingerprint = hashlib.sha256(source_endpoint.encode("utf-8") + b"\n" + encoded).hexdigest()
    return {"url": url, "endpoint": source_endpoint, "body": canonical, "fingerprint": fingerprint}


class ResponseDelivery:
    """One task run. Only finalize may complete the original note/user resource."""

    def __init__(self, task, action, target, source_word="", attempts=3):
        if action not in ("search", "note", "user") or not isinstance(target, str) or not target:
            raise ValueError("响应投递需要有效 action/target")
        if action in ("note", "user") and re.fullmatch(r"[A-Za-z0-9_-]{1,128}", target) is None:
            raise ValueError("目标 ID 必须是 1~128 位字母、数字、下划线或连字符")
        if not isinstance(source_word, str) or len(source_word) > 256:
            raise ValueError("source_word 必须是不超过 256 字的字符串")
        if type(attempts) is not int or not 1 <= attempts <= 3:
            raise ValueError("响应投递最多尝试 1~3 次")
        self.task, self.action, self.target = task, action, target
        self.source_word, self.attempts = source_word, attempts
        self._primary = None
        self._primary_complete = False
        self._finalized = False
        self._failure = None
        self._sent = set()
        self._uploaded = self._skipped = self._duplicates = self._retries = 0
        self._queues, self._exchanges = set(), set()

    def _active(self):
        return not self.task.timeout_reached() and self.task.remaining_seconds() > 0

    def _ready(self):
        if self._failure is not None:
            raise self._failure
        if not self._active():
            raise CancelledError("任务已停止或超时，停止响应投递")

    def _is_primary(self, endpoint, records):
        if self.action == "note" and endpoint in (DETAIL, IMAGEFEED):
            kind = "note"
        elif self.action == "user" and endpoint == USER:
            kind = "user"
        else:
            return False
        return any(isinstance(row, dict) and row.get("kind") == kind and row.get("id") == self.target
                   for row in records)

    @staticmethod
    def _retryable(error):
        if isinstance(error, (ValueError, TypeError, CancelledError, InterruptedError)):
            return False
        if "Cancel" in type(error).__name__ or "Interrupt" in type(error).__name__:
            return False
        try:
            getter = getattr(error, "getCode", None)
            code = getter() if callable(getter) else getattr(error, "code", None)
            if isinstance(code, int) and 400 <= code < 500:
                return False
        except Exception:
            pass
        return True

    @staticmethod
    def _identify(snapshot, resource_id):
        snapshot["resource_id"] = resource_id
        key_data = snapshot["endpoint"] + "\n" + snapshot["body"] + "\n" + resource_id
        snapshot["record_key"] = "xhs-response:" + hashlib.sha256(key_data.encode("utf-8")).hexdigest()
        return snapshot

    def _aux_resource_id(self, fingerprint):
        scope = hashlib.sha256(self.target.encode("utf-8")).hexdigest() if self.action == "search" else self.target
        return "capture:%s:%s:%s" % (self.action, scope, fingerprint)

    def _send(self, snapshot):
        key = snapshot["record_key"]
        if key in self._sent:
            self._duplicates += 1
            return None
        for attempt in range(1, self.attempts + 1):
            self._ready()
            # Rebuild from the frozen JSON for every attempt; neither a caller nor a bridge can mutate a retry.
            capture = {"request": {"url": snapshot["url"]},
                       "response": {"status": 200, "body": json.loads(snapshot["body"])}}
            try:
                receipt = self.task.tasks.upload_capture(capture, record_key=key,
                    resource_id=snapshot["resource_id"], source_word=self.source_word)
                confirmed = isinstance(receipt, dict) and receipt.get("confirmed") is True
                skipped = (isinstance(receipt, dict) and receipt.get("duplicate") is True
                           and receipt.get("skipped") is True and receipt.get("reason") == "already_collected")
                if not confirmed and not skipped:
                    raise RuntimeError("响应上传未获得消息队列确认或已采集凭据")
            except Exception as error:
                delay = min(1.0, 0.25 * (2 ** (attempt - 1)))
                if (attempt == self.attempts or not self._retryable(error) or not self._active()
                        or self.task.remaining_seconds() <= delay):
                    raise
                self._retries += 1
                self.task.log("响应上传重试 %d/%d：%s" % (attempt + 1, self.attempts, type(error).__name__))
                self.task.sleep(delay)
                continue
            self._sent.add(key)
            self._uploaded += int(confirmed)
            self._skipped += int(skipped and not confirmed)
            for field, values in (("queueName", self._queues), ("exchangeName", self._exchanges)):
                if isinstance(receipt.get(field), str) and receipt[field]:
                    values.add(receipt[field])
            return receipt

    def accept(self, capture, endpoint, records):
        try:
            self._ready()
            if self._finalized:
                raise RuntimeError("响应投递已经结束，不能在标记完成后继续接收正文")
            snapshot = _snapshot(capture, endpoint)
            if self._primary is not None and snapshot["fingerprint"] == self._primary["fingerprint"]:
                self._duplicates += 1
                return None
            if self._primary is None and self._is_primary(endpoint, records):
                resource_id = self.target if self.action == "note" else "user:" + self.target
                self._primary = self._identify(snapshot, resource_id)
                return None
            return self._send(self._identify(snapshot, self._aux_resource_id(snapshot["fingerprint"])))
        except Exception as error:
            self._failure = error
            raise

    def finalize(self):
        try:
            self._ready()
            if self._finalized:
                return self.summary()
            if self.action in ("note", "user"):
                if self._primary is None:
                    raise RuntimeError("没有包含本任务目标的完整主响应，不能标记资源采集完成")
                self._send(self._primary)
                self._primary_complete = True
                self._primary = None
            self._finalized = True
            return self.summary()
        except Exception as error:
            self._failure = error
            raise

    def summary(self):
        return {"uploaded": self._uploaded, "skipped": self._skipped, "duplicates": self._duplicates,
                "retries": self._retries, "pending_primary": self._primary is not None,
                "primary_complete": self._primary_complete,
                "queue_names": sorted(self._queues), "exchange_names": sorted(self._exchanges)}
