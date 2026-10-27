"""消费 HOOK 缓冲，只筛选指定小红书接口并累计解析后的公开字段。"""

import json
import time
from urllib.parse import parse_qs, urlsplit

from services.parser import ALIASES, COMMENTS, DETAIL, ENDPOINTS, IMAGEFEED, POSTED, SEARCH, USER, parse_response


TARGET_APP = "com.xingin.xhs"


def describe_primary_failure(summary, endpoints):
    """Static reasons only; never include response bodies, request headers or account data."""
    details = []
    for endpoint in endpoints:
        name = ALIASES[endpoint]
        if name in summary.get("parsed", []):
            continue
        reason = summary.get("parse_errors", {}).get(name)
        if name in summary.get("body_omitted", []):
            reason = "响应正文被省略或截断"
        if not reason:
            reason = summary.get("target_rejections", {}).get(name)
        if not reason:
            reason = "已命中但没有可关联目标的有效记录" if name in summary.get("seen", []) else "未收到接口响应"
        details.append("%s：%s" % (name, reason))
    return "；".join(details)


class CaptureSession:
    endpoints = ENDPOINTS

    def __init__(self, task, keyword, target_action="", target_id="", on_response=None):
        self.task = task
        self.keyword = keyword
        self.target_action = target_action
        self.target_id = target_id
        self.on_response = on_response
        self.started_ms = int(time.time() * 1000)
        self._seen = set()
        self._parsed = set()
        self._ended = set()
        self._omitted = set()
        self._omitted_bytes = {}
        self._errors = {}
        self._rejections = {}
        self._records = {}
        self._hits = {endpoint: 0 for endpoint in ENDPOINTS}
        self._list_data = {endpoint: 0 for endpoint in (SEARCH, POSTED)}
        self._keyword_unverified = False
        self._loss_baseline = None

    def _channel_stats(self):
        raw = self.task.hook.stats()
        stats = json.loads(str(raw)) if not isinstance(raw, dict) else raw
        if (not isinstance(stats, dict) or stats.get("started") is not True
                or type(stats.get("dropped")) is not int or stats["dropped"] < 0
                or not isinstance(stats.get("targets"), list)
                or type(stats.get("buffered")) is not int or stats["buffered"] < 0):
            raise RuntimeError("HOOK 完整性统计不可用，不能确认资源采集完成")
        target_dropped = 0
        for target in stats["targets"]:
            if isinstance(target, dict) and target.get("app") == TARGET_APP:
                if type(target.get("dropped")) is not int or target["dropped"] < 0:
                    raise RuntimeError("目标 HOOK 丢包统计无效")
                target_dropped += target["dropped"]
        return (stats["dropped"], target_dropped), stats

    def begin_window(self):
        self._loss_baseline, _ = self._channel_stats()

    def assert_no_loss(self):
        counts, stats = self._channel_stats()
        if self._loss_baseline is None or counts != self._loss_baseline:
            raise RuntimeError("本轮 HOOK 镜像丢失或计数重置，不能标记资源已采")
        if stats.get("targetReady") is not True or stats["buffered"] != 0:
            raise RuntimeError("HOOK 目标未就绪或仍有未处理响应，不能标记资源已采")

    def collect_for(self, seconds):
        deadline = time.monotonic() + max(0, int(seconds))
        while time.monotonic() < deadline and not self.task.timeout_reached():
            if self.task.remaining_seconds() <= 2:
                break
            remaining = deadline - time.monotonic()
            if remaining < 1:
                break
            try:
                raw = self.task.hook.wait("", "", min(3, int(remaining)))
            except Exception as exc:
                if "等待镜像流量超时" in str(exc):
                    continue
                raise
            try:
                mirror = json.loads(raw)
            except (TypeError, ValueError):
                # 非法单条镜像不能终止整轮采集；不输出原始内容。
                continue
            # 上传/派生失败必须传到任务层，不能当作无效镜像吞掉。
            self._accept(mirror)

    def _accept(self, mirror):
        if not isinstance(mirror, dict) or mirror.get("app") != TARGET_APP:
            return
        timestamp = mirror.get("ts")
        if isinstance(timestamp, (int, float)) and timestamp < self.started_ms - 1000:
            return
        request = mirror.get("request") or {}
        response = mirror.get("response") or {}
        if not isinstance(request, dict) or not isinstance(response, dict):
            return
        url = request.get("url") or ""
        endpoint = urlsplit(url).path.strip("/")
        if endpoint not in ENDPOINTS:
            return
        allowed = {"search": (SEARCH,), "note": (DETAIL, IMAGEFEED, COMMENTS),
                   "user": (USER, POSTED)}.get(self.target_action, ENDPOINTS)
        if endpoint not in allowed:
            return
        if endpoint == SEARCH and (not self.keyword or not self._is_keyword_request(request, url)):
            return
        target_values = self._target_request_values(endpoint, request, url)
        if target_values and any(value != self.target_id for value in target_values):
            self._rejections[endpoint] = "请求中的目标ID与本任务不匹配"
            return
        self._seen.add(endpoint)
        self._hits[endpoint] += 1

        flags = ("bodyOmitted", "bodyTruncated", "truncated", "body_omitted", "body_truncated")
        if any(response.get(flag) or mirror.get(flag) for flag in flags):
            self._omitted.add(endpoint)
            size = self._content_length(response.get("headers"))
            if size is not None:
                current = self._omitted_bytes.get(endpoint, 0)
                self._omitted_bytes[endpoint] = max(current if isinstance(current, int) else 0, size)
            else:
                self._omitted_bytes.setdefault(endpoint, "unknown")
            return
        if response.get("status") != 200:
            self._errors[endpoint] = "HTTP %s" % response.get("status")
            return
        body = response.get("body")
        if not isinstance(body, str) or not body.strip():
            self._errors[endpoint] = "响应体为空"
            return
        try:
            progress = getattr(self.task, "progress", None)
            if callable(progress):
                progress("parsing", records=len(self._records))
            payload = json.loads(body.lstrip("\ufeff"))
        except (TypeError, ValueError):
            self._errors[endpoint] = "响应体不是 JSON（可能压缩、加密或格式变化）"
            return
        note_id = self._request_values(request, url, ("note_id", "noteId"))
        fallback_note_id = note_id[0] if len(set(note_id)) == 1 else ""
        records, recognized = parse_response(endpoint, payload, fallback_note_id)
        if not recognized:
            self._errors[endpoint] = "JSON 字段结构未识别"
            return
        if not self._response_belongs_to_target(endpoint, target_values, records):
            if endpoint in (DETAIL, IMAGEFEED):
                notes = [row for row in records if row.get("kind") == "note"]
                self._rejections[endpoint] = ("主响应返回空笔记列表或笔记缺少ID" if not notes
                                             else "主响应中的笔记ID与本任务不匹配")
            else:
                self._rejections[endpoint] = "响应中没有可关联本任务目标的记录"
            return
        self._parsed.add(endpoint)
        # 后续一页成功不能掩盖先前漏掉的页，否则会错误确认整条详情已采。
        if self._explicit_page_end(payload) and self._end_belongs_to_target(
                endpoint, request, url, records):
            self._ended.add(endpoint)
        new_notes = 0
        for record in records:
            key = (record["kind"], record.get("id"))
            previous = self._records.get(key)
            if previous is None:
                if record["kind"] == "note":
                    new_notes += 1
                record["sources"] = [endpoint]
                self._records[key] = record
            else:
                if endpoint not in previous["sources"]:
                    previous["sources"].append(endpoint)
                for field, value in record.items():
                    if field == "author" and isinstance(value, dict):
                        previous.setdefault("author", {}).update({
                            key: val for key, val in value.items()
                            if val and not previous.get("author", {}).get(key)
                        })
                    elif field not in ("kind", "id", "sources") and value and not previous.get(field):
                        previous[field] = value
        if endpoint in self._list_data:
            note_count = sum(row.get("kind") == "note" for row in records)
            # 统计本轮新拦截到的有效非空列表响应，不以笔记ID去重结果代替流量。
            # 空列表、其它关键词、正文缺失或结构无法解析均不能重置静默计数。
            if note_count:
                self._list_data[endpoint] += 1
            progress = getattr(self.task, "progress", None)
            if callable(progress):
                progress("parsing", records=len(self._records))
            self.task.log("列表响应：解析笔记 %d 条；新增 %d；重复 %d；累计 %d" % (
                note_count, new_notes, note_count - new_notes, len(self.notes(endpoint))))
        if self.on_response is not None:
            self.on_response(mirror, endpoint, records)

    def _target_request_values(self, endpoint, request, url):
        if not self.target_id:
            return []
        if self.target_action == "note":
            return self._request_values(request, url, ("note_id", "noteId"))
        if self.target_action == "user":
            return self._request_values(request, url, ("user_id", "userId", "uid"))
        return []

    def _response_belongs_to_target(self, endpoint, values, records):
        if not self.target_id or self.target_action in ("", "search"):
            return True
        if self.target_action == "note":
            if endpoint in (DETAIL, IMAGEFEED):
                return any(row.get("kind") == "note" and row.get("id") == self.target_id
                           for row in records)
            if values and any(row.get("note_id") and row["note_id"] != self.target_id for row in records):
                self._errors[endpoint] = "评论正文的笔记ID与请求目标冲突"
                return False
            return bool(values) or any(row.get("note_id") == self.target_id for row in records)
        if self.target_action == "user":
            if endpoint == USER:
                return any(row.get("kind") == "user" and row.get("id") == self.target_id
                           for row in records)
            if values and any(isinstance(row.get("author"), dict) and row["author"].get("id")
                              and row["author"]["id"] != self.target_id for row in records):
                self._errors[endpoint] = "笔记列表作者ID与请求目标冲突"
                return False
            return bool(values) or any(isinstance(row.get("author"), dict)
                                       and row["author"].get("id") == self.target_id
                                       for row in records)
        return False

    @staticmethod
    def _explicit_page_end(payload):
        """Only a parsed data.has_more/hasMore false or numeric zero is an end signal."""
        data = payload.get("data") if isinstance(payload, dict) else None
        if not isinstance(data, dict):
            return False
        values = [data[key] for key in ("has_more", "hasMore") if key in data]
        # A missing field, a string like "0", or contradictory aliases is not proof.
        return bool(values) and all(
            value is False or (type(value) in (int, float) and value == 0)
            for value in values
        )

    def _end_belongs_to_target(self, endpoint, request, url, records):
        """详情任务只信可关联到目标 ID 的分页终点。"""
        if not self.target_id or self.target_action == "search":
            return True
        if self.target_action == "note" and endpoint == COMMENTS:
            values = self._request_values(request, url, ("note_id", "noteId"))
            return (all(value == self.target_id for value in values) if values else
                    any(row.get("note_id") == self.target_id for row in records))
        if self.target_action == "user" and endpoint == POSTED:
            values = self._request_values(request, url, ("user_id", "userId", "uid"))
            return (all(value == self.target_id for value in values) if values else
                    any(row.get("kind") == "note" and
                        isinstance(row.get("author"), dict) and
                        row["author"].get("id") == self.target_id for row in records))
        return False

    def _is_keyword_request(self, request, url):
        # 任一明确的搜索词不符，就不能把该请求归入本轮搜索。
        values = self._request_values(request, url,
                                      ("keyword", "query", "search_key", "searchKey"))
        if values:
            return all(value == self.keyword for value in values)
        # UI与clear()不能证明这条请求的关键词；不可据此写入永久来源关联。
        self._keyword_unverified = True
        self._errors[SEARCH] = "搜索请求缺少可核实关键词，未上传或派生详情"
        return False

    @staticmethod
    def _request_values(request, url, keys):
        values = []
        key_set = set(keys)
        query = parse_qs(urlsplit(str(url)).query, keep_blank_values=True)
        for key in key_set:
            values.extend(str(value).strip() for value in query.get(key, ()))

        body = request.get("body")
        if not isinstance(body, str) or not body:
            return values
        try:
            decoded = json.loads(body)
        except (TypeError, ValueError):
            decoded = None
        if isinstance(decoded, dict):
            for key in key_set:
                if key in decoded:
                    values.append(str(decoded[key]).strip())
        elif decoded is None:
            form = parse_qs(body, keep_blank_values=True)
            for key in key_set:
                values.extend(str(value).strip() for value in form.get(key, ()))
        return values

    @staticmethod
    def _content_length(headers):
        if isinstance(headers, dict):
            for key, value in headers.items():
                if key.lower() == "content-length":
                    try:
                        return max(0, int(value))
                    except (TypeError, ValueError):
                        return None
        return None

    def notes(self, source=None):
        return [row for row in self._records.values()
                if row["kind"] == "note" and (source is None or source in row["sources"])]

    def records(self):
        return list(self._records.values())

    def has_seen(self, endpoint):
        return endpoint in self._seen

    def has_parsed(self, endpoint):
        return endpoint in self._parsed

    def reached_end(self, endpoint):
        return endpoint in self._ended

    def hit_count(self, endpoint):
        return self._hits.get(endpoint, 0)

    def list_data_count(self, endpoint):
        return self._list_data.get(endpoint, 0)

    def summary(self):
        names = lambda paths: sorted(ALIASES[path] for path in paths)
        return {
            "keyword": self.keyword,
            "keyword_unverified": self._keyword_unverified,
            "seen": names(self._seen),
            "parsed": names(self._parsed),
            "missing": names(set(ENDPOINTS) - self._seen),
            "body_omitted": names(self._omitted),
            "omitted_bytes": {ALIASES[key]: size for key, size in self._omitted_bytes.items()},
            "parse_errors": {ALIASES[key]: error for key, error in self._errors.items()},
            "target_rejections": {ALIASES[key]: reason for key, reason in self._rejections.items()},
            "hits": {ALIASES[key]: count for key, count in self._hits.items() if count},
            "records": len(self._records),
            "note_count": len(self.notes()),
            "comment_count": sum(row["kind"] == "comment" for row in self._records.values()),
            "user_count": sum(row["kind"] == "user" for row in self._records.values()),
        }
