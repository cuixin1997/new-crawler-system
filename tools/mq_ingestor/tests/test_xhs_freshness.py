"""Field-version and collation regressions using empty in-memory tables only."""
from __future__ import annotations

import datetime as dt
import hashlib
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from test_xhs_store import Store
from xhs_fixtures import Connection
from xhs_store import KEYS


ZONE = dt.timezone(dt.timedelta(hours=8))
BASE = 1_800_000_000


def stamp(value):
    return dt.datetime.fromtimestamp(value, ZONE).replace(tzinfo=None)


def state_key(*values):
    raw = json.dumps(list(values), ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


class CaseInsensitiveConnection(Connection):
    """Model the audited case-insensitive natural-key equality, not MySQL locks."""
    def __init__(self):
        super().__init__()
        # All fixtures are freshly created in SQLite :memory:, verified empty
        # before changing their test-only collation. No filesystem/real DB exists.
        for table, key in KEYS.items():
            self.assert_empty(table)
            ddl = self.db.execute("SELECT sql FROM sqlite_master WHERE name=?", (table,)).fetchone()[0]
            for column in key:
                ddl = ddl.replace(f"`{column}` TEXT", f"`{column}` TEXT COLLATE NOCASE")
            self.db.execute("DROP TABLE `" + table + "`")
            self.db.execute(ddl)

    def assert_empty(self, table):
        if self.db.execute("SELECT COUNT(*) FROM `" + table + "`").fetchone()[0] != 0:
            raise AssertionError("Refusing to alter a nonempty fixture")


class XhsFreshnessTests(unittest.TestCase):
    def setUp(self):
        self.conn = Connection()
        self.store = Store(self.conn)
        self.store.preflight()
        self.addCleanup(self.conn.db.close)

    def use_case_insensitive_fixture(self):
        self.conn.db.close()
        self.conn = CaseInsensitiveConnection()
        self.store = Store(self.conn)
        self.store.preflight()
        self.addCleanup(self.conn.db.close)

    def seed_note(self, note_id="fixture-note", event_time=BASE + 300, **values):
        fields = {"note_id": note_id, "collect_time": stamp(event_time), **values}
        names = list(fields)
        self.conn.db.execute("INSERT INTO xhs_note (" + ",".join(names) + ") VALUES (" +
                             ",".join("?" for _ in names) + ")", tuple(
                                 value.isoformat(sep=" ") if isinstance(value, dt.datetime) else value
                                 for value in (fields[name] for name in names)))
        self.conn.db.commit()

    def seed_state(self, note_id, event_time, fields, quality=1):
        self.conn.db.execute("INSERT INTO _xhs_ingest_state "
                             "(table_name,record_key,event_time,quality,field_times) VALUES (?,?,?,?,?)",
                             ("xhs_note", state_key(note_id), event_time, quality, json.dumps(fields)))
        self.conn.db.commit()

    def write(self, note_id="fixture-note", event_time=BASE, quality=1, table="xhs_note", **values):
        row = {"note_id": note_id, "collect_time": stamp(event_time), **values}
        self.conn.begin()
        try:
            with self.conn.cursor() as cursor:
                changed = self.store._upsert(cursor, table, self.store._row(table, row), event_time, quality)
            self.conn.commit()
        except Exception:
            self.conn.rollback()
            raise
        return changed

    def note(self):
        return self.conn.rows("xhs_note")[0]

    def note_states(self):
        return [row for row in self.conn.rows("_xhs_ingest_state") if row["table_name"] == "xhs_note"]

    def test_two_old_sparse_then_rich_messages_cannot_regress_newer_legacy_values(self):
        self.seed_note(title="newer legacy", liked_count=88)
        self.write(event_time=BASE + 100)
        self.write(event_time=BASE + 200, title="older message", liked_count=1)
        self.assertEqual(self.note()["title"], "newer legacy")
        self.assertEqual(self.note()["liked_count"], 88)
        self.assertEqual(self.note()["collect_time"], stamp(BASE + 300).isoformat(sep=" "))
        times = json.loads(self.note_states()[0]["field_times"])
        self.assertEqual(times["title"], BASE + 300)
        self.assertEqual(times["liked_count"], BASE + 300)

    def test_existing_sparse_state_missing_field_times_is_protected_and_repaired(self):
        self.seed_note(title="existing title", liked_count=88)
        self.seed_state("fixture-note", BASE + 300, {"collect_time": BASE + 300})
        self.write(event_time=BASE + 200, title="older title", liked_count=1)
        self.assertEqual((self.note()["title"], self.note()["liked_count"]), ("existing title", 88))
        times = json.loads(self.note_states()[0]["field_times"])
        self.assertEqual((times["title"], times["liked_count"]), (BASE + 300, BASE + 300))
        self.write(event_time=BASE + 400, title="new title", liked_count=99)
        self.assertEqual((self.note()["title"], self.note()["liked_count"]), ("new title", 99))

    def test_zero_and_false_are_existing_values_with_time_protection(self):
        self.seed_note(liked_count=0, liked=False)
        self.seed_state("fixture-note", BASE + 300, {})
        self.write(event_time=BASE + 200, liked_count=9, liked=True)
        self.assertEqual((self.note()["liked_count"], self.note()["liked"]), (0, 0))
        times = json.loads(self.note_states()[0]["field_times"])
        self.assertEqual((times["liked_count"], times["liked"]), (BASE + 300, BASE + 300))

    def test_missing_null_or_empty_text_can_still_be_filled_by_older_message(self):
        for value in (None, ""):
            with self.subTest(existing=value):
                self.conn.db.execute("DELETE FROM xhs_note")
                self.conn.db.execute("DELETE FROM _xhs_ingest_state")
                self.conn.db.commit()
                self.seed_note(title="", content=value)
                self.seed_state("fixture-note", BASE + 300, {"collect_time": BASE + 300})
                self.write(event_time=BASE + 200, title="available title", content="available content")
                self.assertEqual((self.note()["title"], self.note()["content"]), ("available title", "available content"))
                self.assertEqual(self.note()["collect_time"], stamp(BASE + 300).isoformat(sep=" "))

    def test_known_field_times_allow_legitimate_partial_ordering(self):
        self.seed_note(title="older title", liked_count=88)
        self.seed_state("fixture-note", BASE + 300,
                        {"title": BASE + 100, "liked_count": BASE + 300, "collect_time": BASE + 300})
        self.write(event_time=BASE + 200, title="middle title", liked_count=1)
        self.assertEqual((self.note()["title"], self.note()["liked_count"]), ("middle title", 88))

    def test_older_complete_detail_still_upgrades_preview_without_reverting_counts(self):
        self.seed_note(title="preview", content="summary", liked_count=55, detail_fetched=0)
        self.seed_state("fixture-note", BASE + 300,
                        {"title": BASE + 300, "liked_count": BASE + 300, "collect_time": BASE + 300})
        self.write(event_time=BASE + 200, quality=2, title="full title", content="full body",
                   detail_fetched=True, liked_count=1)
        note = self.note()
        self.assertEqual((note["title"], note["content"], note["detail_fetched"], note["liked_count"]),
                         ("full title", "full body", 1, 55))

    def test_case_equivalent_id_uses_one_persisted_key_and_one_history(self):
        self.use_case_insensitive_fixture()
        self.write("CaseABC", BASE + 100, title="first")
        self.write("caseabc", BASE + 300, title="newest")
        self.write("CASEABC", BASE + 200, title="older")
        self.assertEqual(len(self.conn.rows("xhs_note")), 1)
        self.assertEqual((self.note()["note_id"], self.note()["title"]), ("CaseABC", "newest"))
        self.assertEqual(len(self.note_states()), 1)
        self.assertEqual(self.note_states()[0]["record_key"], state_key("CaseABC"))

    def test_reachable_preexisting_case_fork_merges_newer_field_history(self):
        self.use_case_insensitive_fixture()
        self.seed_note("CaseABC", title="newest", liked_count=88)
        self.seed_state("CaseABC", BASE + 100, {"title": BASE + 100, "liked_count": BASE + 100})
        self.seed_state("caseabc", BASE + 300, {"title": BASE + 300, "liked_count": BASE + 300})
        self.write("caseabc", BASE + 200, title="older", liked_count=1)
        self.assertEqual((self.note()["title"], self.note()["liked_count"]), ("newest", 88))
        self.assertEqual(len(self.note_states()), 1)
        self.assertEqual(self.note_states()[0]["record_key"], state_key("CaseABC"))
        self.assertEqual(json.loads(self.note_states()[0]["field_times"])["title"], BASE + 300)

    def test_hidden_preexisting_case_fork_is_guarded_by_persisted_row_clock(self):
        self.use_case_insensitive_fixture()
        self.seed_note("CaseABC", title="newest", liked_count=88)
        self.seed_state("CaseABC", BASE + 100, {"title": BASE + 100, "liked_count": BASE + 100})
        self.seed_state("caseabc", BASE + 300, {"title": BASE + 300, "liked_count": BASE + 300})
        self.write("CaseABC", BASE + 200, title="older", liked_count=1)
        self.assertEqual((self.note()["title"], self.note()["liked_count"]), ("newest", 88))
        canonical = next(row for row in self.note_states() if row["record_key"] == state_key("CaseABC"))
        self.assertEqual(json.loads(canonical["field_times"])["title"], BASE + 300)
        # Encountering the old alias later merges it without lowercasing IDs.
        self.write("caseabc", BASE + 400, title="latest")
        self.assertEqual((self.note()["note_id"], self.note()["title"]), ("CaseABC", "latest"))
        self.assertEqual(len(self.note_states()), 1)

    def test_alias_only_legacy_history_is_moved_to_stored_business_key(self):
        self.use_case_insensitive_fixture()
        self.seed_note("CaseABC", title="newest")
        self.seed_state("caseabc", BASE + 300, {"title": BASE + 300})
        self.write("caseabc", BASE + 200, title="older")
        self.assertEqual(self.note()["title"], "newest")
        self.assertEqual(len(self.note_states()), 1)
        self.assertEqual(self.note_states()[0]["record_key"], state_key("CaseABC"))

    def test_persisted_full_detail_quality_is_not_lost_to_incomplete_state(self):
        self.seed_note(title="full title", content="full body", detail_fetched=1, liked_count=55)
        self.seed_state("fixture-note", BASE + 300, {"title": BASE + 300}, quality=1)
        self.write(event_time=BASE + 400, quality=1, title="preview", content="short", liked_count=66)
        self.assertEqual((self.note()["title"], self.note()["content"], self.note()["liked_count"]),
                         ("full title", "full body", 66))
        self.assertEqual(self.note_states()[0]["quality"], 2)

    def test_case_canonicalization_also_applies_to_composite_source_key(self):
        self.use_case_insensitive_fixture()
        fields = {"task_id": 42, "task_code": "crawler_v2:42", "platform_code": "xhs",
                  "keyword": "fixture", "search_category": "A0002"}
        self.write("CaseABC", BASE + 100, table="xhs_note_source", title="first", **fields)
        self.write("caseabc", BASE + 300, table="xhs_note_source", title="latest", **fields)
        self.write("CASEABC", BASE + 200, table="xhs_note_source", title="older", **fields)
        rows = self.conn.rows("xhs_note_source")
        self.assertEqual((len(rows), rows[0]["note_id"], rows[0]["title"]), (1, "CaseABC", "latest"))
        states = self.conn.rows("_xhs_ingest_state")
        self.assertEqual((len(states), states[0]["record_key"]), (1, state_key("CaseABC", 42)))

    def test_case_sensitive_targets_keep_distinct_opaque_ids(self):
        self.write("CaseABC", BASE + 100, title="upper")
        self.write("caseabc", BASE + 200, title="lower")
        self.assertEqual(len(self.conn.rows("xhs_note")), 2)
        self.assertEqual(len(self.note_states()), 2)

    def test_history_merge_rolls_back_with_its_business_transaction(self):
        self.use_case_insensitive_fixture()
        self.seed_note("CaseABC", title="newest")
        self.seed_state("CaseABC", BASE + 100, {"title": BASE + 100})
        self.seed_state("caseabc", BASE + 300, {"title": BASE + 300})
        before = self.conn.rows("_xhs_ingest_state")
        self.conn.begin()
        with self.conn.cursor() as cursor:
            row = self.store._row("xhs_note", {"note_id": "caseabc", "title": "future",
                                                "collect_time": stamp(BASE + 400)})
            self.store._upsert(cursor, "xhs_note", row, BASE + 400, 1)
        self.conn.rollback()
        self.assertEqual(self.conn.rows("_xhs_ingest_state"), before)
        self.assertEqual(self.note()["title"], "newest")


if __name__ == "__main__":
    unittest.main()
