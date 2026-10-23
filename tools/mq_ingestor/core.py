"""Independent RabbitMQ -> MySQL ingestion, with no connections at import time.

Drivers are imported lazily. Mapping and previews work without either driver.
The GUI owns all user actions; this module never starts a worker implicitly.
"""
from __future__ import annotations

import base64
import datetime as dt
import hashlib
import json
import math
import re
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from decimal import Decimal, InvalidOperation
from typing import Any, Callable

MAX_MESSAGE_BYTES = 64 * 1024 * 1024
MAX_HTTP_BYTES = 8 * 1024 * 1024
INBOX_TABLE = "_ingest_inbox"
_IDENTIFIER = re.compile(r"^[A-Za-z_][A-Za-z0-9_]{0,63}$")
_PATH_KEY = re.compile(r"^[^\W\d]\w*$", re.UNICODE)
_MISSING = object()


class IngestError(Exception):
    """A safe, user-facing error that contains no connection credentials."""


class PayloadConflict(IngestError):
    pass


def _identifier(value: str) -> str:
    if not isinstance(value, str) or not _IDENTIFIER.fullmatch(value):
        raise IngestError("表名和字段名须为不超过64位的字母、数字或下划线，且不能以数字开头")
    return "`" + value + "`"


def _safe_driver_error(exc: Exception, operation: str) -> IngestError:
    code = exc.args[0] if exc.args and isinstance(exc.args[0], int) else None
    reasons = {
        1044: "账号没有目标数据库权限", 1045: "数据库认证失败", 1049: "目标数据库不存在",
        1054: "字段不存在，请重新读取表结构", 1062: "业务唯一键冲突，请核对写入模式",
        1142: "账号缺少执行此操作的权限", 1146: "表不存在，请初始化暂存表或重新选择业务表",
        1153: "消息超过MySQL max_allowed_packet，请检查服务端上限",
        1205: "数据库锁等待超时", 1213: "数据库事务发生死锁",
        1366: "字段值与数据库字符集或类型不兼容", 1406: "字段内容超过数据库长度",
        2003: "数据库连接失败", 2006: "数据库连接已断开", 2013: "数据库连接中断",
    }
    return IngestError(reasons.get(code, operation + "失败，请检查连接、权限与数据类型"))


def _encoded(message: Any) -> bytes:
    try:
        raw = json.dumps(message, ensure_ascii=False, allow_nan=False,
                         sort_keys=True, separators=(",", ":")).encode("utf-8")
    except (TypeError, ValueError, RecursionError, UnicodeError):
        raise IngestError("消息必须是有效JSON，不能包含NaN、Infinity或不可编码字符") from None
    if len(raw) > MAX_MESSAGE_BYTES:
        raise IngestError("完整消息超过64MiB上限")
    return raw


def parse_message(raw: bytes | str) -> dict:
    if isinstance(raw, str):
        raw = raw.encode("utf-8")
    if not isinstance(raw, bytes) or len(raw) > MAX_MESSAGE_BYTES:
        raise IngestError("完整消息超过64MiB上限或消息类型无效")
    try:
        def reject(_value):
            raise ValueError("nonfinite")
        def pairs(items):
            result = {}
            for key, value in items:
                if key in result: raise ValueError("duplicate JSON key")
                result[key] = value
            return result
        def finite_float(value):
            result = float(value)
            if not math.isfinite(result): raise ValueError("nonfinite")
            return result
        message = json.loads(raw.decode("utf-8"), parse_constant=reject,
                             parse_float=finite_float, object_pairs_hook=pairs)
    except (ValueError, UnicodeError, RecursionError):
        raise IngestError("消息不是有效的UTF-8 JSON对象") from None
    if not isinstance(message, dict):
        raise IngestError("消息信封必须是JSON对象")
    return message


def _tokens(path: str) -> list[tuple[str, bool]]:
    if not isinstance(path, str) or len(path) > 2048:
        raise IngestError("字段路径无效或超过2048字符")
    path = path.removeprefix("$.").removeprefix("@.")
    if path in ("", "$", "@"): return []
    if path.startswith("$") or path.startswith("@"):
        raise IngestError("字段路径须使用点号和[]，例如data.data.items[]")
    output = []
    for part in path.split("."):
        array = part.endswith("[]")
        key = part[:-2] if array else part
        if not _PATH_KEY.fullmatch(key):
            raise IngestError("字段路径须使用点号和[]，例如data.data.items[]")
        output.append((key, array))
    return output


def _values(obj: Any, path: str) -> list[Any]:
    values = [obj]
    for key, array in _tokens(path):
        next_values = []
        for value in values:
            if not isinstance(value, dict) or key not in value: continue
            child = value[key]
            if array:
                if isinstance(child, list): next_values.extend(child)
            else:
                next_values.append(child)
        values = next_values
    return values


