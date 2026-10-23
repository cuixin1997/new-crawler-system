"""Isolated ingestion regressions: in-memory SQLite and fake AMQP only."""
import copy
import datetime
import importlib.util
import io
import json
from pathlib import Path
import re
import sqlite3
import sys
import types
import unittest
from unittest.mock import patch

CORE = Path(__file__).resolve().parents[1] / "core.py"
spec = importlib.util.spec_from_file_location("mq_ingestor_test_core", CORE)
core = importlib.util.module_from_spec(spec)
spec.loader.exec_module(core)


def message(mid="fixture-message", items=None):
    return {"schemaVersion": 1, "messageId": mid, "taskId": 42,
            "data": {"data": {"items": items if items is not None else [
                {"noteId": "n1", "title": "中文笔记", "likedCount": "12"},
                {"noteId": "n2", "title": "第二篇", "likedCount": 3},
            ]}}}


COLUMNS = [
    {"name": "id", "type": "bigint", "nullable": False, "default": None,
     "generated": True, "auto_increment": True, "primary": True},
    {"name": "note_id", "type": "varchar(32)", "nullable": False, "default": None},
    {"name": "title", "type": "varchar(100)", "nullable": False, "default": None},
    {"name": "like_count", "type": "int unsigned", "nullable": False, "default": 0},
    {"name": "message_id", "type": "varchar(255)", "nullable": False, "default": None},
]
PROFILE = {"queue": "fixture_queue", "table": "notes", "record_path": "data.data.items[]",
           "write_mode": "insert", "columns": [
               {"column": "note_id", "path": "noteId"}, {"column": "title", "path": "title"},
               {"column": "like_count", "path": "likedCount"},
               {"column": "message_id", "path": "$.messageId"},
           ]}


class Cursor:
    def __init__(self, connection):
        self.connection = connection
        self.cursor = connection.db.cursor()

    def __enter__(self): return self
    def __exit__(self, *_): self.cursor.close()

    def execute(self, sql, params=()):
        self.connection.executed.append((sql, params))
        sql = sql.replace("%s", "?").replace(" FOR UPDATE", "")
        if " ON DUPLICATE KEY UPDATE " in sql:
            before, after = sql.split(" ON DUPLICATE KEY UPDATE ")
            after = re.sub(r"VALUES\((`[^`]+`)\)", r"excluded.\1", after)
            sql = before + " ON CONFLICT(note_id) DO UPDATE SET " + after
        self.cursor.execute(sql, params)
        return self.cursor.rowcount

    def fetchall(self): return [dict(r) for r in self.cursor.fetchall()]
    def fetchone(self):
        row = self.cursor.fetchone()
        return dict(row) if row is not None else None


class Connection:
    def __init__(self, events=None):
        self.db = sqlite3.connect(":memory:")
        self.db.row_factory = sqlite3.Row
        self.events = events if events is not None else []
        self.executed = []
        self.fail_commit = False
        self.ambiguous_commit = False
        self.db.executescript("""
            CREATE TABLE _ingest_inbox (
              message_id TEXT PRIMARY KEY,payload_hash TEXT NOT NULL,queue_name TEXT NOT NULL,
              status TEXT NOT NULL,row_count INTEGER NOT NULL DEFAULT 0,target_table TEXT NOT NULL DEFAULT '',
              body BLOB NOT NULL,error TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL);
            CREATE TABLE notes (id INTEGER PRIMARY KEY AUTOINCREMENT,note_id TEXT NOT NULL UNIQUE,
              title TEXT NOT NULL,like_count INTEGER NOT NULL DEFAULT 0,message_id TEXT NOT NULL);
        """)

    def begin(self): self.db.execute("BEGIN")
    def cursor(self): return Cursor(self)
    def commit(self):
        self.events.append("commit")
        if self.fail_commit:
            self.fail_commit = False
            raise RuntimeError("pretend secret connection exception")
        self.db.commit()
        if self.ambiguous_commit:
            self.ambiguous_commit = False
            raise RuntimeError("pretend commit reply lost after commit")
    def rollback(self): self.events.append("rollback"); self.db.rollback()
    def close(self): self.events.append("closed")


