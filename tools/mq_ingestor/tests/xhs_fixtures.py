"""Offline SQLite fixture from the seven XHS tables audited on 2026-10-23.

Only column types, nullability, default categories, and unique keys are retained.
No production records or connection configuration are used. SQLite models logical
transaction behavior; it does not prove MySQL locking, collations, or DDL support.
"""
import copy
import datetime
from decimal import Decimal
import re
import sqlite3


def _quote(name):
    if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", name):
        raise ValueError("Fixture identifier rejected")
    return '`' + name + '`'


class Cursor:
    """Small PyMySQL cursor adapter; only placeholders/row locks are translated."""
    def __init__(self, connection):
        self.connection = connection
        self.cursor = connection.db.cursor()

    def __enter__(self): return self
    def __exit__(self, *_): self.cursor.close()

    def execute(self, sql, params=()):
        self.connection.executed.append((sql, params))
        table = self.connection.fail_table
        if table and re.match(r"\s*(INSERT\s+INTO|UPDATE)\s+`?" + re.escape(table) + r"`?\b", sql, re.I):
            self.connection.fail_table = None
            raise RuntimeError("simulated mysql password=DO_NOT_LEAK_FIXTURE_SECRET connection fault")
        sql = re.sub(r"\s+FOR UPDATE\b", "", sql, flags=re.I).replace("%s", "?")
        values = tuple(value.isoformat(sep=" ") if isinstance(value, datetime.datetime)
                       else str(value) if isinstance(value, Decimal) else value for value in params)
        self.cursor.execute(sql, values)
        self.rowcount = self.cursor.rowcount
        self.lastrowid = self.cursor.lastrowid
        return self.rowcount

    @staticmethod
    def _row(row):
        if row is None: return None
        result = dict(row)
        # PyMySQL returns DATETIME values as datetime objects. Model that here
        # so identical timestamps do not falsely count as changed business rows.
        for name in ("collect_time", "create_time", "update_time", "publish_time", "modify_time", "comment_time"):
            value = result.get(name)
            if isinstance(value, str):
                try: result[name] = datetime.datetime.fromisoformat(value)
                except ValueError: pass
        return result

    def fetchall(self): return [self._row(row) for row in self.cursor.fetchall()]
    def fetchone(self):
        return self._row(self.cursor.fetchone())


class Connection:
    def __init__(self, events=None):
        # The production worker serializes DB calls in a dedicated executor.
        self.db = sqlite3.connect(":memory:", check_same_thread=False)
        self.db.row_factory = sqlite3.Row
        self.events = events if events is not None else []
        self.executed = []
        self.fail_table = None
        self.fail_commit = False
        self.ambiguous_commit = False
        for name, meta in TABLE_META.items():
            columns, auto = [], None
            for col in meta["columns"]:
                part = _quote(col["name"])
                if col["auto_increment"]:
                    part += " INTEGER PRIMARY KEY AUTOINCREMENT"
                    auto = col["name"]
                else:
                    typ = col["type"].lower()
                    part += " INTEGER" if "int" in typ else " NUMERIC" if "decimal" in typ else " TEXT"
                    if not col["nullable"]: part += " NOT NULL"
                    default = col["default"]
                    if default is not None:
                        if default == "CURRENT_TIMESTAMP": part += " DEFAULT CURRENT_TIMESTAMP"
                        elif isinstance(default, int): part += " DEFAULT " + str(default)
                        else: part += " DEFAULT '" + str(default).replace("'", "''") + "'"
                columns.append(part)
            for key in meta["unique_keys"]:
                if key == [auto]: continue
                columns.append("UNIQUE (" + ",".join(_quote(c) for c in key) + ")")
            self.db.execute("CREATE TABLE " + _quote(name) + " (" + ",".join(columns) + ")")
        self.db.executescript("""
            CREATE TABLE _xhs_ingest_inbox (
              source_id TEXT NOT NULL, message_id TEXT NOT NULL,payload_hash TEXT NOT NULL,
              profile_hash TEXT NOT NULL,queue_name TEXT NOT NULL,status TEXT NOT NULL,
              row_count INTEGER NOT NULL DEFAULT 0,table_counts TEXT NOT NULL DEFAULT '{}',
              body BLOB NOT NULL,error TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL,
              updated_at INTEGER NOT NULL,PRIMARY KEY(source_id,message_id));
            CREATE TABLE _xhs_ingest_state (
              table_name TEXT NOT NULL,record_key TEXT NOT NULL,event_time INTEGER NOT NULL,
              quality INTEGER NOT NULL,field_times TEXT NOT NULL DEFAULT '{}',
              PRIMARY KEY(table_name,record_key));
        """)

    def begin(self): self.events.append("begin"); self.db.execute("BEGIN")
    def cursor(self): return Cursor(self)
    def commit(self):
        self.events.append("commit_attempt")
        if self.fail_commit:
            self.fail_commit = False
            raise RuntimeError("simulated mysql password=DO_NOT_LEAK_FIXTURE_SECRET commit fault")
        self.db.commit()
        self.events.append("committed")
        if self.ambiguous_commit:
            self.ambiguous_commit = False
            raise RuntimeError("simulated commit reply lost after durable commit")
    def rollback(self): self.events.append("rollback"); self.db.rollback()
    def close(self): self.events.append("connection_closed")

    def rows(self, table):
        return [dict(row) for row in self.db.execute("SELECT * FROM " + _quote(table))]

    def schema(self, table):
        meta = TABLE_META[table] if table in TABLE_META else METADATA_META[table]
        return copy.deepcopy(meta["columns"]), copy.deepcopy(meta["unique_keys"])