def _records(message: dict, record_path: str) -> list[dict]:
    values = _values(message, record_path)
    if len(values) == 1 and isinstance(values[0], list): values = values[0]
    if not values:
        raise IngestError("记录路径没有数据；请检查数组路径，空消息不会被标记为已入库")
    if any(not isinstance(value, dict) for value in values):
        raise IngestError("记录路径必须指向JSON对象或对象数组")
    return values


def detect_record_paths(message: dict) -> list[str]:
    """Suggest object arrays before scalar objects, bounded for huge API pages."""
    if not isinstance(message, dict): return []
    arrays: list[str] = []
    objects: list[str] = []
    def visit(value, path, depth):
        if depth > 16 or len(arrays) + len(objects) >= 200: return
        if isinstance(value, dict):
            if value and any(not isinstance(x, (dict, list)) for x in value.values()):
                objects.append(path or "$")
            for key, child in value.items():
                if not isinstance(key, str) or not _PATH_KEY.fullmatch(key): continue
                visit(child, (path + "." if path else "") + key, depth + 1)
        elif isinstance(value, list):
            if value and all(isinstance(x, dict) for x in value[:20]):
                arrays.append(path + "[]")
                # Discover common nested arrays from a few representatives.
                for child in value[:3]: visit(child, path + "[]", depth + 1)
    visit(message, "", 0)
    # Envelope metadata such as sources should not outrank payload records.
    ordered = sorted(arrays, key=lambda x: (not x.startswith("data"), x.count("[]"), len(x)))
    ordered += sorted(objects, key=lambda x: (not x.startswith("data"), -x.count(".")))
    return list(dict.fromkeys(ordered + ["$"]))


def _flatten_paths(obj: Any, prefix: str = "", depth: int = 0) -> list[str]:
    if not isinstance(obj, dict) or depth > 16: return []
    paths = []
    for key, value in obj.items():
        if not isinstance(key, str) or not _PATH_KEY.fullmatch(key): continue
        path = (prefix + "." if prefix else "") + key
        paths.append(path)
        if isinstance(value, dict): paths.extend(_flatten_paths(value, path, depth + 1))
        if len(paths) >= 1000: break
    return paths[:1000]


def source_paths(message: dict, record_path: str) -> list[str]:
    records = _records(message, record_path)
    paths = []
    for record in records[:20]: paths.extend(_flatten_paths(record))
    paths.extend("$." + p for p in _flatten_paths(message)
                 if p.split(".", 1)[0] != "data")
    return list(dict.fromkeys(paths))


def _value(message: dict, record: dict, path: str):
    origin = message if path.startswith("$.") or path == "$" else record
    values = _values(origin, path)
    if not values: return _MISSING
    if len(values) > 1:
        raise IngestError("字段路径得到多个值，请先选择正确的记录数组")
    return values[0]


def _norm(value: str) -> str:
    return re.sub(r"[^a-z0-9\u4e00-\u9fff]", "", value.lower())


_ALIASES = [
    {"noteid", "postid", "笔记id"}, {"userid", "authorid", "用户id", "作者id"},
    {"commentid", "评论id"}, {"nickname", "username", "昵称"},
    {"title", "displaytitle", "标题"}, {"content", "desc", "description", "正文", "内容"},
    {"likedcount", "likecount", "likes", "点赞数"},
    {"commentcount", "commentscount", "评论数"},
    {"collectedcount", "collectcount", "favoritecount", "收藏数"},
    {"createtime", "createdat", "createdtime", "创建时间"},
    {"updatetime", "updatedat", "updatedtime", "更新时间"},
    {"messageid", "消息id"}, {"resourceid", "资源id"},
]


def _alias(a, b):
    return any(a in group and b in group for group in _ALIASES)


def _column_name(column: dict) -> str:
    return str(column.get("name", column.get("column", "")))


def _base_type(column: dict) -> str:
    match = re.match(r"[a-z]+", str(column.get("type", "text")).lower().strip())
    return match.group(0) if match else "text"


def _nullable(column: dict) -> bool:
    return column.get("nullable", True) in (True, "YES", "yes", 1)


def _generated(column: dict) -> bool:
    return bool(column.get("generated") or column.get("auto_increment"))


def _required(column: dict) -> bool:
    return not _generated(column) and not _nullable(column) and column.get("default") is None