class Store(core.MySqlStore):
    def __init__(self, conn=None):
        super().__init__({})
        self._conn = conn if conn is not None else Connection()
        self.db = self._conn.db
    def _schema(self, table):
        core._identifier(table)
        if table != "notes": raise core.IngestError("目标表不存在")
        return copy.deepcopy(COLUMNS), [["note_id"], ["id"]]


class MappingTests(unittest.TestCase):
    def test_detect_nested_arrays_and_source_paths(self):
        m = message()
        paths = core.detect_record_paths(m)
        self.assertEqual(paths[0], "data.data.items[]")
        self.assertIn("$.messageId", core.source_paths(m, paths[0]))
        self.assertIn("likedCount", core.source_paths(m, paths[0]))

    def test_automatic_name_alias_and_envelope(self):
        rows = {r["column"]: r for r in core.suggest_mapping(message(), "data.data.items[]", COLUMNS)}
        self.assertEqual(rows["note_id"]["path"], "noteId")
        self.assertEqual(rows["like_count"]["path"], "likedCount")
        self.assertEqual(rows["message_id"]["path"], "$.messageId")
        self.assertEqual(rows["id"]["path"], "")

    def test_ambiguous_paths_are_not_silently_chosen(self):
        m = message(items=[{"author": {"id": "a"}, "note": {"id": "n"}}])
        mapped = core.suggest_mapping(m, "data.data.items[]", [{"name": "id", "type": "varchar(12)"}])[0]
        self.assertEqual(mapped["path"], "")
        self.assertIn("多个", mapped["reason"])

    def test_nested_array_flattens_and_preserves_metadata(self):
        m = {"messageId": "m", "data": {"pages": [{"comments": [{"id": 1}, {"id": 2}]},
                                                      {"comments": [{"id": 3}]}]}}
        p = {"table": "comments", "record_path": "data.pages[].comments[]", "columns": [
            {"column": "id", "path": "id"}, {"column": "message_id", "path": "$.messageId"}]}
        cols = [{"name": "id", "type": "int", "nullable": False}, {"name": "message_id", "type": "text"}]
        out = core.preview_rows(m, p, cols)
        self.assertEqual([r["id"] for r in out], [1, 2, 3])
        self.assertTrue(all(r["message_id"] == "m" for r in out))

    def test_preview_coerces_types(self):
        rows = core.preview_rows(message(), PROFILE, COLUMNS)
        self.assertEqual(len(rows), 2)
        self.assertEqual(rows[0]["like_count"], 12)
        self.assertEqual(rows[0]["message_id"], "fixture-message")

    def test_required_missing_and_null_are_rejected(self):
        p = copy.deepcopy(PROFILE); p["columns"] = p["columns"][:-1]
        with self.assertRaisesRegex(core.IngestError, "必填字段"): core.preview_rows(message(), p, COLUMNS)
        m = message(); m["data"]["data"]["items"][0]["title"] = None
        with self.assertRaisesRegex(core.IngestError, "非空字段"): core.preview_rows(m, PROFILE, COLUMNS)

    def test_empty_messages_never_look_imported(self):
        with self.assertRaisesRegex(core.IngestError, "没有数据"):
            core.preview_rows(message(items=[]), PROFILE, COLUMNS)

    def test_bad_values_lengths_generated_columns_and_overflow(self):
        for value in ("not a number", -1, 2**32):
            m = message(); m["data"]["data"]["items"][0]["likedCount"] = value
            with self.assertRaises(core.IngestError): core.preview_rows(m, PROFILE, COLUMNS)
        m = message(); m["data"]["data"]["items"][0]["title"] = "x" * 101
        with self.assertRaises(core.IngestError): core.preview_rows(m, PROFILE, COLUMNS)
        p = copy.deepcopy(PROFILE); p["columns"].append({"column": "id", "path": "likedCount"})
        with self.assertRaisesRegex(core.IngestError, "自动生成"): core.preview_rows(message(), p, COLUMNS)

    def test_float_decimal_datetime_and_json(self):
        col = {"name": "price", "type": "decimal(5,2)"}
        self.assertEqual(str(core._coerce("12.34", col)), "12.34")
        for v in ("1234.56", "1.234", "NaN"):
            with self.assertRaises(core.IngestError): core._coerce(v, col)
        result = core._coerce(1_700_000_000_000, {"name": "created", "type": "datetime"})
        self.assertEqual(result, datetime.datetime(2023, 11, 14, 22, 13, 20))
        self.assertEqual(core._coerce({"a": 1}, {"name": "doc", "type": "json"}), '{"a":1}')

    def test_identifier_and_path_injection_rejected(self):
        for name in ("notes;DROP TABLE notes", "a`b", "schema.table", "1table"):
            p = copy.deepcopy(PROFILE); p["table"] = name
            with self.assertRaises(core.IngestError): core.preview_rows(message(), p, COLUMNS)
        for path in ("data.items[0]", "__import__('os')", "$.x..y", "a[bad]"):
            with self.assertRaises(core.IngestError): core._tokens(path)

    def test_json_size_utf8_and_nonfinite_limits(self):
        raw = json.dumps(message(), ensure_ascii=False).encode()
        with patch.object(core, "MAX_MESSAGE_BYTES", len(raw)):
            self.assertEqual(core.parse_message(raw)["messageId"], "fixture-message")
            with self.assertRaises(core.IngestError): core.parse_message(raw + b" ")
        for raw in (b"[]", b"{\"x\":NaN}", b"{\"x\":Infinity}", b"{\"x\":1e999}",
                    b'{"messageId":"a","messageId":"b"}', b"\xff", b"{"):
            with self.assertRaises(core.IngestError): core.parse_message(raw)


