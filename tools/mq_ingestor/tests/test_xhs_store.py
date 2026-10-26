"""XHS transaction/consumer regressions: in-memory SQLite and fake AMQP only.

These tests never read credentials, open sockets, touch production business rows,
or invoke backend tests. SQLite verifies logical atomicity and replay behavior;
it does not substitute for MySQL/InnoDB or RabbitMQ integration acceptance.
"""
import copy
from decimal import Decimal
import json
from pathlib import Path
import sys
import threading
import types
import unittest
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(Path(__file__).resolve().parent))
import core
import xhs_store
from xhs_fixtures import Connection, TABLE_META


CONFIG = {"source_id": "crawler_v2", "timezone": "+08:00", "image_urls_format": "preserve",
          "business_rules": [{"biz_code": "A0002", "search_category": "A0002",
                              "demand_category": "客餐厅", "node_id": 0}]}
QUEUE = "fixture_xhs_queue"
SECRET = "DO_NOT_LEAK_FIXTURE_SECRET"


def message(mid="fixture-xhs-message", items=None, timestamp=1_800_000_000):
    return {"schemaVersion": 1, "messageId": mid, "targetApp": "com.xingin.xhs",
            "bizCode": "A0002", "taskId": 42, "runCount": 1, "level": 0,
            "createdAt": timestamp,
            "sourceEndpoint": "so.xiaohongshu.com/api/sns/v10/search/notes",
            "sources": [{"sourceTaskId": 42, "sourceBizCode": "A0002", "level": 0,
                         "sourceWord": "沙发"}],
            "data": {"code": 0, "success": True, "data": {"items": items if items is not None else [
                {"note": {"id": "fixture-note-1", "title": "中文笔记", "type": "normal",
                          "user": {"user_id": "fixture-user-1", "nickname": "昵称"},
                          "liked_count": 12}},
                {"note": {"id": "fixture-note-2", "title": "第二篇", "type": "normal",
                          "user": {"user_id": "fixture-user-2", "nickname": "作者二"}}},
            ]}}}


def detail_message(mid="fixture-detail", timestamp=1_800_000_100, liked_count=30):
    m = message(mid, timestamp=timestamp)
    m["sourceEndpoint"] = "edith.xiaohongshu.com/api/sns/v1/note/imagefeed"
    m["data"]["data"] = [{"note_list": [{"id": "fixture-note-1", "type": "normal",
                                           "title": "完整详情标题", "desc": "完整详情正文",
                                           "liked_count": liked_count,
                                           "user": {"user_id": "fixture-user-1", "nickname": "详情作者"}}]}]
    return m


class Store(xhs_store.XhsStore):
    """Inject only an in-memory connection and the audited metadata fixture."""
    def __init__(self, conn=None, config=None):
        super().__init__({}, copy.deepcopy(config if config is not None else CONFIG))
        self._conn = conn if conn is not None else Connection()
        self.db = self._conn.db

    def _connection(self):
        if self._conn is None:
            raise AssertionError("Fixture lost its injected connection; network access prohibited")
        return self._conn

    def _schema(self, table): return self._connection().schema(table)
    def preflight(self):
        self._schemas = {table: self._schema(table)[0] for table in TABLE_META}
        return {"ok": True, "tables": list(TABLE_META), "warnings": []}
    def initialize(self): return self.preflight()


