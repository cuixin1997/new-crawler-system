"""Transactional XHS ingestion. Importing this module never opens a connection."""
from __future__ import annotations

import concurrent.futures
import datetime as dt
import hashlib
import json
import re
import ssl
import threading
import time
from typing import Callable

try:
    from . import core
    from .xhs_parser import build_xhs_plan, normalize_xhs_config
except ImportError:
    import core
    from xhs_parser import build_xhs_plan, normalize_xhs_config

IngestError = core.IngestError
PayloadConflict = core.PayloadConflict
INBOX = "_xhs_ingest_inbox"
STATE = "_xhs_ingest_state"
KEYS = {
    "xhs_user": ("user_id",), "xhs_note": ("note_id",),
    "xhs_note_detail": ("note_id",), "xhs_note_comment": ("comment_id",),
    "xhs_note_sub_comment": ("sub_comment_id",), "xhs_user_detail": ("user_id",),
    "xhs_note_source": ("note_id", "task_id"),
}
NOTE_MUTABLE = frozenset({
    "liked_count", "collected_count", "comment_count", "shared_count", "nice_count",
    "view_count", "liked", "niced", "collected", "collect_time",
})
TRANSIENT_CODES = frozenset({1205, 1213, 2002, 2003, 2006, 2013})


class TransientIngestError(IngestError):
    """The entire transaction may be retried using the same message identity."""


def _safe_error(error: Exception) -> str:
    return str(error) if isinstance(error, IngestError) else "入库失败，请检查连接、表结构和数据类型"


def _classified(error: Exception, operation: str) -> IngestError:
    if isinstance(error, IngestError):
        return error
    code = error.args[0] if error.args and isinstance(error.args[0], int) else None
    safe = core._safe_driver_error(error, operation)
    return TransientIngestError(str(safe)) if code in TRANSIENT_CODES else safe


def _json(value) -> str:
    return json.dumps(value, ensure_ascii=False, allow_nan=False, sort_keys=True,
                      separators=(",", ":"))