class StoreTests(unittest.TestCase):
    def setUp(self): self.store = Store()
    def tearDown(self): self.store.db.close()
    def rows(self): return self.store._conn.db.execute("SELECT * FROM notes ORDER BY note_id").fetchall()
    def ledger(self): return self.store._conn.db.execute("SELECT * FROM _ingest_inbox ORDER BY message_id").fetchall()

    def test_multirecord_commit_and_duplicate(self):
        result = self.store.import_message(message(), PROFILE)
        self.assertEqual(result, {"status": "imported", "rows": 2})
        self.assertEqual(self.ledger()[0]["status"], "imported")
        again = self.store.import_message(message(), PROFILE)
        self.assertEqual(again, {"status": "duplicate", "rows": 0})
        self.assertEqual(len(self.rows()), 2)

    def test_message_hash_conflict_does_not_overwrite(self):
        self.store.import_message(message(), PROFILE)
        changed = message(); changed["data"]["data"]["items"][0]["title"] = "changed"
        with self.assertRaises(core.PayloadConflict): self.store.import_message(changed, PROFILE)
        self.assertEqual(self.rows()[0]["title"], "中文笔记")
        self.assertEqual(self.ledger()[0]["status"], "imported")

    def test_duplicate_with_changed_target_is_not_silently_acknowledged(self):
        self.store.import_message(message(), PROFILE)
        other = copy.deepcopy(PROFILE); other["table"] = "other_notes"
        with self.assertRaisesRegex(core.PayloadConflict, "另一目标表"):
            self.store.import_message(message(), other)
        self.assertEqual(self.ledger()[0]["status"], "imported")
        self.assertEqual(self.ledger()[0]["target_table"], "notes")
        self.assertEqual(len(self.rows()), 2)

    def test_partial_business_failure_rolls_back_entire_message(self):
        m = message(); m["data"]["data"]["items"][1]["noteId"] = "n1"
        with self.assertRaises(core.IngestError): self.store.import_message(m, PROFILE)
        self.assertEqual(len(self.rows()), 0)
        self.assertEqual(self.ledger()[0]["status"], "failed")
        self.assertEqual(core.parse_message(bytes(self.ledger()[0]["body"])), m)

    def test_mapping_failure_is_durable_and_retry_succeeds(self):
        p = copy.deepcopy(PROFILE); p["columns"] = p["columns"][:-1]
        with self.assertRaises(core.IngestError): self.store.import_message(message(), p)
        self.assertEqual(self.ledger()[0]["status"], "failed")
        self.assertEqual(self.store.retry("fixture-message", PROFILE)["rows"], 2)
        self.assertEqual(self.ledger()[0]["status"], "imported")

    def test_commit_failure_does_not_leave_business_rows(self):
        self.store._conn.fail_commit = True
        with self.assertRaises(core.IngestError) as ctx: self.store.import_message(message(), PROFILE)
        self.assertNotIn("secret", str(ctx.exception))
        self.assertEqual(len(self.rows()), 0)
        self.assertEqual(self.ledger()[0]["status"], "failed")

    def test_committed_but_reply_lost_is_not_overwritten_as_failed(self):
        self.store._conn.ambiguous_commit = True
        with self.assertRaises(core.IngestError): self.store.import_message(message(), PROFILE)
        self.assertEqual(len(self.rows()), 2)
        self.assertEqual(self.ledger()[0]["status"], "imported")
        self.assertEqual(self.store.import_message(message(), PROFILE)["status"], "duplicate")
        self.assertEqual(len(self.rows()), 2)

    def test_receipt_primary_key_rejects_a_second_identity(self):
        self.store.import_message(message(), PROFILE)
        conn = self.store._conn
        with self.assertRaises(sqlite3.IntegrityError):
            conn.db.execute("INSERT INTO _ingest_inbox SELECT * FROM _ingest_inbox")
        conn.rollback()
        self.assertEqual(len(self.ledger()), 1)

    def test_record_failure_parses_valid_id_instead_of_extra_invalid_record(self):
        p = copy.deepcopy(PROFILE); p["columns"] = p["columns"][:-1]
        with self.assertRaises(core.IngestError): self.store.import_message(message(), p)
        self.store.record_failure(core._encoded(message()), "fixture_queue", "fixture error")
        self.assertEqual([r["message_id"] for r in self.ledger()], ["fixture-message"])

    def test_upsert_requires_complete_unique_key(self):
        p = copy.deepcopy(PROFILE); p["write_mode"] = "upsert"
        self.store.import_message(message(), p)
        m = message("new-round"); m["data"]["data"]["items"][0]["title"] = "更新"
        self.store.import_message(m, p)
        self.assertEqual(len(self.rows()), 2)
        self.assertEqual(self.rows()[0]["title"], "更新")
        bad = copy.deepcopy(p); bad["columns"] = [x for x in bad["columns"] if x["column"] != "note_id"]
        with self.assertRaises(core.IngestError): self.store.import_message(message("missing-key"), bad)

    def test_values_always_parameter_bound(self):
        m = message(); dangerous = "x'); DROP TABLE notes; --"
        m["data"]["data"]["items"][0]["title"] = dangerous
        self.store.import_message(m, PROFILE)
        for sql, _ in self.store._conn.executed: self.assertNotIn(dangerous, sql)
        self.assertEqual(self.rows()[0]["title"], dangerous)

    def test_missing_id_saved_as_invalid_and_not_accepted(self):
        m = message(); del m["messageId"]
        with self.assertRaisesRegex(core.IngestError, "messageId"): self.store.import_message(m, PROFILE)
        self.assertTrue(self.ledger()[0]["message_id"].startswith("invalid:"))
        self.assertEqual(len(self.rows()), 0)

    def test_get_list_search_and_no_body_in_list(self):
        self.store.import_message(message(), PROFILE)
        rows = self.store.list_messages(status="imported", q="fixture")
        self.assertEqual(len(rows), 1)
        self.assertNotIn("body", rows[0])
        self.assertEqual(self.store.get_message("fixture-message"), message())
        self.assertEqual(self.store.list_messages(q="' OR 1=1 --"), [])