def _coerce(value, column: dict):
    name = _column_name(column)
    kind = _base_type(column)
    if value is _MISSING:
        if _required(column): raise IngestError("必填字段未取得值：" + name)
        return _MISSING
    if value is None:
        if not _nullable(column): raise IngestError("非空字段得到null：" + name)
        return None
    try:
        if kind in ("tinyint", "smallint", "mediumint", "int", "integer", "bigint", "bit", "boolean", "bool"):
            if isinstance(value, bool): number = int(value)
            elif isinstance(value, int): number = value
            elif isinstance(value, (str, Decimal)) and re.fullmatch(r"[+-]?\d+", str(value)):
                number = int(value)
            elif isinstance(value, float) and math.isfinite(value) and value.is_integer(): number = int(value)
            else: raise ValueError()
            bits = {"tinyint": 8, "smallint": 16, "mediumint": 24, "int": 32,
                    "integer": 32, "bigint": 64, "bit": 64, "boolean": 1, "bool": 1}[kind]
            if kind == "bit":
                width = re.search(r"\((\d+)\)", str(column.get("type", "")))
                bits = int(width.group(1)) if width else 1
                if not 1 <= bits <= 64: raise ValueError()
            unsigned = "unsigned" in str(column.get("type", "")).lower() or kind in ("bit", "bool", "boolean")
            low, high = (0, 2 ** bits - 1) if unsigned else (-2 ** (bits - 1), 2 ** (bits - 1) - 1)
            if not low <= number <= high: raise ValueError()
            return number
        if kind in ("decimal", "numeric", "float", "double", "real"):
            if isinstance(value, (dict, list, bool)): raise ValueError()
            number = Decimal(str(value))
            if not number.is_finite(): raise ValueError()
            if kind in ("decimal", "numeric"):
                precision = re.search(r"\((\d+)\s*,\s*(\d+)\)", str(column.get("type", "")))
                if precision:
                    total, scale = map(int, precision.groups())
                    actual_scale = max(0, -number.as_tuple().exponent)
                    integer_digits = max(0, number.adjusted() + 1)
                    if actual_scale > scale or integer_digits > total - scale: raise ValueError()
                return number
            result = float(number)
            if not math.isfinite(result): raise ValueError()
            return result
        if kind in ("datetime", "timestamp", "date", "time"):
            if isinstance(value, (int, float, Decimal)):
                stamp = float(value)
                if abs(stamp) > 100_000_000_000: stamp /= 1000
                parsed = dt.datetime.fromtimestamp(stamp, tz=dt.timezone.utc).replace(tzinfo=None)
            elif isinstance(value, str):
                parsed = dt.datetime.fromisoformat(value.replace("Z", "+00:00")) if kind != "time" else dt.time.fromisoformat(value)
                if isinstance(parsed, dt.datetime) and parsed.tzinfo:
                    parsed = parsed.astimezone(dt.timezone.utc).replace(tzinfo=None)
            elif isinstance(value, (dt.datetime, dt.date, dt.time)): parsed = value
            else: raise ValueError()
            if kind == "date" and isinstance(parsed, dt.datetime): return parsed.date()
            if kind == "time" and isinstance(parsed, dt.datetime): return parsed.time()
            return parsed
        if kind == "json":
            if isinstance(value, str):
                # A JSON column receives a JSON string as a string, not as SQL.
                return json.dumps(value, ensure_ascii=False)
            return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
        if kind in ("binary", "varbinary", "blob", "tinyblob", "mediumblob", "longblob"):
            if isinstance(value, bytes): return value
            if isinstance(value, str): return value.encode("utf-8")
            return json.dumps(value, ensure_ascii=False, allow_nan=False).encode("utf-8")
        if isinstance(value, (dict, list)):
            result = json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
        elif isinstance(value, bool): result = "1" if value else "0"
        else: result = str(value)
        size = re.search(r"\((\d+)\)", str(column.get("type", "")))
        if kind in ("char", "varchar") and size and len(result) > int(size.group(1)): raise ValueError()
        return result
    except (ValueError, TypeError, InvalidOperation, OverflowError, OSError):
        raise IngestError("字段类型或长度不兼容：" + name) from None


def suggest_mapping(message: dict, record_path: str, columns: list[dict]) -> list[dict]:
    records = _records(message, record_path)
    paths = source_paths(message, record_path)
    output = []
    for column in columns:
        name = _column_name(column)
        if _generated(column):
            output.append({"column": name, "path": "", "confidence": 0, "reason": "数据库自动生成"}); continue
        candidates = []
        for path in paths:
            # Prefer payload keys over equally named envelope metadata.
            leaf = path.rsplit(".", 1)[-1]
            score = 1.0 if leaf == name else .94 if _norm(leaf) == _norm(name) else .84 if _alias(_norm(leaf), _norm(name)) else 0
            if not score: continue
            try:
                present = False
                for record in records[:20]:
                    value = _value(message, record, path)
                    if value is not _MISSING:
                        _coerce(value, column); present = True
                if not present: continue
            except IngestError: continue
            if path.startswith("$.") and _norm(name) not in {"messageid", "taskid", "bizcode", "resourceid", "sourceendpoint", "runcount", "targetapp", "recordkey"}:
                score -= .03
            candidates.append((score, path))
        candidates.sort(key=lambda x: (-x[0], x[1]))
        if not candidates:
            output.append({"column": name, "path": "", "confidence": 0,
                           "reason": "必填，需手动映射" if _required(column) else "未找到兼容字段，可使用数据库默认值"})
        elif len(candidates) > 1 and abs(candidates[0][0] - candidates[1][0]) < .05:
            output.append({"column": name, "path": "", "confidence": 0,
                           "reason": "存在多个同等候选，需手动选择：" + " / ".join(p for _, p in candidates[:3])})
        else:
            score, path = candidates[0]
            output.append({"column": name, "path": path, "confidence": round(score, 2),
                           "reason": "同名/格式匹配" if score >= .9 else "常用别名匹配，请确认含义"})
    return output