class XhsStore(core.MySqlStore):
    """One connection, owned serially by one worker. Business tables are never created."""

    def __init__(self, mysql_config: dict, xhs_config: dict):
        super().__init__(mysql_config)
        self.options = normalize_xhs_config(xhs_config)
        self.source_id = self.options["source_id"]
        self.cancelled: Callable[[], bool] = lambda: False
        self._schemas: dict = {}

    def _connection(self):
        if self._conn is not None:
            return self._conn
        try:
            import pymysql
        except ImportError:
            raise IngestError("缺少PyMySQL，请先安装requirements.txt中的依赖") from None
        config = self.config
        try:
            port = int(config.get("port", 3306))
            if not 1 <= port <= 65535:
                raise ValueError()
        except (ValueError, TypeError):
            raise IngestError("MySQL端口无效") from None
        try:
            options = {}
            if config.get("tls"):
                options["ssl"] = ssl.create_default_context(cafile=config.get("ca_file") or None)
            # The parser currently accepts only +08:00; this is a fixed literal,
            # not user-supplied SQL. Preserve connect error codes for retry logic.
            self._conn = pymysql.connect(
                host=str(config.get("host", "127.0.0.1")), port=port,
                user=str(config.get("user", config.get("username", ""))),
                password=str(config.get("password", "")), database=str(config.get("database", "")),
                charset="utf8mb4", autocommit=False, connect_timeout=8,
                read_timeout=30, write_timeout=30,
                sql_mode="STRICT_ALL_TABLES,NO_ENGINE_SUBSTITUTION",
                init_command="SET time_zone = '+08:00'",
                cursorclass=pymysql.cursors.DictCursor, **options,
            )
            return self._conn
        except Exception as error:
            raise _classified(error, "数据库连接") from None

    def _business_schemas(self) -> dict:
        result = {}
        for table, natural_key in KEYS.items():
            columns, indexes = self._schema(table)
            if not any(tuple(index) == natural_key for index in indexes):
                raise IngestError(f"{table} 缺少预期业务唯一键，请先核对目标库")
            names = {column["name"] for column in columns}
            required = set(natural_key)
            if table == "xhs_note_source":
                required.update({"task_code", "platform_code", "keyword", "search_category", "demand_category"})
            if not required.issubset(names):
                raise IngestError(f"{table} 的字段与小红书目标模型不兼容")
            result[table] = columns
        return result

    def _metadata(self, tables=None) -> None:
        expected = {
            INBOX: ({"source_id", "message_id", "payload_hash", "profile_hash", "queue_name", "status",
                     "row_count", "table_counts", "body", "error", "created_at", "updated_at"},
                    ("source_id", "message_id")),
            STATE: ({"table_name", "record_key", "event_time", "quality", "field_times"},
                    ("table_name", "record_key")),
        }
        for table, (required, unique) in expected.items():
            if tables is not None and table not in tables:
                continue
            columns, indexes = self._schema(table)
            if not required.issubset({c["name"] for c in columns}) or not any(tuple(i) == unique for i in indexes):
                raise IngestError("小红书工具收据表结构不兼容，请核对初始化版本")
            for column in columns:
                if column["name"] not in required and core._required(column):
                    raise IngestError("小红书工具收据表存在不兼容的必填字段")
            by_name = {c["name"]: c for c in columns}
            for name in ("source_id", "message_id", "payload_hash", "profile_hash", "record_key"):
                if name in by_name:
                    kind = core._base_type(by_name[name])
                    match = re.search(r"\((\d+)\)", by_name[name]["type"])
                    minimum = 255 if name == "message_id" else 64
                    if kind not in ("char", "varchar") or not match or int(match[1]) < minimum:
                        raise IngestError("小红书工具收据标识字段容量不兼容")
            if "body" in by_name and core._base_type(by_name["body"]) != "longblob":
                raise IngestError("小红书消息收据正文须使用LONGBLOB")

    def prepare_start(self, initialize_missing=False) -> dict:
        """Check readiness without consuming; create missing tool tables only on request."""
        self._schemas = {}
        try:
            schemas = self._business_schemas()
            rows = self._query(
                "SELECT TABLE_NAME AS name FROM information_schema.TABLES "
                "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN (%s,%s)", (INBOX, STATE))
            present = {row["name"] for row in rows}
            self._metadata(present)
            missing = [table for table in (INBOX, STATE) if table not in present]
            self._connection().rollback()
            if missing and initialize_missing:
                # initialize() validates business tables before its dedicated DDL
                # and preflights all metadata afterwards. No business DDL occurs.
                self.initialize()
                return {"ok": True, "needs_initialization": False,
                        "initialized_tables": missing, "missing_tables": [],
                        "tables": list(KEYS), "warnings": []}
            if not missing:
                self._schemas = schemas
            return {"ok": True, "needs_initialization": bool(missing),
                    "missing_tables": missing, "tables": list(KEYS), "warnings": []}
        except Exception as error:
            self._rollback()
            raise _classified(error, "准备小红书入库") from None

    def preflight(self) -> dict:
        """Read-only preflight, completed before any message is fetched."""
        try:
            schemas = self._business_schemas()
            self._metadata()
            self._connection().rollback()
            self._schemas = schemas
            return {"ok": True, "tables": list(KEYS), "warnings": []}
        except Exception as error:
            self._rollback()
            raise _classified(error, "小红书入库预检") from None

    def initialize(self) -> None:
        """Explicit action: create only dedicated tool metadata, never business tables."""
        try:
            self._business_schemas()
            connection = self._connection()
            connection.rollback()
            with connection.cursor() as cursor:
                cursor.execute("""CREATE TABLE IF NOT EXISTS `_xhs_ingest_inbox` (
                    source_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    message_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    profile_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    queue_name VARCHAR(255) NOT NULL, status VARCHAR(16) NOT NULL,
                    row_count BIGINT NOT NULL DEFAULT 0, table_counts TEXT NOT NULL,
                    body LONGBLOB NOT NULL, error VARCHAR(1000) NOT NULL DEFAULT '',
                    created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL,
                    PRIMARY KEY(source_id,message_id), KEY idx_status_time(status,updated_at),
                    KEY idx_queue(queue_name)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""")
                cursor.execute("""CREATE TABLE IF NOT EXISTS `_xhs_ingest_state` (
                    table_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    record_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    event_time BIGINT NOT NULL, quality INT NOT NULL, field_times LONGTEXT NOT NULL,
                    PRIMARY KEY(table_name,record_key)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""")
            connection.commit()
            self.preflight()
        except Exception as error:
            self._rollback()
            raise _classified(error, "初始化小红书工具表") from None

    def _row(self, table: str, row: dict) -> dict:
        columns = self._schemas[table]
        definitions = {c["name"]: c for c in columns}
        prepared = {}
        for name, value in row.items():
            if name not in definitions or core._generated(definitions[name]):
                raise IngestError(f"{table} 的解析字段与目标表不兼容")
            converted = core._coerce(value, definitions[name])
            limits = {"tinytext": 255, "text": 65535, "mediumtext": 16777215}
            limit = limits.get(core._base_type(definitions[name]))
            if limit and converted is not None and len(str(converted).encode("utf-8")) > limit:
                raise IngestError(f"{table}.{name} 超过目标文本容量")
            prepared[name] = converted
        for column in columns:
            if core._required(column) and column["name"] not in prepared:
                raise IngestError(f"{table}.{column['name']} 缺少必填值")
        return prepared

    def _legacy_time(self, row: dict) -> int:
        value = row.get("collect_time")
        if isinstance(value, str):
            try:
                value = dt.datetime.fromisoformat(value)
            except ValueError:
                return 0
        if not isinstance(value, dt.datetime):
            return 0
        zone = self.options["timezone"]
        offset = (int(zone[1:3]) * 60 + int(zone[4:6])) * (1 if zone[0] == "+" else -1)
        return int(value.replace(tzinfo=dt.timezone(dt.timedelta(minutes=offset))).timestamp())

    def _upsert(self, cursor, table: str, row: dict, event_time: int, quality: int) -> bool:
        key = KEYS[table]
        values = tuple(row[k] for k in key)
        if any(value is None or value == "" for value in values):
            raise IngestError(f"{table} 缺少有效业务唯一键")
        where = " AND ".join(core._identifier(k) + "=%s" for k in key)
        cursor.execute("SELECT * FROM " + core._identifier(table) + " WHERE " + where + " FOR UPDATE", values)
        existing = cursor.fetchone()
        incoming_record_key = hashlib.sha256(_json(list(values)).encode("utf-8")).hexdigest()
        # MySQL may match an equivalent-casing opaque ID. Keep the stored ID as
        # the authority; lowercasing external IDs would change their semantics.
        stored_values = tuple(existing[k] for k in key) if existing else values
        record_key = hashlib.sha256(_json(list(stored_values)).encode("utf-8")).hexdigest()
        histories = {}
        for state_key in sorted({record_key, incoming_record_key}):
            cursor.execute("SELECT event_time,quality,field_times FROM `_xhs_ingest_state` "
                           "WHERE table_name=%s AND record_key=%s FOR UPDATE", (table, state_key))
            history = cursor.fetchone()
            if history:
                histories[state_key] = history
        state = histories.get(record_key)
        if table == "xhs_note_source" and existing:
            for field in ("task_code", "platform_code", "keyword", "search_category"):
                if existing.get(field) not in (None, "") and existing.get(field) != row.get(field):
                    raise PayloadConflict("笔记来源唯一键对应另一任务编码、关键词或业务，已拒绝覆盖旧关系")
        try:
            field_times = {}
            history_times, history_qualities = [], []
            for history in histories.values():
                times = json.loads(history["field_times"])
                if not isinstance(times, dict):
                    raise ValueError()
                for name, value in times.items():
                    name, value = str(name), int(value)
                    field_times[name] = max(field_times.get(name, value), value)
                history_times.append(int(history["event_time"]))
                history_qualities.append(int(history["quality"]))
        except (ValueError, TypeError):
            raise IngestError("小红书入库版本记录损坏，请先核对工具表") from None
        legacy_time = self._legacy_time(existing or {})
        known_history_time = max(history_times, default=legacy_time)
        baseline = max(known_history_time, legacy_time)
        previous_quality = max([2 if existing and existing.get("detail_fetched") else 0,
                                *history_qualities])
        if existing:
            for name, value in existing.items():
                if name in key or name in ("id", "create_time", "update_time") or value is None or value == "":
                    continue
                # A known value without a field timestamp is not a missing value.
                # Seed it even for already-created sparse state rows. 0/False are
                # meaningful and must not be mistaken for absent fields.
                field_times.setdefault(name, baseline)
                if legacy_time > known_history_time:
                    # Older code may have written through another casing's state
                    # key, or an external writer advanced the persisted row. That
                    # unseen history cannot be reconstructed from hash-only keys;
                    # conservatively protect its existing values at the row clock.
                    field_times[name] = max(field_times[name], legacy_time)
        accepted = {}
        for name, value in row.items():
            if name in key:
                continue
            # A delayed complete detail may fill/replace an earlier preview, while
            # its older counters must not replace counters from a newer list page.
            upgrade = (table == "xhs_note" and quality >= 2 > previous_quality
                       and name not in NOTE_MUTABLE)
            threshold = field_times.get(name, 0)
            if not upgrade and event_time < threshold:
                continue
            if table == "xhs_note" and quality < 2 <= previous_quality and name not in NOTE_MUTABLE:
                continue
            accepted[name] = value
            field_times[name] = event_time
        changed = False
        if not existing:
            names = list(row)
            cursor.execute("INSERT INTO " + core._identifier(table) + " (" +
                           ",".join(core._identifier(n) for n in names) + ") VALUES (" +
                           ",".join(["%s"] * len(names)) + ")", tuple(row[n] for n in names))
            changed = True
            field_times.update({n: event_time for n in row if n not in key})
        else:
            changes = {n: v for n, v in accepted.items() if existing.get(n) != v}
            if changes:
                names = list(changes)
                cursor.execute("UPDATE " + core._identifier(table) + " SET " +
                               ",".join(core._identifier(n) + "=%s" for n in names) + " WHERE " + where,
                               tuple(changes[n] for n in names) + values)
                changed = True
        args = (max(baseline, event_time), max(previous_quality, quality), _json(field_times), table, record_key)
        if state:
            cursor.execute("UPDATE `_xhs_ingest_state` SET event_time=%s,quality=%s,field_times=%s "
                           "WHERE table_name=%s AND record_key=%s", args)
        else:
            cursor.execute("INSERT INTO `_xhs_ingest_state` (event_time,quality,field_times,table_name,record_key) "
                           "VALUES (%s,%s,%s,%s,%s)", args)
        if incoming_record_key != record_key and incoming_record_key in histories:
            # Merge the encountered legacy alias in the same transaction as its
            # canonical state. Dormant aliases are protected by the row-clock
            # fallback above and can be merged when they are encountered later.
            cursor.execute("DELETE FROM `_xhs_ingest_state` WHERE table_name=%s AND record_key=%s",
                           (table, incoming_record_key))
        return changed

    def import_message(self, message: dict, queue_name: str = "", raw_body: bytes | None = None) -> dict:
        raw = raw_body if raw_body is not None else core._encoded(message)
        if not isinstance(raw, bytes) or len(raw) > core.MAX_MESSAGE_BYTES:
            raise IngestError("完整消息超过64MiB上限或消息类型无效")
        commit_attempted = False
        operation_phase = "message"
        try:
            mid, digest = self._identity(message, raw)
            plan = build_xhs_plan(message, self.options)
            if not self._schemas:
                operation_phase = "preflight"
                self.preflight()
            operation_phase = "database"
            connection = self._connection()
            connection.begin()
            deadline = time.monotonic() + 120
            with connection.cursor() as cursor:
                cursor.execute("SELECT payload_hash,profile_hash,status,row_count,table_counts FROM `_xhs_ingest_inbox` "
                               "WHERE source_id=%s AND message_id=%s FOR UPDATE", (self.source_id, mid))
                existing = cursor.fetchone()
                if existing:
                    if existing["payload_hash"] != digest:
                        raise PayloadConflict("相同消息ID的正文发生变化，已拒绝覆盖")
                    if existing["status"] == "imported":
                        if existing["profile_hash"] != plan["profile_hash"]:
                            raise PayloadConflict("消息已按其他解析规则入库，请先核对映射版本并安排显式回放")
                        connection.rollback()
                        return {"status": "duplicate", "rows": 0, "table_counts": {}, "warnings": []}
                now = int(time.time())
                if not existing:
                    cursor.execute("INSERT INTO `_xhs_ingest_inbox` "
                                   "(source_id,message_id,payload_hash,profile_hash,queue_name,status,row_count,table_counts,body,error,created_at,updated_at) "
                                   "VALUES (%s,%s,%s,%s,%s,'pending',0,%s,%s,'',%s,%s)",
                                   (self.source_id, mid, digest, plan["profile_hash"], queue_name, "{}", raw, now, now))
                counts = {}
                for table in KEYS:
                    for source_row in plan["rows"].get(table, []):
                        if self.cancelled() or time.monotonic() > deadline:
                            raise IngestError("当前消息处理已停止或超过120秒预算，事务已回滚")
                        row = self._row(table, source_row)
                        quality = (2 if row.get("detail_fetched") == 1 else 1) if table == "xhs_note" else int(plan["priorities"].get(table, 1))
                        if self._upsert(cursor, table, row, int(plan["event_time"]), quality):
                            counts[table] = counts.get(table, 0) + 1
                if self.cancelled() or time.monotonic() > deadline:
                    raise IngestError("已停止当前消息或超过120秒预算，事务已回滚")
                total = sum(counts.values())
                cursor.execute("UPDATE `_xhs_ingest_inbox` SET status='imported',profile_hash=%s,row_count=%s,"
                               "table_counts=%s,error='',updated_at=%s WHERE source_id=%s AND message_id=%s",
                               (plan["profile_hash"], total, _json(counts), now, self.source_id, mid))
            commit_attempted = True
            connection.commit()
            return {"status": "imported", "rows": total, "table_counts": counts, "warnings": plan.get("warnings", [])}
        except Exception as error:
            self._rollback()
            safe = _classified(error, "小红书事务入库")
            safe.ingest_phase = operation_phase
            safe.ingest_outcome = "unknown" if commit_attempted else "message_retained"
            safe.database_outcome = "unknown" if commit_attempted else "not_written"
            if isinstance(safe, TransientIngestError):
                self.close()
            # This best-effort attempt runs on the DB executor while the owner
            # thread pumps AMQP. The worker must not repeat it synchronously.
            try:
                self.record_failure(raw, queue_name, _safe_error(safe), message)
            except Exception:
                pass
            safe.failure_record_attempted = True
            raise safe from None

    def record_failure(self, raw_body: bytes, queue_name: str, error: str, message: dict | None = None):
        if not isinstance(raw_body, bytes) or len(raw_body) > core.MAX_MESSAGE_BYTES:
            return
        try:
            if message is None:
                message = core.parse_message(raw_body)
            mid, digest = self._identity(message, raw_body)
        except IngestError:
            digest = hashlib.sha256(raw_body).hexdigest()
            mid = "invalid:" + digest
        try:
            connection = self._connection()
            connection.begin()
            now = int(time.time())
            with connection.cursor() as cursor:
                cursor.execute("SELECT payload_hash,status FROM `_xhs_ingest_inbox` "
                               "WHERE source_id=%s AND message_id=%s FOR UPDATE", (self.source_id, mid))
                existing = cursor.fetchone()
                if existing and (existing["status"] == "imported" or existing["payload_hash"] != digest):
                    connection.rollback()
                    return
                if existing:
                    cursor.execute("UPDATE `_xhs_ingest_inbox` SET status='failed',error=%s,updated_at=%s "
                                   "WHERE source_id=%s AND message_id=%s", (error[:1000], now, self.source_id, mid))
                else:
                    cursor.execute("INSERT INTO `_xhs_ingest_inbox` "
                                   "(source_id,message_id,payload_hash,profile_hash,queue_name,status,row_count,table_counts,body,error,created_at,updated_at) "
                                   "VALUES (%s,%s,%s,%s,%s,'failed',0,%s,%s,%s,%s,%s)",
                                   (self.source_id, mid, digest, "", queue_name, "{}", raw_body, error[:1000], now, now))
            connection.commit()
        except Exception:
            self._rollback()

    def list_messages(self, status: str = "", q: str = "", limit: int = 100, offset: int = 0) -> list[dict]:
        if status not in ("", "failed", "imported", "pending"):
            raise IngestError("暂存状态无效")
        clauses, args = ["source_id=%s"], [self.source_id]
        if status:
            clauses.append("status=%s")
            args.append(status)
        if q:
            clauses.append("(message_id LIKE %s OR queue_name LIKE %s)")
            args.extend(["%" + str(q)[:255] + "%"] * 2)
        args.extend([max(1, min(200, int(limit))), max(0, int(offset))])
        try:
            result = self._query("SELECT message_id,queue_name,status,row_count,table_counts,error,created_at,updated_at "
                                 "FROM `_xhs_ingest_inbox` WHERE " + " AND ".join(clauses) +
                                 " ORDER BY updated_at DESC,message_id LIMIT %s OFFSET %s", tuple(args))
            self._connection().rollback()
            return result
        except Exception as error:
            self._rollback()
            raise _classified(error, "读取小红书入库收据") from None

    def get_message(self, message_id: str) -> dict:
        try:
            rows = self._query("SELECT body FROM `_xhs_ingest_inbox` WHERE source_id=%s AND message_id=%s",
                               (self.source_id, message_id))
            self._connection().rollback()
            if not rows:
                raise IngestError("未找到消息收据")
            return core.parse_message(bytes(rows[0]["body"]))
        except Exception as error:
            self._rollback()
            raise _classified(error, "读取消息原文") from None

    def retry(self, message_id: str) -> dict:
        try:
            rows = self._query("SELECT body,queue_name FROM `_xhs_ingest_inbox` WHERE source_id=%s AND message_id=%s",
                               (self.source_id, message_id))
            self._connection().rollback()
            if not rows:
                raise IngestError("未找到消息收据")
            raw = bytes(rows[0]["body"])
            return self.import_message(core.parse_message(raw), queue_name=rows[0]["queue_name"], raw_body=raw)
        except Exception as error:
            self._rollback()
            raise _classified(error, "重试小红书消息") from None