class Channel:
    def __init__(self, events, worker, body, ack_fail=False):
        self.events, self.worker, self.body = events, worker, body
        self.ack_fail = ack_fail
    def basic_qos(self, **_): pass
    def basic_get(self, **kwargs):
        self.events.append(("get", kwargs))
        if self.body is None: return None, None, None
        body, self.body = self.body, None
        return types.SimpleNamespace(delivery_tag=7), None, body
    def basic_ack(self, **_):
        if self.ack_fail:
            self.events.append("ack_attempt")
            raise RuntimeError("pretend secret acknowledgement network error")
        self.events.append("ack"); self.worker.stop()
    def basic_nack(self, **kwargs): self.events.append(("nack", kwargs)); self.worker.stop()


class WorkerTests(unittest.TestCase):
    def run_worker(self, raw, commit_fail=False, ack_fail=False):
        events = []
        store = Store(Connection(events)); store._conn.fail_commit = commit_fail
        self.addCleanup(store.db.close)
        worker = core.IngestWorker({}, {}, [PROFILE], events.append)
        channel = Channel(events, worker, raw, ack_fail=ack_fail)
        connection = types.SimpleNamespace(channel=lambda: channel, close=lambda: events.append("mq_closed"),
                                           process_data_events=lambda **_: None)
        with patch.object(core, "MySqlStore", return_value=store), patch.object(core, "_rabbit_connection", return_value=connection):
            worker._run()
        return events, store, worker

    def test_database_commit_precedes_ack(self):
        events, store, worker = self.run_worker(core._encoded(message()))
        self.assertLess(events.index("commit"), events.index("ack"))
        self.assertEqual(worker.stats["imported"], 1)
        self.assertEqual(worker.stats["rows"], 2)
        self.assertFalse(any(isinstance(e, tuple) and e[0] == "nack" for e in events))

    def test_failed_commit_never_ack_and_requeue_only_once(self):
        events, store, worker = self.run_worker(core._encoded(message()), commit_fail=True)
        self.assertNotIn("ack", events)
        nacks = [e for e in events if isinstance(e, tuple) and e[0] == "nack"]
        self.assertEqual(len(nacks), 1)
        self.assertTrue(nacks[0][1]["requeue"])
        self.assertTrue(worker._stop.is_set())
        self.assertEqual(worker.stats["failed"], 1)
        rows = store.db.execute("SELECT message_id,status FROM _ingest_inbox").fetchall()
        self.assertEqual([(r["message_id"], r["status"]) for r in rows], [("fixture-message", "failed")])

    def test_malformed_message_saved_and_requeued_without_ack(self):
        events, store, worker = self.run_worker(b"not-json")
        self.assertNotIn("ack", events)
        self.assertEqual(len([e for e in events if isinstance(e, tuple) and e[0] == "nack"]), 1)
        self.assertTrue(store.db.execute("SELECT message_id FROM _ingest_inbox").fetchone()[0].startswith("invalid:"))

    def test_ack_lost_then_redelivery_is_idempotent(self):
        raw = core._encoded(message())
        events, store, worker = self.run_worker(raw, ack_fail=True)
        self.assertIn("ack_attempt", events)
        self.assertNotIn("ack", events)
        self.assertEqual(store.db.execute("SELECT status FROM _ingest_inbox").fetchone()[0], "imported")
        self.assertEqual(store.db.execute("SELECT COUNT(*) FROM notes").fetchone()[0], 2)
        # Reuse the same durable database to simulate a later reconnect.
        connection_adapter = Connection.__new__(Connection)
        connection_adapter.db, connection_adapter.events = store.db, events
        connection_adapter.executed, connection_adapter.fail_commit, connection_adapter.ambiguous_commit = [], False, False
        store._conn = connection_adapter
        next_worker = core.IngestWorker({}, {}, [PROFILE], events.append)
        channel = Channel(events, next_worker, raw)
        connection = types.SimpleNamespace(channel=lambda: channel, close=lambda: None,
                                           process_data_events=lambda **_: None)
        with patch.object(core, "MySqlStore", return_value=store), patch.object(core, "_rabbit_connection", return_value=connection):
            next_worker._run()
        self.assertEqual(next_worker.stats["duplicates"], 1)
        self.assertIn("ack", events)
        self.assertEqual(store.db.execute("SELECT COUNT(*) FROM notes").fetchone()[0], 2)
        for event in events:
            if isinstance(event, dict) and event.get("kind") == "log":
                self.assertNotIn("secret", event["message"])

    def test_duplicate_queue_profiles_rejected(self):
        with self.assertRaises(core.IngestError): core.IngestWorker({}, {}, [PROFILE, PROFILE], lambda _: None)