def _prepare_rows(message: dict, profile: dict, columns: list[dict], limit: int | None = None) -> list[dict]:
    _identifier(profile.get("table", ""))
    if profile.get("table") == INBOX_TABLE: raise IngestError("不能将工具暂存表选为业务目标表")
    definitions = {_column_name(c): c for c in columns}
    mapping = profile.get("columns", [])
    if not isinstance(mapping, list): raise IngestError("映射配置必须是字段列表")
    names = []
    for item in mapping:
        if not isinstance(item, dict): raise IngestError("字段映射配置无效")
        name = item.get("column", "")
        _identifier(name)
        if name not in definitions: raise IngestError("映射字段不在目标表中：" + name)
        if name in names: raise IngestError("目标字段重复映射：" + name)
        names.append(name)
        if item.get("path"):
            _tokens(item["path"])
            if _generated(definitions[name]): raise IngestError("自动生成字段不应手动写入：" + name)
    active = [m for m in mapping if m.get("path")]
    if not active: raise IngestError("至少需要映射一个字段")
    mapped = {m["column"] for m in active}
    missing = [n for n, c in definitions.items() if _required(c) and n not in mapped]
    if missing: raise IngestError("必填字段尚未映射：" + "、".join(missing))
    records = _records(message, profile.get("record_path", "$"))
    if limit is not None: records = records[:limit]
    rows = []
    for record in records:
        row = {}
        for item in active:
            value = _coerce(_value(message, record, item["path"]), definitions[item["column"]])
            if value is not _MISSING: row[item["column"]] = value
        if not row: raise IngestError("当前记录没有可写入字段")
        rows.append(row)
    return rows


def preview_rows(message: dict, profile: dict, columns: list[dict], limit: int = 20) -> list[dict]:
    if not 1 <= int(limit) <= 500: raise IngestError("预览条数须为1到500")
    return _prepare_rows(message, profile, columns, int(limit))


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *_args, **_kwargs):
        raise IngestError("管理接口返回重定向，已停止以防凭据转发")


def _rabbit_connection(config: dict):
    try:
        import pika
    except ImportError:
        raise IngestError("缺少pika，请先安装requirements.txt中的依赖") from None
    host = str(config.get("host", "")).strip()
    if not host or any(x in host for x in "/@?#\r\n"):
        raise IngestError("RabbitMQ主机应填写主机名或IP，不含协议或路径")
    try:
        port = int(config.get("port", 5671 if config.get("tls") else 5672))
        if not 1 <= port <= 65535: raise ValueError()
        options = pika.SSLOptions(ssl.create_default_context(), host) if config.get("tls") else None
        parameters = pika.ConnectionParameters(
            host=host, port=port, virtual_host=str(config.get("virtualHost", "/")),
            credentials=pika.PlainCredentials(str(config.get("username", "")), str(config.get("password", ""))),
            heartbeat=120, socket_timeout=8, stack_timeout=15,
            blocked_connection_timeout=20, connection_attempts=1,
            ssl_options=options,
        )
        return pika.BlockingConnection(parameters)
    except (ValueError, TypeError):
        raise IngestError("RabbitMQ端口无效") from None
    except Exception:
        raise IngestError("RabbitMQ连接失败，请检查地址、认证和虚拟主机权限") from None


