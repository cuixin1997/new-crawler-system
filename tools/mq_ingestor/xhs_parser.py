"""Pure, versioned Xiaohongshu response -> existing seven-table write plans.

No network, drivers, configuration files, clock, or database access occurs here.
Exceptions and warnings deliberately identify fields rather than payload values.
"""
from __future__ import annotations

import datetime as dt
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
import hashlib
import json
import re
from urllib.parse import urlsplit

try:
    from .core import IngestError
except ImportError:
    from core import IngestError

PARSER_VERSION = 1
XHS_TABLES = (
    "xhs_note", "xhs_note_detail", "xhs_note_source", "xhs_note_comment",
    "xhs_note_sub_comment", "xhs_user", "xhs_user_detail",
)
SEARCH = "api/sns/v10/search/notes"
IMAGEFEED = "api/sns/v1/note/imagefeed"
DETAIL = "api/sns/v1/note/detailfeed"
COMMENTS = "api/sns/v5/note/comment/list"
USER = "api/sns/v3/user/info"
POSTED = "api/sns/v4/note/user/posted"
_KINDS = {SEARCH: "search", IMAGEFEED: "imagefeed", DETAIL: "detailfeed",
          COMMENTS: "comments", USER: "user_info", POSTED: "posted"}
_MISSING = object()
_TZ = dt.timezone(dt.timedelta(hours=8))

# Snapshot of the approved target schema. Never infer arbitrary destination columns
# from payload keys. Text/JSON byte limits are checked before a plan is returned.
_COLUMNS = {
    "xhs_note": "note_id:v64 note_type:v16 title:v512 content:mediumtext xsec_token:v255 note_url:v512 image_urls:text cover_image_index:int video_duration:v32 video_info_v2:text liked_count:int collected_count:int comment_count:int shared_count:int nice_count:int view_count:int ip_location:v64 liked:bool niced:bool collected:bool sticky:bool is_goods_note:bool price:d10,2 has_music:bool click_score:d10,8 extract_text_enabled:bool last_update_time:bigint publish_time:datetime modify_time:datetime publish_date:v32 user_id:v64 detail_fetched:bool tag_info_json:v1024 geo_info_json:v1024 interaction_area_json:v1024 corner_tag_info_json:text at_user_list_json:text images_list_json:mediumtext note_attributes_json:text advanced_widgets_json:mediumtext widgets_context_json:text recommend_json:text user_json:text raw_json:mediumtext debug_info_str:v512 result_from:v64 collect_time:datetime",
    "xhs_note_detail": "note_id:v64 note_type:v16 title:v512 desc:mediumtext view_count:int ip_location:v64 liked_count:int collected_count:int comment_count:int shared_count:int last_update_time:bigint publish_time:datetime text_language_code:v16 share_code_flag:int api_upgrade:int countdown:bigint seeded_count:int seeded:bool use_water_color:bool has_related_goods:bool red_envelope_note:bool enable_co_produce:bool has_co_produce:bool sticky:bool enable_fls_bridge_cards:bool enable_fls_related_cards:bool in_censor:bool has_music:bool liked:bool collected:bool need_next_step:bool need_product_review:bool enable_brand_lottery:bool may_have_red_packet:bool user_id:v64 media_save_config_json:text feedback_info_json:text long_press_share_info_json:text share_info_json:text comment_prompt_config_json:text privacy_json:text content_trans_info_json:text mini_program_info_json:text qq_mini_program_info_json:text widgets_context_json:text user_json:text hash_tag_json:text topics_json:text images_list_json:mediumtext widgets_groups_json:text cooperate_binds_json:text foot_tags_json:text liked_users_json:text head_tags_json:text note_text_press_options_json:text function_switch_json:text ats_json:text collect_time:datetime",
    "xhs_note_source": "note_id:v64 task_id:int task_code:v64 platform_code:v32 node_id:int keyword:v128 demand_category:v64 search_category:v64 title:v255 collect_time:datetime",
    "xhs_note_comment": "comment_id:v64 note_id:v64 content:text like_count:int status:int comment_time:datetime ip_location:v64 comment_type:int show_type:v32 sub_comment_count:int score:int share_strategy:int translation_strategy:int track_id:v128 friend_liked_msg:v255 liked:bool collected:bool downvoted:bool hidden:bool relatable_to_note:bool user_id:v64 user_nickname:v255 user_red_id:v64 user_avatar:v512 user_json:text biz_label_json:text at_users_json:text show_tags_json:text show_tags_v2_json:text collect_time:datetime",
    "xhs_note_sub_comment": "sub_comment_id:v64 note_id:v64 parent_comment_id:v64 target_comment_id:v64 content:text like_count:int status:int comment_time:datetime ip_location:v64 comment_type:int show_type:v32 sub_comment_count:int score:int share_strategy:int translation_strategy:int track_id:v128 friend_liked_msg:v255 liked:bool collected:bool downvoted:bool hidden:bool relatable_to_note:bool user_id:v64 user_nickname:v255 user_red_id:v64 user_avatar:v512 user_json:text biz_label_json:text at_users_json:text show_tags_json:text show_tags_v2_json:text collect_time:datetime",
    "xhs_user": "user_id:v64 nickname:v255 red_id:v64 avatar_url:v512 followed:bool red_official_verified:bool red_official_verify_type:int show_red_official_verify_icon:bool track_duration:int huitun_anchor_id:v32 collect_time:datetime",
    "xhs_user_detail": "user_id:v64 nickname:v255 desc:v1024 gender:tinyint ip_location:v64 location:v128 red_id:v64 follows_count:int fans_count:int interaction_count:int liked_count:int note_count:int collected_notes_num:int level:v32 red_official_verified:bool red_official_verify_type:int avatar_url:v512 interactions_json:text tags_json:text note_num_stat_json:text raw_json:mediumtext collect_time:datetime",
}
_SCHEMA = {table: dict(pair.split(":", 1) for pair in spec.split())
           for table, spec in _COLUMNS.items()}