class StoreTests(unittest.TestCase):
    def setUp(self):
        self.store = Store()
        self.conn = self.store._conn
        self.addCleanup(self.store.db.close)

    def rows(self, table): return self.conn.rows(table)
    def ledger(self): return self.rows("_xhs_ingest_inbox")
    def ingest(self, msg): return self.store.import_message(msg, queue_name=QUEUE)

    def test_multitable_commit_and_receipt_counts(self):
        result = self.ingest(message())
        self.assertEqual(result["status"], "imported")
        self.assertEqual(len(self.rows("xhs_note")), 2)
        self.assertEqual(len(self.rows("xhs_user")), 2)
        self.assertEqual(len(self.rows("xhs_note_source")), 2)
        self.assertEqual(result["rows"], sum(result["table_counts"].values()))
        self.assertEqual(self.ledger()[0]["row_count"], result["rows"])
        self.assertEqual(json.loads(self.ledger()[0]["table_counts"]), result["table_counts"])
        self.assertEqual(self.ledger()[0]["status"], "imported")

    def test_click_score_float_is_rounded_for_storage_with_original_raw_value_and_duplicate_receipt(self):
        original = 0.123456789123
        msg = message(items=[{"note": {"id": "fixture-score-note", "click_score": original}}])
        result = self.ingest(msg)
        self.assertEqual(result["status"], "imported")
        note = self.rows("xhs_note")[0]
        self.assertEqual(Decimal(str(note["click_score"])), Decimal("0.12345679"))
        self.assertEqual(json.loads(note["raw_json"])["click_score"], original)
        self.assertEqual(core.parse_message(bytes(self.ledger()[0]["body"])), msg)
        before = {table: self.rows(table) for table in TABLE_META}
        duplicate = self.ingest(msg)
        self.assertEqual((duplicate["status"], duplicate["rows"]), ("duplicate", 0))
        self.assertEqual({table: self.rows(table) for table in TABLE_META}, before)
        self.assertEqual(len(self.ledger()), 1)

    def test_click_score_trailing_zero_string_passes_parser_and_target_decimal_coercion(self):
        original = "0.100000000"
        result = self.ingest(message(items=[{"note": {"id": "fixture-score-note", "click_score": original}}]))
        self.assertEqual(result["status"], "imported")
        note = self.rows("xhs_note")[0]
        self.assertEqual(Decimal(str(note["click_score"])), Decimal("0.10000000"))
        self.assertEqual(json.loads(note["raw_json"])["click_score"], original)
        self.assertEqual(self.ledger()[0]["status"], "imported")

    def test_absent_click_score_preserves_previously_stored_value(self):
        self.ingest(message(items=[{"note": {"id": "fixture-score-note", "click_score": "0.876543219"}}]))
        result = self.ingest(message("fixture-score-sparse-next", timestamp=1_800_000_100,
                                     items=[{"note": {"id": "fixture-score-note", "title": "新标题"}}]))
        self.assertEqual(result["status"], "imported")
        note = self.rows("xhs_note")[0]
        self.assertEqual(Decimal(str(note["click_score"])), Decimal("0.87654322"))
        self.assertEqual(note["title"], "新标题")
        self.assertNotIn("click_score", json.loads(note["raw_json"]))

    def test_structured_video_metadata_is_json_text_with_original_raw_value_and_duplicate_receipt(self):
        cases = ({"duration": 12, "streams": [{"codec": "h264", "label": "合成视频"}]},
                 [{"codec": "h265", "duration": 9}], {}, [])
        msg = message(items=[{"note": {"id": f"fixture-video-{index}", "video_info_v2": value}}
                             for index, value in enumerate(cases)])
        result = self.ingest(msg)
        self.assertEqual(result["status"], "imported")
        notes = {row["note_id"]: row for row in self.rows("xhs_note")}
        for index, original in enumerate(cases):
            note = notes[f"fixture-video-{index}"]
            self.assertIsInstance(note["video_info_v2"], str)
            self.assertEqual(json.loads(note["video_info_v2"]), original)
            self.assertEqual(json.loads(note["raw_json"])["video_info_v2"], original)
        self.assertEqual(core.parse_message(bytes(self.ledger()[0]["body"])), msg)
        before = {table: self.rows(table) for table in TABLE_META}
        duplicate = self.ingest(msg)
        self.assertEqual((duplicate["status"], duplicate["rows"]), ("duplicate", 0))
        self.assertEqual({table: self.rows(table) for table in TABLE_META}, before)

    def test_video_metadata_existing_string_keeps_exact_text_without_double_encoding(self):
        original = ' { "codec" : "h264", "label" : "旧格式" } '
        result = self.ingest(message(items=[{"note": {"id": "fixture-video-string", "video_info_v2": original}}]))
        self.assertEqual(result["status"], "imported")
        note = self.rows("xhs_note")[0]
        self.assertEqual(note["video_info_v2"], original)
        self.assertEqual(json.loads(note["raw_json"])["video_info_v2"], original)

    def test_absent_video_metadata_does_not_erase_previously_stored_object(self):
        original = {"duration": 15, "streams": [{"codec": "h264"}]}
        self.ingest(message(items=[{"note": {"id": "fixture-video-sparse", "video_info_v2": original}}]))
        result = self.ingest(message("fixture-video-sparse-next", timestamp=1_800_000_100,
                                    items=[{"note": {"id": "fixture-video-sparse", "title": "新标题"}}]))
        self.assertEqual(result["status"], "imported")
        note = self.rows("xhs_note")[0]
        self.assertEqual(json.loads(note["video_info_v2"]), original)
        self.assertEqual(note["title"], "新标题")
        self.assertNotIn("video_info_v2", json.loads(note["raw_json"]))

    def test_automatic_business_code_import_without_rules_and_duplicate_receipt(self):
        automatic = Store(self.conn, {"business_rules": []})
        result = automatic.import_message(message(), queue_name=QUEUE)
        self.assertEqual(result["status"], "imported")
        self.assertEqual(self.ledger()[0]["status"], "imported")
        sources = self.rows("xhs_note_source")
        self.assertEqual(len(sources), 2)
        self.assertTrue(all(row["search_category"] == "A0002" for row in sources))
        self.assertTrue(all(row["task_code"] == "crawler_v2:42" for row in sources))
        self.assertTrue(all(row["keyword"] == "沙发" for row in sources))
        # Absent optional classifications use the existing table defaults.
        self.assertTrue(all(row["demand_category"] == "" and row["node_id"] == 0 for row in sources))
        before = {table: self.rows(table) for table in TABLE_META}
        duplicate = automatic.import_message(message(), queue_name=QUEUE)
        self.assertEqual((duplicate["status"], duplicate["rows"]), ("duplicate", 0))
        self.assertEqual(len(self.ledger()), 1)
        self.assertEqual({table: self.rows(table) for table in TABLE_META}, before)

    def test_automatic_mapping_preserves_existing_optional_source_classifications(self):
        self.conn.db.execute(
            "INSERT INTO xhs_note_source "
            "(note_id,task_id,task_code,platform_code,keyword,search_category,demand_category,node_id) "
            "VALUES (?,?,?,?,?,?,?,?)",
            ("fixture-note-1", 42, "crawler_v2:42", "xhs", "沙发", "A0002", "已有需求类别", 17))
        self.conn.db.commit()
        automatic = Store(self.conn, {})
        original = message()
        automatic.import_message(original, queue_name=QUEUE)
        automatic.import_message(message("fixture-auto-next", timestamp=1_800_000_100), queue_name=QUEUE)
        self.assertEqual(automatic.import_message(original, queue_name=QUEUE)["status"], "duplicate")
        sources = {row["note_id"]: row for row in self.rows("xhs_note_source")}
        self.assertEqual(sources["fixture-note-1"]["demand_category"], "已有需求类别")
        self.assertEqual(sources["fixture-note-1"]["node_id"], 17)
        self.assertEqual(sources["fixture-note-1"]["search_category"], "A0002")
        self.assertEqual(sources["fixture-note-2"]["demand_category"], "")
        self.assertEqual(sources["fixture-note-2"]["node_id"], 0)
        self.assertEqual(len(self.ledger()), 2)
        self.assertTrue(all(row["status"] == "imported" for row in self.ledger()))

    def test_automatic_mapping_stores_each_source_business_without_legacy_aliases(self):
        automatic = Store(self.conn, {})
        msg = message(items=message()["data"]["data"]["items"][:1])
        msg["sources"].extend([
            {"sourceTaskId": 43, "sourceBizCode": "A0013", "sourceWord": "床"},
            {"sourceTaskId": 44, "sourceBizCode": "xhs_sofa", "sourceWord": "旧沙发任务"},
        ])
        result = automatic.import_message(msg, queue_name=QUEUE)
        self.assertEqual(result["status"], "imported")
        self.assertEqual(len(self.rows("xhs_note")), 1)
        sources = self.rows("xhs_note_source")
        self.assertEqual(len(sources), 3)
        self.assertEqual({row["task_id"]: (row["search_category"], row["keyword"]) for row in sources},
                         {42: ("A0002", "沙发"), 43: ("A0013", "床"), 44: ("xhs_sofa", "旧沙发任务")})
        self.assertTrue(all(row["platform_code"] == "xhs" for row in sources))
        self.assertEqual(self.ledger()[0]["status"], "imported")

    def test_replay_is_idempotent_even_with_different_json_whitespace(self):
        m = message()
        self.ingest(m)
        before = {table: self.rows(table) for table in TABLE_META}
        result = self.store.import_message(m, queue_name=QUEUE,
                                           raw_body=json.dumps(m, ensure_ascii=False, indent=2).encode())
        self.assertEqual((result["status"], result["rows"]), ("duplicate", 0))
        self.assertEqual(len(self.ledger()), 1)
        self.assertEqual({table: self.rows(table) for table in TABLE_META}, before)

    def test_changed_body_cannot_overwrite_same_message_identity(self):
        self.ingest(message())
        changed = message(); changed["data"]["data"]["items"][0]["note"]["title"] = "conflicting title"
        with self.assertRaises(core.PayloadConflict): self.ingest(changed)
        self.assertEqual(self.rows("xhs_note")[0]["title"], "中文笔记")
        self.assertEqual(self.ledger()[0]["status"], "imported")

    def test_distinct_messages_with_identical_business_records_do_not_duplicate_rows(self):
        self.ingest(message())
        result = self.ingest(message("fixture-other-message-same-records"))
        self.assertEqual(result["status"], "imported")
        self.assertEqual(result["rows"], 0)
        self.assertEqual(len(self.rows("xhs_note")), 2)
        self.assertEqual(len(self.rows("xhs_user")), 2)
        self.assertEqual(len(self.rows("xhs_note_source")), 2)
        self.assertEqual(len(self.ledger()), 2)

    def test_changed_business_rules_are_not_acknowledged_as_duplicate(self):
        self.ingest(message())
        changed = copy.deepcopy(CONFIG)
        changed["business_rules"][0]["demand_category"] = "卧室"
        second = Store(self.conn, changed)
        with self.assertRaises(core.PayloadConflict): second.import_message(message(), queue_name=QUEUE)
        self.assertEqual(self.rows("xhs_note_source")[0]["demand_category"], "客餐厅")
        self.assertEqual(self.ledger()[0]["status"], "imported")

    def test_source_namespace_is_part_of_receipt_primary_key(self):
        self.ingest(message(items=[]))
        config = copy.deepcopy(CONFIG); config["source_id"] = "other_fixture_source"
        result = Store(self.conn, config).import_message(message(items=[]), queue_name=QUEUE)
        self.assertEqual(result["status"], "imported")
        self.assertEqual({row["source_id"] for row in self.ledger()}, {"crawler_v2", "other_fixture_source"})

    def test_business_error_rolls_back_all_tables_and_freshness_state(self):
        self.conn.fail_table = "xhs_note_source"
        with self.assertRaises(core.IngestError) as error: self.ingest(message())
        self.assertNotIn(SECRET, str(error.exception))
        for table in TABLE_META: self.assertEqual(self.rows(table), [], table)
        self.assertEqual(self.rows("_xhs_ingest_state"), [])
        self.assertEqual(len(self.ledger()), 1)
        self.assertEqual(self.ledger()[0]["status"], "failed")
        self.assertNotIn(SECRET, self.ledger()[0]["error"])
        self.assertEqual(core.parse_message(bytes(self.ledger()[0]["body"])), message())

    def test_failed_transaction_can_be_retried_from_durable_body(self):
        self.conn.fail_table = "xhs_note_source"
        with self.assertRaises(core.IngestError): self.ingest(message())
        result = self.store.retry("fixture-xhs-message")
        self.assertEqual(result["status"], "imported")
        self.assertEqual(self.ledger()[0]["status"], "imported")
        self.assertEqual(self.ledger()[0]["error"], "")
        self.assertEqual(len(self.rows("xhs_note")), 2)
        self.assertEqual(len(self.rows("xhs_note_source")), 2)

    def test_late_failure_restores_preexisting_business_rows_and_field_times(self):
        self.ingest(message())
        before = {table: self.rows(table) for table in TABLE_META}
        states = self.rows("_xhs_ingest_state")
        self.conn.fail_table = "xhs_note_source"
        m = message("fixture-next-round", timestamp=1_800_000_100)
        m["data"]["data"]["items"][0]["note"]["title"] = "newer title to roll back"
        m["data"]["data"]["items"][0]["note"]["user"]["nickname"] = "newer nickname"
        with self.assertRaises(core.IngestError): self.ingest(m)
        self.assertEqual({table: self.rows(table) for table in TABLE_META}, before)
        self.assertEqual(self.rows("_xhs_ingest_state"), states)
        self.assertEqual({row["message_id"]: row["status"] for row in self.ledger()},
                         {"fixture-xhs-message": "imported", "fixture-next-round": "failed"})

    def test_commit_failure_keeps_business_and_freshness_state_empty(self):
        self.conn.fail_commit = True
        with self.assertRaises(core.IngestError) as error: self.ingest(message())
        self.assertNotIn(SECRET, str(error.exception))
        for table in TABLE_META: self.assertEqual(self.rows(table), [], table)
        self.assertEqual(self.rows("_xhs_ingest_state"), [])
        self.assertEqual(self.ledger()[0]["status"], "failed")
        self.assertNotIn(SECRET, self.ledger()[0]["error"])

    def test_commit_reply_lost_does_not_reclassify_import_as_failed(self):
        self.conn.ambiguous_commit = True
        with self.assertRaises(core.IngestError): self.ingest(message())
        self.assertEqual(self.ledger()[0]["status"], "imported")
        self.assertEqual(len(self.rows("xhs_note")), 2)
        self.assertEqual(self.ingest(message())["status"], "duplicate")
        self.assertEqual(len(self.rows("xhs_note_source")), 2)

    def test_multiple_task_sources_for_one_note_are_preserved(self):
        m = message(items=message()["data"]["data"]["items"][:1])
        second = copy.deepcopy(m["sources"][0])
        second.update(sourceTaskId=43, sourceWord="布艺沙发")
        m["sources"].append(second)
        self.ingest(m)
        self.assertEqual(len(self.rows("xhs_note")), 1)
        self.assertEqual(len(self.rows("xhs_user")), 1)
        sources = self.rows("xhs_note_source")
        self.assertEqual({row["task_id"] for row in sources}, {42, 43})
        self.assertEqual({row["keyword"] for row in sources}, {"沙发", "布艺沙发"})
        self.assertTrue(all(row["search_category"] == "A0002" for row in sources))

    def test_legacy_taskcode_collision_refuses_to_overwrite_source(self):
        self.conn.db.execute("INSERT INTO xhs_note_source (note_id,task_id,task_code,title) VALUES (?,?,?,?)",
                             ("fixture-note-1", 42, "unrelated_legacy_code", "legacy row"))
        self.conn.db.commit()
        with self.assertRaises(core.IngestError): self.ingest(message())
        self.assertEqual(len(self.rows("xhs_note_source")), 1)
        self.assertEqual(self.rows("xhs_note_source")[0]["task_code"], "unrelated_legacy_code")
        self.assertEqual(self.rows("xhs_note_source")[0]["title"], "legacy row")
        self.assertEqual(self.rows("xhs_note"), [])

    def test_existing_source_category_cannot_be_silently_reassigned(self):
        self.conn.db.execute("INSERT INTO xhs_note_source (note_id,task_id,task_code,search_category) "
                             "VALUES (?,?,?,?)", ("fixture-note-1", 42, "crawler_v2:42", "legacy-category"))
        self.conn.db.commit()
        with self.assertRaises(core.IngestError): self.ingest(message())
        self.assertEqual(self.rows("xhs_note_source")[0]["search_category"], "legacy-category")
        self.assertEqual(self.rows("xhs_note"), [])

    def test_empty_success_is_committed_zero_row_receipt(self):
        result = self.ingest(message(items=[]))
        self.assertEqual((result["status"], result["rows"]), ("imported", 0))
        self.assertEqual(sum(result["table_counts"].values()), 0)
        self.assertEqual(self.ledger()[0]["row_count"], 0)
        self.assertEqual(self.ledger()[0]["status"], "imported")
        self.assertEqual(self.ingest(message(items=[]))["status"], "duplicate")
        for table in TABLE_META: self.assertEqual(self.rows(table), [], table)

    def test_new_sparse_list_and_old_rich_list_preserve_detail_content(self):
        self.ingest(detail_message())
        sparse = message("fixture-new-sparse", timestamp=1_800_000_200,
                         items=[{"note": {"id": "fixture-note-1"}}])
        self.ingest(sparse)
        old = message("fixture-old-list", timestamp=1_800_000_000,
                      items=[{"note": {"id": "fixture-note-1", "title": "old list title",
                                       "desc": "old summary", "liked_count": 1}}])
        self.ingest(old)
        note = self.rows("xhs_note")[0]
        self.assertEqual(note["title"], "完整详情标题")
        self.assertEqual(note["content"], "完整详情正文")
        self.assertEqual(note["liked_count"], 30)
        self.assertEqual(note["detail_fetched"], 1)
        detail = self.rows("xhs_note_detail")[0]
        self.assertEqual(detail["desc"], "完整详情正文")
        self.assertEqual(detail["liked_count"], 30)

    def test_newer_explicit_zero_is_applied_and_old_event_cannot_revert_it(self):
        self.ingest(detail_message())
        self.ingest(detail_message("fixture-new-zero", timestamp=1_800_000_300, liked_count=0))
        self.ingest(detail_message("fixture-late-old-detail", timestamp=1_800_000_200, liked_count=99))
        self.assertEqual(self.rows("xhs_note")[0]["liked_count"], 0)
        self.assertEqual(self.rows("xhs_note_detail")[0]["liked_count"], 0)

    def test_older_detail_fills_sparse_newer_list_without_reverting_counts(self):
        sparse = message("fixture-first-sparse", timestamp=1_800_000_200,
                         items=[{"note": {"id": "fixture-note-1", "liked_count": 55}}])
        self.ingest(sparse)
        self.ingest(detail_message(timestamp=1_800_000_100, liked_count=30))
        note = self.rows("xhs_note")[0]
        self.assertEqual(note["title"], "完整详情标题")
        self.assertEqual(note["content"], "完整详情正文")
        self.assertEqual(note["detail_fetched"], 1)
        self.assertEqual(note["liked_count"], 55)
        self.assertEqual(self.rows("xhs_note_detail")[0]["desc"], "完整详情正文")

    def test_comments_subcomments_and_user_info_commit_to_all_seven_tables(self):
        self.ingest(message())
        self.ingest(detail_message())
        comments = message("fixture-comments")
        comments["sourceEndpoint"] = "edith.xiaohongshu.com/api/sns/v5/note/comment/list"
        comments["data"]["data"] = {"note_id": "fixture-note-1", "comments": [
            {"id": "fixture-comment", "content": "一级评论", "user": {"user_id": "fixture-commenter"},
             "sub_comments": [{"id": "fixture-subcomment", "content": "回复", "user": {"user_id": "fixture-replier"}}]}]}
        self.ingest(comments)
        user = message("fixture-user-info")
        user["sourceEndpoint"] = "edith.xiaohongshu.com/api/sns/v3/user/info"
        user["data"]["data"] = {"user_id": "fixture-user-1", "nickname": "详情作者", "desc": "个人简介"}
        self.ingest(user)
        for table in TABLE_META: self.assertTrue(self.rows(table), table)
        self.assertEqual(self.rows("xhs_note_sub_comment")[0]["parent_comment_id"], "fixture-comment")
        self.assertEqual(self.rows("xhs_user_detail")[0]["desc"], "个人简介")

    def test_failed_remote_response_is_durable_failure_without_business_rows(self):
        m = message(); m["data"].update(code=-1, success=False)
        with self.assertRaises(core.IngestError): self.ingest(m)
        self.assertEqual(self.ledger()[0]["status"], "failed")
        for table in TABLE_META: self.assertEqual(self.rows(table), [], table)

    def test_values_are_bound_and_list_search_cannot_inject_sql(self):
        m = message(); title = "x'); DROP TABLE xhs_note; --"
        m["data"]["data"]["items"][0]["note"]["title"] = title
        self.ingest(m)
        self.assertEqual(self.rows("xhs_note")[0]["title"], title)
        self.assertEqual(self.store.list_messages(q="' OR 1=1 --"), [])
        for sql, _ in self.conn.executed: self.assertNotIn(title, sql)

    def test_failed_receipt_listing_search_and_body_retrieval(self):
        self.conn.fail_table = "xhs_note_source"
        with self.assertRaises(core.IngestError): self.ingest(message())
        rows = self.store.list_messages(status="failed", q="fixture-xhs", limit=1, offset=0)
        self.assertEqual(len(rows), 1)
        self.assertNotIn("body", rows[0])
        self.assertEqual(self.store.get_message("fixture-xhs-message"), message())
        self.assertEqual(self.store.list_messages(status="imported"), [])