class RabbitClient:
    def __init__(self, config: dict):
        self.config = dict(config)
        self._connection = None

    def test(self) -> None:
        self.close()
        self._connection = _rabbit_connection(self.config)
        self.close()

    def queues(self) -> list[dict]:
        c = self.config
        host = str(c.get("host", "")).strip()
        if not host or any(x in host for x in "/@?#\r\n"):
            raise IngestError("RabbitMQ主机应填写主机名或IP，不含协议或路径")
        try:
            port = int(c.get("managementPort", 15671 if c.get("managementTls") else 15672))
            if not 1 <= port <= 65535: raise ValueError()
        except (ValueError, TypeError): raise IngestError("管理端口无效") from None
        authority = "[" + host + "]" if ":" in host and not host.startswith("[") else host
        url = ("https" if c.get("managementTls") else "http") + "://" + authority + ":" + str(port)
        url += "/api/queues/" + urllib.parse.quote(str(c.get("virtualHost", "/")), safe="")
        auth = base64.b64encode((str(c.get("username", "")) + ":" + str(c.get("password", ""))).encode()).decode()
        req = urllib.request.Request(url, headers={"Authorization": "Basic " + auth, "Accept": "application/json"})
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect())
        try:
            with opener.open(req, timeout=10) as response:
                raw = response.read(MAX_HTTP_BYTES + 1)
            if len(raw) > MAX_HTTP_BYTES: raise IngestError("管理接口响应超过8MiB上限")
            rows = json.loads(raw.decode("utf-8"))
            if not isinstance(rows, list): raise IngestError("管理接口返回的队列列表无效")
            output = []
            for row in rows:
                if not isinstance(row, dict) or not isinstance(row.get("name"), str):
                    raise IngestError("管理接口返回的队列记录无效")
                item = {"name": row["name"], "vhost": row.get("vhost", ""),
                        "state": row.get("state", ""), "type": row.get("type", "")}
                for source, dest in [("messages", "messages"), ("messages_ready", "ready"),
                                     ("messages_unacknowledged", "unacknowledged"),
                                     ("consumers", "consumers"), ("message_bytes", "bytes")]:
                    value = row.get(source)
                    if value is None and source != "message_bytes":
                        raise IngestError("管理接口未提供完整的队列统计，请检查RabbitMQ统计配置")
                    if value is not None and (not isinstance(value, int) or isinstance(value, bool) or value < 0):
                        raise IngestError("管理接口返回的计数无效")
                    item[dest] = value
                output.append(item)
            return output
        except IngestError: raise
        except urllib.error.HTTPError as exc:
            if exc.code in (401, 403): raise IngestError("RabbitMQ管理接口认证或权限不足") from None
            raise IngestError("RabbitMQ管理接口请求失败") from None
        except Exception: raise IngestError("RabbitMQ管理接口不可用，请检查管理端口和TLS设置") from None

    def sample(self, queue: str) -> dict | None:
        """Explicit sample action: get one message, then put it back; order can change."""
        _check_queue(queue)
        connection = _rabbit_connection(self.config)
        channel = None
        method = None
        try:
            channel = connection.channel()
            method, properties, body = channel.basic_get(queue=queue, auto_ack=False)
            if method is None: return None
            return parse_message(body)
        except IngestError: raise
        except Exception: raise IngestError("读取样本失败，请检查队列与读取权限") from None
        finally:
            if method is not None and channel is not None:
                try: channel.basic_nack(delivery_tag=method.delivery_tag, requeue=True)
                except Exception: pass  # Closing the unacked connection also requeues.
            try: connection.close()
            except Exception: pass

    def close(self):
        connection, self._connection = self._connection, None
        if connection is not None:
            try: connection.close()
            except Exception: pass


def _check_queue(queue):
    if not isinstance(queue, str) or not queue or len(queue.encode("utf-8")) > 255 or any(ord(c) < 32 or ord(c) == 127 for c in queue):
        raise IngestError("队列名称无效")