def _metadata_column(name, typ, primary=False, default=None):
    return {"name": name, "type": typ, "nullable": False, "default": default,
            "generated": False, "auto_increment": False, "primary": primary}


METADATA_META = {
    "_xhs_ingest_inbox": {"columns": [
        _metadata_column("source_id", "varchar(64)", True),
        _metadata_column("message_id", "varchar(255)", True),
        _metadata_column("payload_hash", "char(64)"),
        _metadata_column("profile_hash", "char(64)"),
        _metadata_column("queue_name", "varchar(255)"),
        _metadata_column("status", "varchar(16)"),
        _metadata_column("row_count", "bigint", default=0),
        _metadata_column("table_counts", "text"),
        _metadata_column("body", "longblob"),
        _metadata_column("error", "varchar(1000)", default=""),
        _metadata_column("created_at", "bigint"),
        _metadata_column("updated_at", "bigint"),
    ], "unique_keys": [["source_id", "message_id"]]},
    "_xhs_ingest_state": {"columns": [
        _metadata_column("table_name", "varchar(64)", True),
        _metadata_column("record_key", "char(64)", True),
        _metadata_column("event_time", "bigint"),
        _metadata_column("quality", "int"),
        _metadata_column("field_times", "longtext"),
    ], "unique_keys": [["table_name", "record_key"]]},
}