class ConnectionTests(unittest.TestCase):
    """Real connection classification with an inert, injected driver module."""
    def driver(self, code):
        return types.SimpleNamespace(
            connect=Mock(side_effect=RuntimeError(code, "driver password=" + SECRET)),
            cursors=types.SimpleNamespace(DictCursor=object),
        )

    def test_transient_connection_codes_preserve_retry_class_without_driver_details(self):
        for code in (2003, 2013):
            with self.subTest(code=code):
                driver = self.driver(code)
                store = xhs_store.XhsStore({"host": "fixture.invalid"}, copy.deepcopy(CONFIG))
                with patch.dict(sys.modules, {"pymysql": driver}):
                    with self.assertRaises(xhs_store.TransientIngestError) as error:
                        store._connection()
                driver.connect.assert_called_once()
                self.assertNotIn(SECRET, str(error.exception))
                self.assertNotIn("password", str(error.exception))
                self.assertIsNone(store._conn)

    def test_access_denied_is_permanent_and_never_exposes_driver_details(self):
        driver = self.driver(1045)
        store = xhs_store.XhsStore({"host": "fixture.invalid"}, copy.deepcopy(CONFIG))
        with patch.dict(sys.modules, {"pymysql": driver}):
            with self.assertRaises(core.IngestError) as error:
                store._connection()
        self.assertNotIsInstance(error.exception, xhs_store.TransientIngestError)
        self.assertNotIn(SECRET, str(error.exception))
        self.assertNotIn("password", str(error.exception))
        driver.connect.assert_called_once()
        self.assertIsNone(store._conn)

    def test_invalid_port_is_rejected_before_driver_connect(self):
        for port in (0, 65536, "not-a-port", None):
            with self.subTest(port=port):
                driver = self.driver(2003)
                store = xhs_store.XhsStore({"host": "fixture.invalid", "port": port}, copy.deepcopy(CONFIG))
                with patch.dict(sys.modules, {"pymysql": driver}):
                    with self.assertRaises(core.IngestError): store._connection()
                driver.connect.assert_not_called()
                self.assertIsNone(store._conn)