class XhsWorker:
    """AMQP I/O stays on its thread; a serial DB executor keeps heartbeats alive."""

    def __init__(self, rabbit_config: dict, mysql_config: dict, xhs_config: dict,
                 queues: list[str], on_event: Callable[[dict], None]):
        self.rabbit_config, self.mysql_config = dict(rabbit_config), dict(mysql_config)
        self.options = normalize_xhs_config(xhs_config)
        self.queues = list(dict.fromkeys(queues))
        if not self.queues:
            raise IngestError("请先选择需要消费的队列")
        for queue in self.queues:
            core._check_queue(queue)
        self.on_event = on_event
        self._stop = threading.Event()
        self._thread = None
        self.stats = {"imported": 0, "duplicates": 0, "rows": 0, "failed": 0,
                      "failed_attempts": 0, "table_counts": {}}
        self._failed_identities = set()

    def _emit(self, event):
        try:
            self.on_event(event)
        except Exception:
            pass

    def start(self):
        if self.is_alive():
            raise IngestError("小红书入库线程已运行")
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, name="xhs-ingest-worker", daemon=True)
        self._thread.start()

    def stop(self):
        self._stop.set()

    def is_alive(self):
        return self._thread is not None and self._thread.is_alive()

    def _count_failure(self, queue, message_id, body):
        identity = message_id or "invalid:" + hashlib.sha256(body).hexdigest()
        self._failed_identities.add((queue, identity))
        self.stats["failed"] = len(self._failed_identities)
        self.stats["failed_attempts"] += 1

    @staticmethod
    def _finish_failure(executor, store, connection, body, queue, safe, message, import_future, result):
        """Settle in-flight DB work and persist at most once, retaining heartbeats."""
        if result is not None:
            return result, None

        def settle():
            import_error = None
            if import_future is not None:
                try:
                    # This job is queued behind import_future on the same serial
                    # executor. The result is settled before its connection reuse.
                    return import_future.result(), None
                except Exception as error:
                    import_error = error
                    if getattr(error, "failure_record_attempted", False):
                        return None, error
            try:
                store.record_failure(body, queue, safe, message)
            except Exception:
                pass
            return None, import_error

        pending = executor.submit(settle)
        pump_available = True
        while not pending.done():
            if pump_available:
                try:
                    connection.process_data_events(time_limit=.1)
                except Exception:
                    # A dead connection cannot be pumped. Still wait for the
                    # serial DB work to settle before closing/reusing its socket.
                    pump_available = False
            else:
                concurrent.futures.wait((pending,), timeout=.1)
        return pending.result()

    def _run(self):
        connection = None
        store = XhsStore(self.mysql_config, self.options)
        store.cancelled = self._stop.is_set
        executor = concurrent.futures.ThreadPoolExecutor(max_workers=1, thread_name_prefix="xhs-db")
        paused = set()
        connection_failures = 0
        phase = "preflight"
        current_queue = ""
        current_mid = ""
        fetched_any = False
        try:
            for attempt in range(3):
                try:
                    executor.submit(store.preflight).result()
                    break
                except TransientIngestError:
                    if attempt == 2 or self._stop.is_set():
                        raise
                    self._emit({"type": "retrying", "phase": "preflight", "outcome": "not_started",
                                "database_outcome": "not_written", "retryable": True,
                                "error": "数据库连接暂时不可用，正在重试检查", "attempt": attempt + 1})
                    self._stop.wait(2 ** attempt)
            phase = "mq"
            while not self._stop.is_set() and len(paused) < len(self.queues):
                try:
                    connection = core._rabbit_connection(self.rabbit_config)
                    channel = connection.channel()
                    channel.basic_qos(prefetch_count=1)
                    self._emit({"type": "ready", "phase": "mq", **self.stats})
                    while not self._stop.is_set() and len(paused) < len(self.queues):
                        got = False
                        for queue in self.queues:
                            if self._stop.is_set():
                                break
                            if queue in paused:
                                continue
                            current_queue, current_mid = queue, ""
                            phase = "mq"
                            try:
                                method, _properties, body = channel.basic_get(queue=queue, auto_ack=False)
                            except Exception as error:
                                if getattr(error, "reply_code", None) not in (403, 404):
                                    raise
                                paused.add(queue)
                                self._emit({"type": "failed", "queue": queue, "message_id": "",
                                            "phase": "queue", "outcome": "not_started",
                                            "database_outcome": "not_written", "retryable": False,
                                            "error": "队列不存在或账号没有读取权限，已暂停该队列，其他队列继续",
                                            "stats": dict(self.stats)})
                                if len(paused) < len(self.queues):
                                    # Broker channel exceptions close only their
                                    # channel. Recreate it and continue good queues.
                                    channel = connection.channel()
                                    channel.basic_qos(prefetch_count=1)
                                continue
                            if method is None:
                                continue
                            got = True
                            fetched_any = True
                            message = None
                            result = None
                            import_future = None
                            try:
                                phase = "message"
                                message = core.parse_message(body)
                                candidate_mid = message.get("messageId")
                                current_mid = (candidate_mid if isinstance(candidate_mid, str)
                                               and 1 <= len(candidate_mid) <= 255
                                               and all(33 <= ord(char) <= 126 for char in candidate_mid) else "")
                                for attempt in range(3):
                                    phase = "database"
                                    future = import_future = executor.submit(store.import_message, message, queue_name=queue, raw_body=body)
                                    while not future.done():
                                        phase = "mq"
                                        connection.process_data_events(time_limit=.1)
                                        phase = "database"
                                    try:
                                        result = future.result()
                                        break
                                    except TransientIngestError:
                                        if attempt == 2 or self._stop.is_set():
                                            raise
                                        self._emit({"type": "retrying", "queue": queue,
                                                    "message_id": current_mid, "phase": "database",
                                                    "outcome": "unknown", "database_outcome": "unknown",
                                                    "retryable": True, "attempt": attempt + 1,
                                                    "error": "数据库暂时不可用，正在按同一消息ID重试"})
                                        until = time.monotonic() + 2 ** attempt
                                        while time.monotonic() < until and not self._stop.is_set():
                                            phase = "mq"
                                            connection.process_data_events(time_limit=.1)
                                            phase = "database"
                                phase = "mq"
                                channel.basic_ack(delivery_tag=method.delivery_tag)
                                connection_failures = 0
                                status = result["status"]
                                self.stats["duplicates" if status == "duplicate" else "imported"] += 1
                                self.stats["rows"] += int(result.get("rows", 0))
                                for table, count in result.get("table_counts", {}).items():
                                    self.stats["table_counts"][table] = self.stats["table_counts"].get(table, 0) + count
                                self._emit({"type": status, "queue": queue, "message_id": current_mid,
                                            **result, "stats": dict(self.stats)})
                            except Exception as error:
                                safe = ("MQ连接中断，消息确认状态待核对；恢复后可按消息ID去重重试"
                                        if phase == "mq" else _safe_error(error))
                                settled_result, settled_error = self._finish_failure(
                                    executor, store, connection, body, queue, safe, message, import_future, result)
                                if settled_result is not None:
                                    result = settled_result
                                if settled_error is not None and phase != "mq":
                                    error = settled_error
                                failure_phase = getattr(error, "ingest_phase", phase)
                                if isinstance(error, PayloadConflict) or str(error).startswith("小红书解析："):
                                    failure_phase = "message"
                                database_outcome = ("committed" if result is not None else
                                                    getattr(error, "database_outcome", "not_written" if phase == "message" else "unknown"))
                                outcome = ("unknown" if result is not None else
                                           getattr(error, "ingest_outcome", "message_retained" if phase == "message" else "unknown"))
                                self._count_failure(queue, current_mid, body)
                                failure_event = {"type": "failed", "queue": queue, "error": safe,
                                                 "message_id": current_mid, "phase": failure_phase,
                                                 "outcome": outcome, "database_outcome": database_outcome,
                                                 "retryable": phase == "mq" or outcome == "unknown" or isinstance(error, TransientIngestError),
                                                 "stats": dict(self.stats)}
                                try:
                                    channel.basic_nack(delivery_tag=method.delivery_tag, requeue=True)
                                except Exception:
                                    failure_event["outcome"] = "unknown"
                                    failure_event["retryable"] = True
                                    self._emit(failure_event)
                                    raise
                                paused.add(queue)
                                self._emit(failure_event)
                            connection.process_data_events(time_limit=.05)
                        if not got:
                            connection.process_data_events(time_limit=.2)
                            self._stop.wait(.1)
                except Exception as error:
                    connection_failures += 1
                    if connection_failures >= 3 or self._stop.is_set():
                        self._emit({"type": "failed", "phase": "mq", "queue": current_queue,
                                    "message_id": current_mid, "outcome": "unknown" if fetched_any else "not_started",
                                    "database_outcome": "unknown" if fetched_any else "not_written", "retryable": True,
                                    "error": "MQ连接中断或重试次数已用尽，请恢复连接后核对消息收据", "stats": dict(self.stats)})
                        break
                    self._emit({"type": "retrying", "phase": "mq", "outcome": "unknown" if fetched_any else "not_started",
                                "database_outcome": "unknown" if fetched_any else "not_written", "retryable": True,
                                "queue": current_queue, "message_id": current_mid,
                                "error": "MQ连接中断，正在重新连接", "attempt": connection_failures})
                    self._stop.wait(2 ** (connection_failures - 1))
                finally:
                    if connection is not None:
                        try:
                            connection.close()
                        except Exception:
                            pass
                        connection = None
        except Exception as error:
            self._emit({"type": "failed", "phase": phase,
                        "outcome": "not_started" if phase == "preflight" else "unknown",
                        "database_outcome": "not_written" if phase == "preflight" else "unknown",
                        "retryable": isinstance(error, TransientIngestError),
                        "queue": current_queue, "message_id": current_mid,
                        "error": _safe_error(error), "stats": dict(self.stats)})
        finally:
            executor.submit(store.close).result()
            executor.shutdown(wait=True)
            self._emit({"type": "stopped", **self.stats})