# Legacy JSON-bearing TEXT columns do not all use the *_json naming convention.
_STRUCTURED_TEXT_FIELDS = {("xhs_note", "video_info_v2")}


def _error(field, reason="类型或取值无效"):
    raise IngestError("小红书解析：" + field + " " + reason)


def _json(value):
    try:
        return json.dumps(value, ensure_ascii=False, allow_nan=False,
                          sort_keys=True, separators=(",", ":"))
    except (TypeError, ValueError, RecursionError, UnicodeError):
        _error("JSON", "包含不支持的值")


def _pick(obj, *keys):
    if not isinstance(obj, dict):
        return _MISSING
    for key in keys:
        if key in obj and obj[key] is not None:
            return obj[key]
    return _MISSING


def _text(value, field, limit=None, nonempty=False):
    if isinstance(value, (dict, list, bool)) or value is None:
        _error(field)
    text = str(value)
    try:
        text.encode("utf-8")
    except UnicodeError:
        _error(field, "含不可编码字符")
    if limit is not None and len(text) > limit:
        _error(field, "超过目标列字符长度")
    if nonempty and not text.strip():
        _error(field, "不能为空")
    return text


def _integer(value, field, minimum=-(2 ** 31), maximum=2 ** 31 - 1):
    if isinstance(value, bool):
        _error(field)
    try:
        # Counts in some API variants are display strings, e.g. 1.2万.
        text = str(value).strip()
        multiplier = Decimal(1)
        if text[-1:] in ("万", "w", "W"):
            multiplier, text = Decimal(10000), text[:-1]
        elif text[-1:] == "亿":
            multiplier, text = Decimal(100000000), text[:-1]
        number = Decimal(text) * multiplier
        if not number.is_finite() or number != number.to_integral_value():
            _error(field)
        if not minimum <= number <= maximum:
            _error(field, "超出目标列数值范围")
        number = int(number)
    except (ValueError, TypeError, InvalidOperation, OverflowError):
        _error(field)
    if not minimum <= number <= maximum:
        _error(field, "超出目标列数值范围")
    return number