class PreflightTests(unittest.TestCase):
    """Exercise production preflight against metadata-only schema responses."""
    def setUp(self):
        self.store = Store()
        self.addCleanup(self.store.db.close)

    def preflight(self): return xhs_store.XhsStore.preflight(self.store)

    def test_expected_business_and_metadata_schema_passes_without_writes(self):
        result = self.preflight()
        self.assertTrue(result["ok"])
        self.assertEqual(set(result["tables"]), set(TABLE_META))
        self.assertEqual(self.store._conn.executed, [])

    def test_missing_business_unique_key_is_rejected(self):
        original = self.store._schema
        def schema(table):
            columns, keys = original(table)
            return columns, [["id"]] if table == "xhs_note_source" else keys
        with patch.object(self.store, "_schema", side_effect=schema):
            with self.assertRaises(core.IngestError): self.preflight()

    def test_inbox_missing_source_namespace_unique_key_is_rejected(self):
        original = self.store._schema
        def schema(table):
            columns, keys = original(table)
            return columns, [["message_id"]] if table == "_xhs_ingest_inbox" else keys
        with patch.object(self.store, "_schema", side_effect=schema):
            with self.assertRaises(core.IngestError): self.preflight()

    def test_metadata_body_capacity_and_extra_required_field_are_rejected(self):
        original = self.store._schema
        for mutation in ("body_capacity", "extra_required"):
            with self.subTest(mutation=mutation):
                def schema(table):
                    columns, keys = original(table)
                    if table == "_xhs_ingest_inbox":
                        if mutation == "body_capacity":
                            next(c for c in columns if c["name"] == "body")["type"] = "blob"
                        else:
                            columns.append({"name": "unexpected_required", "type": "int", "nullable": False,
                                            "default": None, "generated": False, "auto_increment": False})
                    return columns, keys
                with patch.object(self.store, "_schema", side_effect=schema):
                    with self.assertRaises(core.IngestError): self.preflight()