TABLE_META = {
    'xhs_note': {"columns": [
        {'name': 'id', 'type': 'bigint unsigned', 'nullable': False, 'default': None, 'generated': True, 'auto_increment': True, 'primary': True},
        {'name': 'note_id', 'type': 'varchar(64)', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'note_type', 'type': 'varchar(16)', 'nullable': False, 'default': 'normal', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'title', 'type': 'varchar(512)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'content', 'type': 'mediumtext', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'xsec_token', 'type': 'varchar(255)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'note_url', 'type': 'varchar(512)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'image_urls', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'cover_image_index', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'video_duration', 'type': 'varchar(32)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'video_info_v2', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'liked_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collected_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'comment_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'shared_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'nice_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'view_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'ip_location', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'liked', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'niced', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collected', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'sticky', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'is_goods_note', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'price', 'type': 'decimal(10,2)', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'has_music', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'click_score', 'type': 'decimal(10,8)', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'extract_text_enabled', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'last_update_time', 'type': 'bigint', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'publish_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'modify_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'publish_date', 'type': 'varchar(32)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_id', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'detail_fetched', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'tag_info_json', 'type': 'varchar(1024)', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'geo_info_json', 'type': 'varchar(1024)', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'interaction_area_json', 'type': 'varchar(1024)', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'corner_tag_info_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'at_user_list_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'images_list_json', 'type': 'mediumtext', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'note_attributes_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'advanced_widgets_json', 'type': 'mediumtext', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'widgets_context_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'recommend_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'raw_json', 'type': 'mediumtext', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'debug_info_str', 'type': 'varchar(512)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'result_from', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collect_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'create_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'update_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
    ], "unique_keys": [['id'], ['note_id']]},
    'xhs_note_comment': {"columns": [
        {'name': 'comment_id', 'type': 'varchar(64)', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': True},
        {'name': 'note_id', 'type': 'varchar(64)', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'content', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'like_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'status', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'comment_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'ip_location', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'comment_type', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'show_type', 'type': 'varchar(32)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'sub_comment_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'score', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'share_strategy', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'translation_strategy', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'track_id', 'type': 'varchar(128)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'friend_liked_msg', 'type': 'varchar(255)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'liked', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collected', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'downvoted', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'hidden', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'relatable_to_note', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_id', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_nickname', 'type': 'varchar(255)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_red_id', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_avatar', 'type': 'varchar(512)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'biz_label_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'at_users_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'show_tags_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'show_tags_v2_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collect_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'create_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'update_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
    ], "unique_keys": [['comment_id']]},
    'xhs_note_detail': {"columns": [
        {'name': 'note_id', 'type': 'varchar(64)', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': True},
        {'name': 'note_type', 'type': 'varchar(16)', 'nullable': False, 'default': 'normal', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'title', 'type': 'varchar(512)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'desc', 'type': 'mediumtext', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'view_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'ip_location', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'liked_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collected_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'comment_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'shared_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'last_update_time', 'type': 'bigint', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'publish_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'text_language_code', 'type': 'varchar(16)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'share_code_flag', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'api_upgrade', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'countdown', 'type': 'bigint', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'seeded_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'seeded', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'use_water_color', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'has_related_goods', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'red_envelope_note', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'enable_co_produce', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'has_co_produce', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'sticky', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'enable_fls_bridge_cards', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'enable_fls_related_cards', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'in_censor', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'has_music', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'liked', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collected', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'need_next_step', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'need_product_review', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'enable_brand_lottery', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'may_have_red_packet', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_id', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'media_save_config_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'feedback_info_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'long_press_share_info_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'share_info_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'comment_prompt_config_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'privacy_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'content_trans_info_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'mini_program_info_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'qq_mini_program_info_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'widgets_context_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'hash_tag_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'topics_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'images_list_json', 'type': 'mediumtext', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'widgets_groups_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'cooperate_binds_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'foot_tags_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'liked_users_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'head_tags_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'note_text_press_options_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'function_switch_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'ats_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collect_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'create_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'update_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
    ], "unique_keys": [['note_id']]},
    'xhs_note_source': {"columns": [
        {'name': 'id', 'type': 'bigint unsigned', 'nullable': False, 'default': None, 'generated': True, 'auto_increment': True, 'primary': True},
        {'name': 'note_id', 'type': 'varchar(64)', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'task_id', 'type': 'int', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'task_code', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'platform_code', 'type': 'varchar(32)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'node_id', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'keyword', 'type': 'varchar(128)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'demand_category', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'search_category', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'title', 'type': 'varchar(255)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collect_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'create_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'update_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
    ], "unique_keys": [['id'], ['note_id', 'task_id']]},
    'xhs_note_sub_comment': {"columns": [
        {'name': 'sub_comment_id', 'type': 'varchar(64)', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': True},
        {'name': 'note_id', 'type': 'varchar(64)', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'parent_comment_id', 'type': 'varchar(64)', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'target_comment_id', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'content', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'like_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'status', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'comment_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'ip_location', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'comment_type', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'show_type', 'type': 'varchar(32)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'sub_comment_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'score', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'share_strategy', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'translation_strategy', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'track_id', 'type': 'varchar(128)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'friend_liked_msg', 'type': 'varchar(255)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'liked', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collected', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'downvoted', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'hidden', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'relatable_to_note', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_id', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_nickname', 'type': 'varchar(255)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_red_id', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_avatar', 'type': 'varchar(512)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'user_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'biz_label_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'at_users_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'show_tags_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'show_tags_v2_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collect_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'create_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'update_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
    ], "unique_keys": [['sub_comment_id']]},
    'xhs_user': {"columns": [
        {'name': 'id', 'type': 'bigint unsigned', 'nullable': False, 'default': None, 'generated': True, 'auto_increment': True, 'primary': True},
        {'name': 'user_id', 'type': 'varchar(64)', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'nickname', 'type': 'varchar(255)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'red_id', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'avatar_url', 'type': 'varchar(512)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'followed', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'red_official_verified', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'red_official_verify_type', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'show_red_official_verify_icon', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'track_duration', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collect_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'create_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'update_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'huitun_anchor_id', 'type': 'varchar(32)', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
    ], "unique_keys": [['id'], ['user_id']]},
    'xhs_user_detail': {"columns": [
        {'name': 'user_id', 'type': 'varchar(64)', 'nullable': False, 'default': None, 'generated': False, 'auto_increment': False, 'primary': True},
        {'name': 'nickname', 'type': 'varchar(255)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'desc', 'type': 'varchar(1024)', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'gender', 'type': 'tinyint', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'ip_location', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'location', 'type': 'varchar(128)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'red_id', 'type': 'varchar(64)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'follows_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'fans_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'interaction_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'liked_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'note_count', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collected_notes_num', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'level', 'type': 'varchar(32)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'red_official_verified', 'type': 'tinyint(1)', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'red_official_verify_type', 'type': 'int', 'nullable': False, 'default': 0, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'avatar_url', 'type': 'varchar(512)', 'nullable': False, 'default': '', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'interactions_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'tags_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'note_num_stat_json', 'type': 'text', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'raw_json', 'type': 'mediumtext', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'collect_time', 'type': 'datetime', 'nullable': True, 'default': None, 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'create_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
        {'name': 'update_time', 'type': 'datetime', 'nullable': False, 'default': 'CURRENT_TIMESTAMP', 'generated': False, 'auto_increment': False, 'primary': False},
    ], "unique_keys": [['user_id']]},
}