def _seconds(value, field):
    if isinstance(value, bool) or isinstance(value, (dict, list)):
        _error(field)
    try:
        if isinstance(value, (int, float, Decimal)) or re.fullmatch(r"\d+(?:\.\d+)?", str(value)):
            number = Decimal(str(value))
            if not number.is_finite():
                _error(field)
            if number >= 100000000000:
                number /= 1000
            if not Decimal(-30610252800) <= number <= Decimal(253402271999):
                _error(field, "超出目标列时间范围")
            result = int(number)
        else:
            parsed = dt.datetime.fromisoformat(str(value).strip().replace("Z", "+00:00"))
            if parsed.tzinfo is None:
                parsed = parsed.replace(tzinfo=_TZ)
            result = int(parsed.timestamp())
        # MySQL DATETIME supports years 1000..9999; no server-local timezone.
        instant = dt.datetime.fromtimestamp(result, _TZ)
        if instant.year < 1000:
            _error(field)
        return result
    except (ValueError, TypeError, OverflowError, InvalidOperation, OSError):
        _error(field, "不是有效秒、毫秒或ISO时间")


def _datetime(value, field):
    return dt.datetime.fromtimestamp(_seconds(value, field), _TZ).strftime("%Y-%m-%d %H:%M:%S")


def _validate_row(table, row):
    for field, value in list(row.items()):
        kind = _SCHEMA[table][field]
        label = table + "." + field
        if kind == "datetime":
            row[field] = _datetime(value, label)
        elif kind in ("int", "bigint", "tinyint"):
            bits = {"int": 32, "bigint": 64, "tinyint": 8}[kind]
            row[field] = _integer(value, label, -(2 ** (bits - 1)), 2 ** (bits - 1) - 1)
        elif kind == "bool":
            if value in (True, 1, "1", "true"):
                row[field] = 1
            elif value in (False, 0, "0", "false"):
                row[field] = 0
            else:
                _error(label)
        elif kind.startswith("d"):
            precision, scale = (int(x) for x in kind[1:].split(","))
            try:
                number = Decimal(str(value))
                if not number.is_finite():
                    _error(label, "须为有限小数")
                limit = Decimal(10) ** (precision - scale)
                quantum = Decimal(10) ** -scale
                if number.copy_abs() >= limit:
                    _error(label, "超出DECIMAL(" + str(precision) + "," + str(scale) + ")可存范围")
                if table == "xhs_note" and field == "click_score":
                    # Ranking scores arrive as ordinary API floats. Normalize the
                    # column value; raw_json retains the unrounded source value.
                    number = number.quantize(quantum, rounding=ROUND_HALF_UP)
                    if number.copy_abs() >= limit:
                        _error(label, "舍入后超出DECIMAL(" + str(precision) + "," + str(scale) + ")可存范围")
                elif number != number.quantize(quantum):
                    _error(label, "超出目标列精度")
                row[field] = format(number, "f")
            except (ValueError, InvalidOperation):
                _error(label)
        else:
            row[field] = _text(value, label, int(kind[1:]) if kind.startswith("v") else None)
            if kind in ("text", "mediumtext"):
                limit = 65535 if kind == "text" else 16777215
                if len(row[field].encode("utf-8")) > limit:
                    _error(label, "超过目标列UTF-8字节长度")
    return row


def normalize_xhs_config(config):
    if not isinstance(config, dict):
        _error("配置", "须为对象")
    source_id = config.get("source_id", "crawler_v2")
    if not isinstance(source_id, str) or not re.fullmatch(r"[A-Za-z][A-Za-z0-9_-]{0,31}", source_id):
        _error("source_id", "须为1至32位ASCII字母、数字、下划线或短横线且字母开头")
    if config.get("timezone", "+08:00") != "+08:00":
        _error("timezone", "首版只支持+08:00以匹配目标库")
    images_format = config.get("image_urls_format", "preserve")
    if images_format not in ("preserve", "json", "newline"):
        _error("image_urls_format")
    raw_rules = config.get("business_rules", [])
    if not isinstance(raw_rules, list):
        _error("business_rules", "须为数组")
    rules, seen = [], set()
    for rule in raw_rules:
        if not isinstance(rule, dict):
            _error("business_rules", "每项须为对象")
        biz = _text(rule.get("biz_code"), "business_rules.biz_code", 64, True)
        if biz in seen:
            _error("business_rules.biz_code", "不能重复")
        seen.add(biz)
        rules.append({
            "biz_code": biz,
            "search_category": _text(rule.get("search_category", ""), "business_rules.search_category", 64, True),
            "demand_category": _text(rule.get("demand_category", ""), "business_rules.demand_category", 64),
            "node_id": _integer(rule.get("node_id", 0), "business_rules.node_id", 0),
        })
    return {"source_id": source_id, "timezone": "+08:00", "image_urls_format": images_format,
            "business_rules": sorted(rules, key=lambda item: item["biz_code"])}