class PrepareStartTests(unittest.TestCase):
    """Readiness detection must never treat a malformed existing table as missing."""
    def setUp(self):
        self.store = Store()
        self.addCleanup(self.store.db.close)

    def test_existing_tables_are_checked_read_only_with_bound_current_database_names(self):
        with patch.object(self.store, "_query", return_value=[{"name": xhs_store.INBOX}, {"name": xhs_store.STATE}]) as query, \
             patch.object(self.store, "initialize") as initialize:
            result = self.store.prepare_start()
        self.assertTrue(result["ok"])
        self.assertFalse(result["needs_initialization"])
        self.assertEqual(result["missing_tables"], [])
        sql, params = query.call_args.args
        self.assertTrue(sql.startswith("SELECT "))
        self.assertIn("TABLE_SCHEMA=DATABASE()", sql)
        self.assertEqual(params, (xhs_store.INBOX, xhs_store.STATE))
        self.assertEqual(set(self.store._schemas), set(TABLE_META))
        self.assertEqual(self.store._conn.executed, [])
        initialize.assert_not_called()

    def test_missing_tool_tables_offer_initialization_without_creating_anything(self):
        with patch.object(self.store, "_query", return_value=[]), \
             patch.object(self.store, "initialize") as initialize:
            result = self.store.prepare_start()
        self.assertTrue(result["needs_initialization"])
        self.assertEqual(result["missing_tables"], [xhs_store.INBOX, xhs_store.STATE])
        self.assertEqual(self.store._schemas, {})
        self.assertEqual(self.store._conn.executed, [])
        initialize.assert_not_called()

    def test_explicit_initialization_continues_after_business_and_existing_metadata_checks(self):
        order = []
        original = self.store._business_schemas
        def business():
            order.append("business_checked")
            return original()
        def initialize():
            order.append("tools_initialized")
            self.store.preflight()
        with patch.object(self.store, "_query", return_value=[{"name": xhs_store.INBOX}]), \
             patch.object(self.store, "_business_schemas", side_effect=business), \
             patch.object(self.store, "initialize", side_effect=initialize) as create:
            result = self.store.prepare_start(initialize_missing=True)
        self.assertEqual(order[:2], ["business_checked", "tools_initialized"])
        self.assertFalse(result["needs_initialization"])
        self.assertEqual(result["initialized_tables"], [xhs_store.STATE])
        self.assertEqual(result["missing_tables"], [])
        create.assert_called_once_with()

    def test_business_problem_never_offers_or_runs_initialization(self):
        with patch.object(self.store, "_business_schemas", side_effect=core.IngestError("fixture invalid business schema")), \
             patch.object(self.store, "_query") as query, patch.object(self.store, "initialize") as initialize:
            with self.assertRaises(core.IngestError):
                self.store.prepare_start(initialize_missing=True)
        query.assert_not_called()
        initialize.assert_not_called()
        self.assertEqual(self.store._schemas, {})

    def test_incompatible_existing_table_is_rejected_even_when_other_tool_table_is_missing(self):
        original = self.store._schema
        def schema(table):
            columns, keys = original(table)
            if table == xhs_store.INBOX:
                next(column for column in columns if column["name"] == "body")["type"] = "blob"
            return columns, keys
        with patch.object(self.store, "_query", return_value=[{"name": xhs_store.INBOX}]), \
             patch.object(self.store, "_schema", side_effect=schema), \
             patch.object(self.store, "initialize") as initialize:
            with self.assertRaises(core.IngestError):
                self.store.prepare_start(initialize_missing=True)
        initialize.assert_not_called()
        self.assertEqual(self.store._schemas, {})


