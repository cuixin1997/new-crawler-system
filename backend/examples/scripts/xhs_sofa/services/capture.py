"""消费 HOOK 缓冲，只筛选指定小红书接口并累计解析后的公开字段。"""

import json
import time
from urllib.parse import parse_qs, urlsplit

from services.parser import ALIASES, COMMENTS, ENDPOINTS, POSTED, SEARCH, parse_response


TARGET_APP = "com.xingin.xhs"


class CaptureSession:
    endpoints = ENDPOINTS

    def __init__(self, task, keyword, target_action="", target_id=""):
        self.task = task
        self.keyword = keyword
        self.target_action = target_action
        self.target_id = target_id
        self.started_ms = int(time.time() * 1000)
        self._seen = set()
        self._parsed = set()
        self._ended = set()
        self._omitted = set()
        self._omitted_bytes = {}
        self._errors = {}
        self._records = {}
        self._hits = {endpoint: 0 for endpoint in ENDPOINTS}
        self._keyword_unverified = False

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
                self._accept(json.loads(raw))
            except (TypeError, ValueError):
                # 非法单条镜像不能终止整轮采集；不输出原始内容。
                continue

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
        if endpoint == SEARCH and (not self.keyword or not self._is_keyword_request(request, url)):
            return
        self._seen.add(endpoint)
        self._hits[endpoint] += 1

        if response.get("bodyOmitted"):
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
        self._parsed.add(endpoint)
        self._errors.pop(endpoint, None)
        if self._explicit_page_end(payload) and self._end_belongs_to_target(
                endpoint, request, url, records):
            self._ended.add(endpoint)
        for record in records:
            key = (record["kind"], record.get("id"))
            previous = self._records.get(key)
            if previous is None:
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
        # 请求体不可读取时，搜索 UI 操作和 clear() 提供本轮关联，但标记为未核实。
        self._keyword_unverified = True
        return True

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
            "hits": {ALIASES[key]: count for key, count in self._hits.items() if count},
            "records": len(self._records),
            "note_count": len(self.notes()),
            "comment_count": sum(row["kind"] == "comment" for row in self._records.values()),
            "user_count": sum(row["kind"] == "user" for row in self._records.values()),
        }