def _copy(row, obj, mapping):
    for target, aliases in mapping.items():
        value = _pick(obj, *aliases)
        if value is not _MISSING:
            row[target] = value


def _direct(row, obj, table, exclude=()):
    for field in _SCHEMA[table]:
        if field in exclude or field.endswith("_json") or field == "collect_time":
            continue
        value = _pick(obj, field)
        if value is not _MISSING:
            row[field] = (_json(value) if (table, field) in _STRUCTURED_TEXT_FIELDS
                          and isinstance(value, (dict, list)) else value)


def _json_fields(row, obj, table, aliases=None):
    aliases = aliases or {}
    for field in _SCHEMA[table]:
        if not field.endswith("_json") or field == "raw_json":
            continue
        source_keys = (*aliases.get(field, (field[:-5],)), field)
        source_key = next((key for key in source_keys if key in obj and obj[key] is not None), None)
        value = obj[source_key] if source_key is not None else _MISSING
        if value is not _MISSING:
            if isinstance(value, str):
                try:
                    value = json.loads(value, parse_constant=lambda _value: (_ for _ in ()).throw(ValueError()))
                except (ValueError, RecursionError):
                    if source_key.endswith("_json"):
                        _error(field, "不是有效JSON文本")
            row[field] = _json(value)


def _avatar(user):
    value = _pick(user, "avatar_url", "avatar", "image", "imageb", "images")
    if isinstance(value, list):
        value = value[0] if value else _MISSING
    if isinstance(value, dict):
        value = _pick(value, "url", "url_default", "image")
    return value