class Channel:
    def __init__(self, events, worker, body, ack_fail=False):
        self.events, self.worker, self.body = events, worker, body
        self.ack_fail = ack_fail

    def basic_qos(self, **kwargs): self.events.append(("qos", kwargs))
    def basic_get(self, **kwargs):
        self.events.append(("get", kwargs))
        if self.body is None:
            self.worker.stop()
            return None, None, None
        body, self.body = self.body, None
        return types.SimpleNamespace(delivery_tag=7), None, body

    def basic_ack(self, **kwargs):
        self.events.append(("ack_attempt", kwargs))
        if self.ack_fail: raise RuntimeError("password=" + SECRET + " acknowledgement network failure")
        self.events.append("acked"); self.worker.stop()

    def basic_nack(self, **kwargs):
        self.events.append(("nack", kwargs)); self.worker.stop()


class WorkerTests(unittest.TestCase):
    def setUp(self):
        self.events = []
        self.conn = Connection(self.events)
        self.store = Store(self.conn)
        self.addCleanup(self.conn.db.close)

    def run_worker(self, body=None, ack_fail=False, on_process=None):
        self.store._conn = self.conn
        worker = xhs_store.XhsWorker({}, {}, copy.deepcopy(CONFIG), [QUEUE], self.events.append)
        channel = Channel(self.events, worker, core._encoded(message()) if body is None else body, ack_fail)
        scheduling = threading.Event()
        def process_events(**kwargs):
            if on_process: on_process(**kwargs)
            # A real AMQP I/O pump yields while waiting for socket events.
            scheduling.wait(.001)
        connection = types.SimpleNamespace(channel=lambda: channel,
                                           close=lambda: self.events.append("mq_closed"),
                                           process_data_events=process_events)
        with patch.object(xhs_store, "XhsStore", return_value=self.store), \
             patch.object(core, "_rabbit_connection", return_value=connection):
            worker._run()
        return worker

    def test_worker_without_business_rules_can_be_constructed_without_connecting(self):
        with patch.object(xhs_store, "XhsStore", side_effect=AssertionError("unexpected SQL access")) as store, \
             patch.object(core, "_rabbit_connection", side_effect=AssertionError("unexpected MQ access")) as connect:
            worker = xhs_store.XhsWorker({}, {}, {}, [QUEUE], self.events.append)
        self.assertEqual(worker.options["business_rules"], [])
        self.assertEqual(worker.queues, [QUEUE])
        self.assertIsNone(worker._thread)
        self.assertFalse(worker.is_alive())
        self.assertEqual(self.events, [])
        store.assert_not_called()
        connect.assert_not_called()

    def test_commit_precedes_ack_and_ack_uses_manual_delivery_tag(self):
        worker = self.run_worker()
        index = next(i for i, e in enumerate(self.events) if isinstance(e, tuple) and e[0] == "ack_attempt")
        self.assertIn("committed", self.events[:index])
        self.assertIn(("ack_attempt", {"delivery_tag": 7}), self.events)
        self.assertTrue(all(not e[1]["auto_ack"] for e in self.events
                            if isinstance(e, tuple) and e[0] == "get"))
        self.assertEqual(worker.stats["imported"], 1)
        self.assertEqual(self.conn.rows("_xhs_ingest_inbox")[0]["status"], "imported")

    def test_transaction_failure_requeues_once_and_never_acknowledges(self):
        self.conn.fail_table = "xhs_note_source"
        worker = self.run_worker()
        self.assertFalse(any(isinstance(e, tuple) and e[0] == "ack_attempt" for e in self.events))
        self.assertEqual([e for e in self.events if isinstance(e, tuple) and e[0] == "nack"],
                         [("nack", {"delivery_tag": 7, "requeue": True})])
        self.assertEqual(worker.stats["failed"], 1)
        self.assertTrue(worker._stop.is_set())
        self.assertEqual(self.conn.rows("_xhs_ingest_inbox")[0]["status"], "failed")

    def test_database_future_keeps_amqp_events_alive_until_commit(self):
        started, release = threading.Event(), threading.Event()
        original = self.store.import_message
        def slow_import(*args, **kwargs):
            started.set()
            if not release.wait(3): raise AssertionError("AMQP event loop did not run during DB work")
            return original(*args, **kwargs)
        def heartbeat(**_):
            if started.is_set() and not release.is_set():
                self.events.append("heartbeat_during_db")
                release.set()
        with patch.object(self.store, "import_message", side_effect=slow_import):
            self.run_worker(on_process=heartbeat)
        self.assertLess(self.events.index("heartbeat_during_db"), self.events.index("committed"))
        self.assertLess(self.events.index("committed"), self.events.index("acked"))

    def test_preflight_failure_never_fetches_or_acknowledges_messages(self):
        with patch.object(self.store, "preflight", side_effect=core.IngestError("fixture schema rejected")):
            self.run_worker()
        self.assertFalse(any(isinstance(e, tuple) and e[0] in ("get", "ack_attempt") for e in self.events))
        self.assertEqual(self.conn.rows("_xhs_ingest_inbox"), [])
        failure = next(event for event in self.events if isinstance(event, dict) and event.get("type") == "failed")
        self.assertEqual((failure["phase"], failure["outcome"], failure["database_outcome"]),
                         ("preflight", "not_started", "not_written"))
        self.assertFalse(failure["retryable"])

    def test_commit_failure_does_not_acknowledge_delivery(self):
        self.conn.fail_commit = True
        self.run_worker()
        self.assertFalse(any(isinstance(e, tuple) and e[0] == "ack_attempt" for e in self.events))
        self.assertEqual(self.conn.rows("xhs_note"), [])
        self.assertEqual(self.conn.rows("_xhs_ingest_inbox")[0]["status"], "failed")

    def test_ack_loss_redelivery_is_duplicate_and_logs_never_expose_driver_error(self):
        self.run_worker(ack_fail=True)
        failure = next(event for event in self.events if isinstance(event, dict) and event.get("type") == "failed")
        self.assertEqual((failure["phase"], failure["outcome"], failure["database_outcome"]),
                         ("mq", "unknown", "committed"))
        self.assertTrue(failure["retryable"])
        self.assertEqual(self.conn.rows("_xhs_ingest_inbox")[0]["status"], "imported")
        worker = self.run_worker()
        self.assertEqual(worker.stats["duplicates"], 1)
        self.assertIn("acked", self.events)
        self.assertEqual(len(self.conn.rows("xhs_note")), 2)
        for event in self.events:
            if isinstance(event, dict): self.assertNotIn(SECRET, json.dumps(event, ensure_ascii=False))

    def test_malformed_message_is_saved_failed_and_requeued(self):
        self.run_worker(b"not-json")
        self.assertFalse(any(isinstance(e, tuple) and e[0] == "ack_attempt" for e in self.events))
        rows = self.conn.rows("_xhs_ingest_inbox")
        self.assertEqual(len(rows), 1)
        self.assertTrue(rows[0]["message_id"].startswith("invalid:"))
        self.assertEqual(rows[0]["status"], "failed")
        failure = next(event for event in self.events if isinstance(event, dict) and event.get("type") == "failed")
        self.assertEqual((failure["phase"], failure["outcome"], failure["database_outcome"]),
                         ("message", "message_retained", "not_written"))
        self.assertFalse(failure["retryable"])

    def test_parser_failure_preserves_full_message_id_and_reports_no_business_write(self):
        m = message("fixture-message-" + "a" * 230)
        m["targetApp"] = "fixture.unsupported.app"
        self.run_worker(core._encoded(m))
        failure = next(event for event in self.events if isinstance(event, dict) and event.get("type") == "failed")
        self.assertEqual(failure["message_id"], m["messageId"])
        self.assertEqual((failure["phase"], failure["outcome"], failure["database_outcome"]),
                         ("message", "message_retained", "not_written"))
        self.assertEqual(self.conn.rows("xhs_note"), [])

    def test_ambiguous_commit_reports_unknown_instead_of_claiming_rollback(self):
        self.conn.ambiguous_commit = True
        self.run_worker()
        failure = next(event for event in self.events if isinstance(event, dict) and event.get("type") == "failed")
        self.assertEqual((failure["phase"], failure["outcome"], failure["database_outcome"]),
                         ("database", "unknown", "unknown"))
        self.assertTrue(failure["retryable"])
        self.assertEqual(self.conn.rows("_xhs_ingest_inbox")[0]["status"], "imported")
        self.assertTrue(self.conn.rows("xhs_note"))

    def test_invalid_message_identifier_is_not_rendered_as_raw_payload(self):
        m = message()
        m["messageId"] = {"password": SECRET}
        self.run_worker(core._encoded(m))
        failure = next(event for event in self.events if isinstance(event, dict) and event.get("type") == "failed")
        self.assertEqual(failure["message_id"], "")
        self.assertNotIn(SECRET, json.dumps(failure))
        self.assertEqual((failure["phase"], failure["database_outcome"]), ("message", "not_written"))
        self.assertEqual(self.conn.rows("xhs_note"), [])


if __name__ == "__main__":
    unittest.main(verbosity=2)