class RabbitTests(unittest.TestCase):
    def management_response(self, rows):
        body = json.dumps(rows).encode()
        class Response(io.BytesIO):
            def __enter__(self): return self
            def __exit__(self, *_): self.close()
        return types.SimpleNamespace(open=lambda *_, **__: Response(body))

    def test_missing_management_counts_are_not_reported_as_zero(self):
        base = {"name": "fixture", "messages": 2, "messages_ready": 2,
                "messages_unacknowledged": 0, "consumers": 0}
        client = core.RabbitClient({"host": "fixture.invalid", "managementPort": 15670})
        for field in ("messages", "messages_ready", "messages_unacknowledged", "consumers"):
            for bad in (None, -1, True, "0"):
                row = dict(base); row[field] = bad
                opener = self.management_response([row])
                with patch.object(core.urllib.request, "build_opener", return_value=opener):
                    with self.assertRaises(core.IngestError): client.queues()

    def test_missing_optional_bytes_remains_unknown(self):
        rows = [{"name": "fixture", "messages": 2, "messages_ready": 2,
                 "messages_unacknowledged": 0, "consumers": 0}]
        opener = self.management_response(rows)
        with patch.object(core.urllib.request, "build_opener", return_value=opener):
            result = core.RabbitClient({"host": "fixture.invalid"}).queues()[0]
        self.assertIsNone(result["bytes"])
        self.assertEqual(result["ready"], 2)

    def test_sample_requeues_even_when_json_invalid(self):
        events = []
        channel = types.SimpleNamespace(
            basic_get=lambda **_: (types.SimpleNamespace(delivery_tag=4), None, b"bad-json"),
            basic_nack=lambda **kw: events.append(("nack", kw)))
        conn = types.SimpleNamespace(channel=lambda: channel, close=lambda: events.append("closed"))
        with patch.object(core, "_rabbit_connection", return_value=conn):
            with self.assertRaises(core.IngestError): core.RabbitClient({}).sample("fixture_queue")
        self.assertEqual(events[0], ("nack", {"delivery_tag": 4, "requeue": True}))
        self.assertIn("closed", events)

    def test_test_connection_never_reads_or_declares_queue(self):
        events = []
        conn = types.SimpleNamespace(close=lambda: events.append("closed"))
        with patch.object(core, "_rabbit_connection", return_value=conn): core.RabbitClient({}).test()
        self.assertEqual(events, ["closed"])

    def test_redirect_is_blocked_before_credentials_forwarded(self):
        with self.assertRaisesRegex(core.IngestError, "重定向"):
            core._NoRedirect().redirect_request(None, None, 302, "Found", {}, "http://other.test")

    def test_bad_ports_and_hosts_do_not_connect(self):
        for config in ({"host": "http://example.test"}, {"host": "a@b"},
                       {"host": "example.test", "managementPort": 0}):
            with self.assertRaises(core.IngestError): core.RabbitClient(config).queues()


if __name__ == "__main__":
    unittest.main(verbosity=2)