class _Builder:
    def __init__(self, config, message, event_time):
        self.config, self.message, self.event_time = config, message, event_time
        self.rows, self.priorities, self.warnings = {}, {}, []
        self.index = {}
        self.preview_notes = False

    def add(self, table, row, key, priority=1):
        row = _validate_row(table, {**row, "collect_time": self.event_time})
        identity = tuple(row[k] for k in key)
        index_key = (table, identity)
        if index_key in self.index:
            # Duplicate cards may carry complementary actual fields.
            existing = self.index[index_key]
            if table == "xhs_note" and existing.get("detail_fetched") == 1 and row.get("detail_fetched") != 1:
                # A recommendation preview after a full card on the same page
                # can enrich absent fields, but cannot replace its detail.
                existing.update({field: value for field, value in row.items() if field not in existing})
            else:
                existing.update(row)
        else:
            self.rows.setdefault(table, []).append(row)
            self.index[index_key] = row
        self.priorities[table] = max(priority, self.priorities.get(table, 1))

    def user(self, obj, detail=False):
        if not isinstance(obj, dict):
            return _MISSING
        user_id = _pick(obj, "user_id", "userId", "userid", "uid", "id")
        if user_id is _MISSING or user_id == "":
            return _MISSING
        user_id = _text(user_id, "user_id", 64, True)
        row = {"user_id": user_id}
        _direct(row, obj, "xhs_user", ("user_id",))
        _copy(row, obj, {"nickname": ("nickname", "nick_name", "name"),
                         "red_id": ("red_id", "redId", "redid")})
        avatar = _avatar(obj)
        if avatar is not _MISSING:
            row["avatar_url"] = avatar
        self.add("xhs_user", row, ("user_id",), 2 if detail else 1)
        if detail:
            extra = {"user_id": user_id, "raw_json": _json(obj)}
            _direct(extra, obj, "xhs_user_detail", ("user_id",))
            _copy(extra, obj, {
                "nickname": ("nickname", "nick_name", "name"),
                "desc": ("desc", "description", "bio"),
                "red_id": ("red_id", "redId", "redid"),
                "follows_count": ("follows_count", "follows", "follow_count", "following_count"),
                "fans_count": ("fans_count", "fans", "follower_count"),
                "liked_count": ("liked_count",),
                "note_count": ("note_count", "notes", "notes_count"),
            })
            if avatar is not _MISSING:
                extra["avatar_url"] = avatar
            _json_fields(extra, obj, "xhs_user_detail")
            interactions = obj.get("interactions")
            if isinstance(interactions, list):
                stat_fields = {"fans": "fans_count", "follows": "follows_count",
                               "interaction": "interaction_count", "liked": "liked_count"}
                for stat in interactions:
                    if isinstance(stat, dict) and stat.get("type") in stat_fields and "count" in stat:
                        extra[stat_fields[stat["type"]]] = stat["count"]
            self.add("xhs_user_detail", extra, ("user_id",), 2)
        return user_id

    def note(self, item, detail=False):
        if not isinstance(item, dict):
            return None
        model = _pick(item, "model_type", "modelType")
        if model is not _MISSING and str(model).lower() not in ("note", "note_card", "notecard", "1"):
            return None
        container_keys = ("note_card", "noteCard", "note")
        card = _pick(item, *container_keys)
        recognized_container = isinstance(card, dict)
        if any(key in item for key in container_keys) and not recognized_container:
            _error("笔记容器", "类型无效")
        if not isinstance(card, dict):
            card = item
            # A bare generic item ID is not enough to identify a note card.
            if not detail and model is _MISSING and not any(k in card for k in ("note_id", "noteId", "title", "desc", "display_title", "type", "images_list", "user")):
                return None
        note_id = _pick(card, "note_id", "noteId", "id")
        if note_id is _MISSING or note_id == "":
            note_id = _pick(item, "note_id", "noteId", "id")
        if note_id is _MISSING or note_id == "":
            if recognized_container or model is not _MISSING:
                _error("note_id", "已识别笔记卡片但缺少有效ID")
            return None
        note_id = _text(note_id, "note_id", 64, True)
        if detail and not any(key in card and card[key] is not None for key in ("desc", "description", "content")):
            detail = False
            self.preview_notes = True
            warning = "详情接口包含未带正文的预览笔记，按列表稀疏字段处理"
            if warning not in self.warnings:
                self.warnings.append(warning)
        row = {"note_id": note_id, "raw_json": _json(card)}
        _direct(row, card, "xhs_note", ("note_id", "image_urls", "detail_fetched", "user_id"))
        _copy(row, card, {"note_type": ("note_type", "noteType", "type"),
                          "title": ("title", "display_title", "displayTitle"),
                          "content": ("desc", "description", "content"),
                          "publish_time": ("publish_time", "timestamp", "create_time", "createTime", "time"),
                          "modify_time": ("modify_time", "update_time", "updateTime"),
                          "comment_count": ("comment_count", "comments_count", "commentCount"),
                          "shared_count": ("shared_count", "share_count", "shareCount"),
                          "collected_count": ("collected_count", "collect_count", "collectedCount"),
                          "liked_count": ("liked_count", "like_count", "likedCount")})
        stats = _pick(card, "interact_info", "interactInfo")
        if isinstance(stats, dict):
            stats_row = {}
            _copy(stats_row, stats, {"liked_count": ("liked_count", "like_count", "likedCount"),
                                    "collected_count": ("collected_count", "collect_count", "collectedCount"),
                                    "comment_count": ("comment_count", "comments_count", "commentCount"),
                                    "shared_count": ("shared_count", "share_count", "shareCount"),
                                    "view_count": ("view_count", "viewCount")})
            for key, value in stats_row.items():
                row.setdefault(key, value)
        author = _pick(card, "user", "user_info", "userInfo")
        uid = self.user(author)
        if uid is not _MISSING:
            row["user_id"] = uid
        else:
            _copy(row, card, {"user_id": ("user_id", "userId")})
        json_aliases = {"images_list_json": ("images_list", "image_list", "imageList", "images"),
                        "advanced_widgets_json": ("advanced_widgets", "advanced_widgets_groups"),
                        "user_json": ("user", "user_info", "userInfo")}
        _json_fields(row, card, "xhs_note", json_aliases)
        images = _pick(card, *json_aliases["images_list_json"])
        if images is not _MISSING:
            if not isinstance(images, list):
                _error("images_list", "须为数组")
            if self.config["image_urls_format"] != "preserve":
                urls = []
                for image in images:
                    value = _pick(image, "url_default", "url", "url_size_large") if isinstance(image, dict) else image
                    if isinstance(value, str) and value not in urls:
                        urls.append(value)
                row["image_urls"] = (_json(urls) if self.config["image_urls_format"] == "json" else "\n".join(urls))
        if detail:
            row["detail_fetched"] = 1
        self.add("xhs_note", row, ("note_id",), 2 if detail else 1)
        if detail:
            extra = {k: v for k, v in row.items() if k in _SCHEMA["xhs_note_detail"]}
            if "content" in row:
                extra["desc"] = row["content"]
            _direct(extra, card, "xhs_note_detail", ("note_id", "user_id"))
            _json_fields(extra, card, "xhs_note_detail", json_aliases)
            self.add("xhs_note_detail", extra, ("note_id",), 2)
        return note_id

    def comments(self, items, fallback_note_id="", parent_id=""):
        for item in items:
            if not isinstance(item, dict):
                _error("comments[]", "须为对象")
            cid = _pick(item, "comment_id", "commentId", "id")
            if cid is _MISSING or cid == "":
                _error("comment_id", "缺失")
            note_id = _pick(item, "note_id", "noteId")
            note_id = fallback_note_id if note_id is _MISSING or note_id == "" else note_id
            if not note_id:
                _error("评论note_id", "缺失且无法从capture上下文恢复")
            explicit_parent = _pick(item, "parent_comment_id", "parentCommentId")
            parent = parent_id or (explicit_parent if explicit_parent is not _MISSING else "")
            table = "xhs_note_sub_comment" if parent else "xhs_note_comment"
            key = "sub_comment_id" if parent else "comment_id"
            row = {key: cid, "note_id": note_id}
            _direct(row, item, table, (key, "note_id", "parent_comment_id", "user_id"))
            _copy(row, item, {"content": ("content", "text"),
                              "like_count": ("like_count", "likeCount"),
                              "comment_time": ("comment_time", "create_time", "createTime", "time"),
                              "sub_comment_count": ("sub_comment_count", "subCommentCount"),
                              "target_comment_id": ("target_comment_id", "targetCommentId")} if parent else {
                              "content": ("content", "text"), "like_count": ("like_count", "likeCount"),
                              "comment_time": ("comment_time", "create_time", "createTime", "time"),
                              "sub_comment_count": ("sub_comment_count", "subCommentCount",)})
            if parent:
                row["parent_comment_id"] = parent
                target = _pick(item, "target_comment", "targetComment")
                if isinstance(target, dict):
                    _copy(row, target, {"target_comment_id": ("id", "comment_id", "commentId")})
            author = _pick(item, "user_info", "userInfo", "user")
            uid = self.user(author)
            if uid is not _MISSING:
                row["user_id"] = uid
            else:
                _copy(row, item, {"user_id": ("user_id", "userId")})
            if isinstance(author, dict):
                _copy(row, author, {"user_nickname": ("nickname", "nick_name", "name"),
                                    "user_red_id": ("red_id", "redId", "redid")})
                avatar = _avatar(author)
                if avatar is not _MISSING:
                    row["user_avatar"] = avatar
            _json_fields(row, item, table, {"user_json": ("user_info", "userInfo", "user")})
            self.add(table, row, (key,), 2)
            children = _pick(item, "sub_comments", "subComments", "sub_comment_list")
            if children is not _MISSING:
                if not isinstance(children, list):
                    _error("sub_comments", "须为数组")
                self.comments(children, str(note_id), str(cid))