class MySqlStore:
    def __init__(self, config: dict):
        self.config = dict(config)
        self._conn = None

    def _connection(self):
        if self._conn is not None: return self._conn
        try: import pymysql
        except ImportError: raise IngestError("缺少PyMySQL，请先安装requirements.txt中的依赖") from None
        c = self.config
        try:
            port = int(c.get("port", 3306))
            if not 1 <= port <= 65535: raise ValueError()
            options = {}
            if c.get("tls"):
                options["ssl"] = ssl.create_default_context(cafile=c.get("ca_file") or None)
            self._conn = pymysql.connect(
                host=str(c.get("host", "127.0.0.1")), port=port,
                user=str(c.get("user", c.get("username", ""))), password=str(c.get("password", "")),
                database=str(c.get("database", "")), charset="utf8mb4", autocommit=False,
                connect_timeout=8, read_timeout=30, write_timeout=30,
                sql_mode="STRICT_ALL_TABLES,NO_ENGINE_SUBSTITUTION",
                init_command="SET time_zone = '+00:00'",
                cursorclass=pymysql.cursors.DictCursor, **options,
            )
            return self._conn
        except (TypeError, ValueError): raise IngestError("MySQL端口无效") from None
        except Exception as exc: raise _safe_driver_error(exc, "数据库连接") from None

    def _query(self, sql: str, params=()) -> list[dict]:
        with self._connection().cursor() as cursor:
            cursor.execute(sql, params)
            return cursor.fetchall()

    def test(self) -> None:
        try:
            self._query("SELECT 1 AS ok")
            self._connection().rollback()
        except IngestError: raise
        except Exception as exc: raise _safe_driver_error(exc, "数据库测试") from None

    def tables(self) -> list[str]:
        try:
            rows = self._query("SELECT TABLE_NAME AS name FROM information_schema.TABLES "
                               "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME")
            self._connection().rollback()
            return [r["name"] for r in rows if r["name"] != INBOX_TABLE and _IDENTIFIER.fullmatch(r["name"])]
        except IngestError: raise
        except Exception as exc: raise _safe_driver_error(exc, "读取数据表") from None

    def _schema(self, table: str) -> tuple[list[dict], list[list[str]]]:
        _identifier(table)
        if table == INBOX_TABLE: raise IngestError("不能将工具暂存表选为业务目标表")
        info = self._query("SELECT ENGINE AS engine FROM information_schema.TABLES "
                           "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=%s AND TABLE_TYPE='BASE TABLE'", (table,))
        if not info: raise IngestError("目标表不存在")
        if str(info[0]["engine"]).lower() != "innodb":
            raise IngestError("目标表必须使用InnoDB，才能保证业务写入与确认记录的事务一致性")
        rows = self._query("SELECT COLUMN_NAME AS name,COLUMN_TYPE AS type,IS_NULLABLE AS nullable,"
                           "COLUMN_DEFAULT AS `default`,EXTRA AS extra,COLUMN_KEY AS column_key "
                           "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=%s "
                           "ORDER BY ORDINAL_POSITION", (table,))
        columns = []
        for row in rows:
            extra = str(row.get("extra", "")).lower()
            # DEFAULT_GENERATED is not a generated column and can still be mapped.
            generated = "virtual generated" in extra or "stored generated" in extra
            columns.append({"name": row["name"], "type": row["type"],
                            "nullable": row["nullable"] == "YES", "default": row["default"],
                            "generated": generated or "auto_increment" in extra,
                            "auto_increment": "auto_increment" in extra,
                            "primary": row["column_key"] == "PRI"})
        indexes = self._query("SELECT INDEX_NAME AS index_name,COLUMN_NAME AS column_name,"
                              "SEQ_IN_INDEX AS seq FROM information_schema.STATISTICS "
                              "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=%s AND NON_UNIQUE=0 "
                              "ORDER BY INDEX_NAME,SEQ_IN_INDEX", (table,))
        groups: dict[str, list[str]] = {}
        for index in indexes:
            if index["column_name"]: groups.setdefault(index["index_name"], []).append(index["column_name"])
        return columns, list(groups.values())

    def columns(self, table: str) -> list[dict]:
        try:
            result, _ = self._schema(table)
            self._connection().rollback()
            return result
        except IngestError: raise
        except Exception as exc: raise _safe_driver_error(exc, "读取字段") from None

    def initialize(self) -> None:
        sql = """CREATE TABLE IF NOT EXISTS `_ingest_inbox` (
            message_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
            payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
            queue_name VARCHAR(255) NOT NULL, status VARCHAR(16) NOT NULL,
            row_count BIGINT NOT NULL DEFAULT 0, target_table VARCHAR(64) NOT NULL DEFAULT '',
            body LONGBLOB NOT NULL, error VARCHAR(1000) NOT NULL DEFAULT '',
            created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL,
            KEY idx_status_updated (status, updated_at), KEY idx_queue (queue_name)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"""
        try:
            with self._connection().cursor() as cursor: cursor.execute(sql)
            self._connection().commit()
            info = self._query("SELECT ENGINE AS engine FROM information_schema.TABLES "
                               "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=%s", (INBOX_TABLE,))
            self._connection().rollback()
            if not info or str(info[0]["engine"]).lower() != "innodb":
                raise IngestError("已存在的暂存表不是InnoDB，请检查表结构")
        except IngestError: raise
        except Exception as exc:
            self._rollback()
            raise _safe_driver_error(exc, "初始化暂存表") from None

    @staticmethod
    def _identity(message: dict, raw: bytes) -> tuple[str, str]:
        mid = message.get("messageId")
        if not isinstance(mid, str) or not 1 <= len(mid) <= 255 or any(not 33 <= ord(c) <= 126 for c in mid):
            raise IngestError("消息缺少有效messageId，不能保证幂等入库")
        # Whitespace/key order changes do not turn an identical message into a conflict.
        return mid, hashlib.sha256(_encoded(message)).hexdigest()

    def _rollback(self):
        if self._conn is not None:
            try: self._conn.rollback()
            except Exception: pass

    def _persist_failure(self, raw: bytes, queue_name: str, error: str, message: dict | None = None):
        """Best effort durable diagnostics; never overwrite a previously committed import."""
        if not isinstance(raw, bytes) or len(raw) > MAX_MESSAGE_BYTES: return
        try:
            mid, digest = self._identity(message, raw) if isinstance(message, dict) else (None, None)
        except IngestError: mid, digest = None, None
        if mid is None:
            digest = hashlib.sha256(raw).hexdigest()
            mid = "invalid:" + digest
        now = int(time.time())
        try:
            conn = self._connection(); conn.begin()
            with conn.cursor() as cursor:
                cursor.execute("SELECT payload_hash,status FROM `_ingest_inbox` WHERE message_id=%s FOR UPDATE", (mid,))
                existing = cursor.fetchone()
                if existing and existing["payload_hash"] != digest:
                    conn.rollback(); return
                if existing and existing["status"] == "imported":
                    conn.rollback(); return
                if existing:
                    cursor.execute("UPDATE `_ingest_inbox` SET status='failed',error=%s,updated_at=%s WHERE message_id=%s",
                                   (error[:1000], now, mid))
                else:
                    cursor.execute("INSERT INTO `_ingest_inbox` (message_id,payload_hash,queue_name,status,body,error,created_at,updated_at) "
                                   "VALUES (%s,%s,%s,'failed',%s,%s,%s,%s)", (mid, digest, queue_name, raw, error[:1000], now, now))
            conn.commit()
        except Exception:
            self._rollback()

    def record_failure(self, raw_body: bytes, queue_name: str, error: str, message: dict | None = None):
        if message is None:
            try: message = parse_message(raw_body)
            except IngestError: pass
        self._persist_failure(raw_body, queue_name, error, message)

    def import_message(self, message: dict, profile: dict, raw_body: bytes | None = None,
                       queue_name: str | None = None) -> dict:
        if not isinstance(message, dict): raise IngestError("消息信封必须是JSON对象")
        raw = raw_body if raw_body is not None else _encoded(message)
        if not isinstance(raw, bytes) or len(raw) > MAX_MESSAGE_BYTES: raise IngestError("完整消息超过64MiB上限")
        queue = queue_name or str(profile.get("queue", ""))
        _check_queue(queue)
        try:
            mid, digest = self._identity(message, raw)
            table = str(profile.get("table", "")); _identifier(table)
            mode = profile.get("write_mode", "insert")
            if mode not in ("insert", "upsert"): raise IngestError("写入模式只支持insert或upsert")
            conn = self._connection(); conn.begin()
            with conn.cursor() as cursor:
                cursor.execute("SELECT payload_hash,status,row_count,target_table FROM `_ingest_inbox` "
                               "WHERE message_id=%s FOR UPDATE", (mid,))
                existing = cursor.fetchone()
                if existing:
                    if existing["payload_hash"] != digest: raise PayloadConflict("相同messageId的正文发生变化，已拒绝覆盖")
                    if existing["status"] == "imported":
                        if existing.get("target_table") != table:
                            raise PayloadConflict("消息已写入另一目标表，不能按重复消息确认；请检查目标表映射")
                        conn.rollback()
                        return {"status": "duplicate", "rows": 0}
                now = int(time.time())
                if not existing:
                    cursor.execute("INSERT INTO `_ingest_inbox` (message_id,payload_hash,queue_name,status,body,created_at,updated_at) "
                                   "VALUES (%s,%s,%s,'pending',%s,%s,%s)", (mid, digest, queue, raw, now, now))
                columns, unique_indexes = self._schema(table)
                rows = _prepare_rows(message, profile, columns)
                mapped = {m["column"] for m in profile.get("columns", []) if m.get("path")}
                if mode == "upsert" and not any(set(index).issubset(mapped) for index in unique_indexes):
                    raise IngestError("upsert模式须映射完整的主键或唯一索引字段")
                for row in rows:
                    names = list(row)
                    if mode == "upsert" and not any(set(index).issubset(row) and all(row[k] is not None for k in index) for index in unique_indexes):
                        raise IngestError("当前记录没有完整且非空的唯一键，不能执行upsert")
                    sql = "INSERT INTO " + _identifier(table) + " (" + ",".join(_identifier(n) for n in names) + ") VALUES (" + ",".join(["%s"] * len(names)) + ")"
                    if mode == "upsert":
                        sql += " ON DUPLICATE KEY UPDATE " + ",".join(_identifier(n) + "=VALUES(" + _identifier(n) + ")" for n in names)
                    cursor.execute(sql, tuple(row[name] for name in names))
                cursor.execute("UPDATE `_ingest_inbox` SET status='imported',row_count=%s,target_table=%s,error='',updated_at=%s "
                               "WHERE message_id=%s", (len(rows), table, int(time.time()), mid))
            conn.commit()
            return {"status": "imported", "rows": len(rows)}
        except PayloadConflict:
            self._rollback()
            raise
        except Exception as exc:
            self._rollback()
            safe = exc if isinstance(exc, IngestError) else _safe_driver_error(exc, "事务入库")
            self._persist_failure(raw, queue, str(safe), message)
            raise safe from None

    def list_messages(self, status: str = "", q: str = "", limit: int = 100, offset: int = 0) -> list[dict]:
        if status not in ("", "pending", "failed", "imported"): raise IngestError("暂存状态无效")
        if not 1 <= int(limit) <= 500 or not 0 <= int(offset) <= 10_000_000: raise IngestError("分页参数无效")
        if len(q) > 255: raise IngestError("搜索条件过长")
        clauses = []; params: list[Any] = []
        if status: clauses.append("status=%s"); params.append(status)
        if q:
            clauses.append("(message_id LIKE %s OR queue_name LIKE %s OR target_table LIKE %s)")
            params.extend(["%" + q + "%"] * 3)
        where = " WHERE " + " AND ".join(clauses) if clauses else ""
        try:
            rows = self._query("SELECT message_id,queue_name,status,row_count,target_table,error,created_at,updated_at "
                               "FROM `_ingest_inbox`" + where + " ORDER BY updated_at DESC,message_id LIMIT %s OFFSET %s",
                               tuple(params + [int(limit), int(offset)]))
            self._connection().rollback()
            return rows
        except IngestError: raise
        except Exception as exc: raise _safe_driver_error(exc, "读取暂存记录") from None

    def get_message(self, message_id: str) -> dict:
        try:
            rows = self._query("SELECT body FROM `_ingest_inbox` WHERE message_id=%s", (message_id,))
            self._connection().rollback()
            if not rows: raise IngestError("暂存消息不存在")
            return parse_message(bytes(rows[0]["body"]))
        except IngestError: raise
        except Exception as exc: raise _safe_driver_error(exc, "读取暂存正文") from None

    def retry(self, message_id: str, profile: dict) -> dict:
        try:
            rows = self._query("SELECT body,queue_name FROM `_ingest_inbox` WHERE message_id=%s", (message_id,))
            self._connection().rollback()
            if not rows: raise IngestError("暂存消息不存在")
            row = rows[0]; raw = bytes(row["body"])
            return self.import_message(parse_message(raw), profile, raw_body=raw, queue_name=row["queue_name"])
        except IngestError: raise
        except Exception as exc: raise _safe_driver_error(exc, "重试暂存消息") from None

    def close(self):
        conn, self._conn = self._conn, None
        if conn is not None:
            try: conn.close()
            except Exception: pass