def _endpoint(value):
    value = _text(value, "sourceEndpoint", 512, True).split("?", 1)[0].strip("/")
    if "://" in value:
        value = urlsplit(value).path.strip("/")
    for endpoint in _KINDS:
        if value == endpoint or value.endswith("/" + endpoint):
            return endpoint
    _error("sourceEndpoint", "不是受支持的六个接口")


def _array(obj, *keys):
    if isinstance(obj, list):
        return obj
    if not isinstance(obj, dict):
        _error("响应data", "缺少预期对象")
    for key in keys:
        if key in obj:
            if not isinstance(obj[key], list):
                _error("响应数组", "类型无效")
            return obj[key]
    _error("响应数组", "路径缺失")


def _context_note(message, data):
    value = _pick(data, "note_id", "noteId")
    if value is not _MISSING:
        return _text(value, "note_id", 64, True)
    # resourceId is normally a capture-page identity, never a bare note ID.
    for key in ("resourceId", "recordKey"):
        value = message.get(key)
        if isinstance(value, str):
            match = re.fullmatch(r"capture:note:([^:]{1,64}):[^:]+", value)
            if match:
                return match.group(1)
    return ""


def _business_code(value, field):
    if not isinstance(value, str):
        _error(field, "须为非空业务编码字符串")
    return _text(value, field, 64, True)


def _business_rule(biz_code, overrides):
    # The producer already carries the association key. Unknown business codes
    # retain their identity rather than borrowing another business's category.
    return overrides.get(biz_code, {"biz_code": biz_code, "search_category": biz_code})


def _sources(message):
    sources = message.get("sources", [])
    if not isinstance(sources, list):
        _error("sources", "须为数组")
    current_task = _integer(message.get("taskId"), "taskId", 1)
    current = {"sourceTaskId": current_task, "sourceBizCode": message.get("bizCode")}
    for source in sources:
        if not isinstance(source, dict):
            _error("sources[]", "须为对象")
        if _integer(source.get("sourceTaskId"), "sources.sourceTaskId", 1) == current_task:
            if source.get("sourceBizCode") != message.get("bizCode"):
                _error("sources", "当前任务来源业务与信封业务冲突")
            current.update(source)
    sources = [current] + sources
    result, seen = [], {}
    for source in sources:
        task = _integer(source.get("sourceTaskId"), "sources.sourceTaskId", 1)
        biz = _business_code(source.get("sourceBizCode"), "sources.sourceBizCode")
        keyword = _pick(source, "sourceWord")
        if keyword is _MISSING:
            keyword = ""
        keyword = _text(keyword, "sources.sourceWord", 128)
        if task in seen:
            if seen[task] != (biz, keyword):
                _error("sources", "同一来源任务存在冲突业务或关键词")
            continue
        seen[task] = (biz, keyword)
        result.append((task, biz, keyword))
    return result