class IngestWorker:
    """Single worker, one unacked message at a time; failure requeues once and stops."""
    def __init__(self, rabbit_config: dict, mysql_config: dict, profiles: list[dict] | dict,
                 on_event: Callable[[dict], None]):
        self.rabbit_config, self.mysql_config = dict(rabbit_config), dict(mysql_config)
        values = list(profiles.values()) if isinstance(profiles, dict) else list(profiles)
        self.profiles: dict[str, dict] = {}
        for profile in values:
            queue = profile.get("queue", ""); _check_queue(queue)
            if queue in self.profiles: raise IngestError("同一个队列只能启用一份映射配置")
            self.profiles[queue] = json.loads(json.dumps(profile, ensure_ascii=False))
        if not self.profiles: raise IngestError("请先选择至少一个队列映射")
        self.on_event = on_event
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self.stats = {"imported": 0, "duplicates": 0, "rows": 0, "failed": 0}

    def _emit(self, event):
        try: self.on_event(event)
        except Exception: pass  # A disappearing window must not corrupt delivery state.

    def start(self):
        if self.is_alive(): raise IngestError("入库线程已经运行")
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, name="mq-ingest-worker", daemon=True)
        self._thread.start()

    def stop(self): self._stop.set()

    def is_alive(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def _run(self):
        connection = None
        store = MySqlStore(self.mysql_config)
        try:
            # Verify the inbox exists without creating it. No queues are declared.
            store.list_messages(limit=1)
            connection = _rabbit_connection(self.rabbit_config)
            channel = connection.channel(); channel.basic_qos(prefetch_count=1)
            self._emit({"kind": "log", "message": "入库已启动：每条消息事务提交后再确认；遇到失败回队并停止"})
            while not self._stop.is_set():
                got_message = False
                for queue, profile in self.profiles.items():
                    if self._stop.is_set(): break
                    method, properties, body = channel.basic_get(queue=queue, auto_ack=False)
                    if method is None: continue
                    got_message = True
                    message = None
                    try:
                        message = parse_message(body)
                        result = store.import_message(message, profile, raw_body=body, queue_name=queue)
                        # import_message only returns after the MySQL transaction commit.
                        channel.basic_ack(delivery_tag=method.delivery_tag)
                        self.stats["duplicates" if result["status"] == "duplicate" else "imported"] += 1
                        self.stats["rows"] += int(result.get("rows", 0))
                        self._emit({"kind": "stats", **self.stats})
                    except Exception as exc:
                        safe = str(exc) if isinstance(exc, IngestError) else "消息处理或确认失败，请检查连接；重投由messageId避免重复入库"
                        store.record_failure(body, queue, safe, message=message)
                        self.stats["failed"] += 1
                        try: channel.basic_nack(delivery_tag=method.delivery_tag, requeue=True)
                        except Exception: pass  # Unacked messages requeue when this connection closes.
                        self._emit({"kind": "stats", **self.stats})
                        self._emit({"kind": "log", "message": safe + "；当前消息已请求回队，入库已停止"})
                        self._stop.set()
                        break
                if not self._stop.is_set():
                    connection.process_data_events(time_limit=.05 if got_message else .25)
                    if not got_message: self._stop.wait(.25)
        except Exception as exc:
            safe = str(exc) if isinstance(exc, IngestError) else "入库连接失败，未确认的消息会保留在队列"
            self._emit({"kind": "log", "message": safe})
        finally:
            store.close()
            if connection is not None:
                try: connection.close()
                except Exception: pass
            self._emit({"kind": "stopped", **self.stats})