def build_xhs_plan(message, config):
    config = normalize_xhs_config(config)
    if not isinstance(message, dict) or type(message.get("schemaVersion")) is not int or message.get("schemaVersion") != 1:
        _error("schemaVersion", "只支持1")
    if message.get("targetApp") != "com.xingin.xhs":
        _error("targetApp", "须为com.xingin.xhs")
    message_id = _text(message.get("messageId"), "messageId", 255, True)
    biz = _business_code(message.get("bizCode"), "bizCode")
    rules = {rule["biz_code"]: rule for rule in config["business_rules"]}
    used_biz_codes = {biz}
    endpoint = _endpoint(message.get("sourceEndpoint"))
    event_time = _seconds(message.get("createdAt"), "createdAt")
    response = message.get("data")
    if not isinstance(response, dict):
        _error("响应", "须为JSON对象")
    if "code" not in response and "success" not in response:
        _error("响应状态", "缺失")
    if ("code" in response and (isinstance(response["code"], bool) or response["code"] not in (0, "0"))
            or "success" in response and response["success"] is not True):
        _error("响应状态", "不是成功响应")
    if "data" not in response:
        _error("响应data", "路径缺失")
    data = response["data"]
    builder = _Builder(config, message, event_time)
    if message.get("sourcesTruncated"):
        _error("sourcesTruncated", "来源被截断，不能完整入库")
    context_note = _context_note(message, data)
    if endpoint == USER:
        if not isinstance(data, dict):
            _error("用户响应data", "须为对象")
        raw_user = data
        user = dict(data)
        nested = _pick(data, "user", "user_info", "userInfo", "basic_info", "basicInfo")
        if isinstance(nested, dict):
            user.update(nested)
        if builder.user(user, detail=True) is _MISSING:
            _error("用户user_id", "路径缺失")
        # Retain the complete recognized response data, including basic_info.
        builder.rows["xhs_user_detail"][0]["raw_json"] = _json(raw_user)
        _validate_row("xhs_user_detail", builder.rows["xhs_user_detail"][0])
    elif endpoint == COMMENTS:
        builder.comments(_array(data, "comments", "comment_list", "commentList", "list"), context_note)
    else:
        detail = endpoint in (IMAGEFEED, DETAIL)
        if endpoint in (SEARCH, POSTED):
            groups = [data]
            if isinstance(data, dict) and isinstance(data.get("note"), dict):
                # Keep the recognized wrapper so a malformed missing-ID note
                # still fails rather than becoming a filtered generic item.
                note_groups = [[{"note": data["note"]}]]
            else:
                note_groups = [_array(data, "items", "notes", "feeds", "list")]
        else:
            groups = data if isinstance(data, list) else [data]
            note_groups = []
            for group in groups:
                if not isinstance(group, dict):
                    _error("详情响应data[]", "须为对象")
                if isinstance(group.get("note"), dict):
                    note_groups.append([group["note"]])
                elif any(key in group for key in ("note_list", "noteList", "items", "notes", "feeds", "list")):
                    note_groups.append(_array(group, "note_list", "noteList", "items", "notes", "feeds", "list"))
                elif any(key in group for key in ("note_id", "noteId", "id")):
                    note_groups.append([group])
                elif any(key in group for key in ("comment_list", "commentList")):
                    note_groups.append([])
                else:
                    _error("详情笔记数组", "路径缺失")
        note_ids = []
        skipped = 0
        for items in note_groups:
            for item in items:
                note_id = builder.note(item, detail)
                if note_id:
                    if note_id not in note_ids:
                        note_ids.append(note_id)
                else:
                    skipped += 1
        if skipped:
            builder.warnings.append("已过滤非笔记或无有效笔记ID的卡片：" + str(skipped))
        if detail:
            for group in groups:
                if isinstance(group, dict) and any(key in group for key in ("comment_list", "commentList")):
                    builder.comments(_array(group, "comment_list", "commentList"),
                                     context_note or (note_ids[0] if len(note_ids) == 1 else ""))
        else:
            # Explicit page sources apply to every note, never by item-array index.
            source_rows = _sources(message)
            used_biz_codes.update(source_biz for _task, source_biz, _keyword in source_rows)
            for note_id in note_ids:
                for task, source_biz, keyword in source_rows:
                    rule = _business_rule(source_biz, rules)
                    builder.add("xhs_note_source", {
                        "note_id": note_id, "task_id": task,
                        "task_code": config["source_id"] + ":" + str(task),
                        "platform_code": "xhs", "keyword": keyword,
                        **{key: rule[key] for key in ("node_id", "demand_category") if key in rule},
                        "search_category": rule["search_category"],
                    }, ("note_id", "task_id"))
    effective_rules = [_business_rule(code, rules) for code in sorted(used_biz_codes)]
    hash_config = {**config, "business_rules": effective_rules}
    business_matches = [{"biz_code": rule["biz_code"], "search_category": rule["search_category"],
                         "demand_category": rule.get("demand_category"), "node_id": rule.get("node_id"),
                         "match_type": "override" if rule["biz_code"] in rules else "message_code"}
                        for rule in effective_rules]
    if builder.preview_notes and "xhs_note" in builder.priorities:
        # The table-level contract cannot describe mixed card quality. The store
        # may raise individual full rows using their explicit detail_fetched=1.
        builder.priorities["xhs_note"] = 1
    return {"parser_version": PARSER_VERSION,
            "profile_hash": hashlib.sha256(_json({"parser_version": PARSER_VERSION, "config": hash_config}).encode("utf-8")).hexdigest(),
            "kind": _KINDS[endpoint], "biz_code": biz, "message_id": message_id,
            "event_time": event_time, "rows": builder.rows,
            "business_matches": business_matches,
            "priorities": builder.priorities, "warnings": builder.warnings,
            "empty": not any(builder.rows.values())}
