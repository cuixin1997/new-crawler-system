"""Pure synthetic regressions; no drivers, credentials, sockets or databases."""
import copy
import datetime as dt
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import xhs_parser as parser
from core import IngestError


def config(*extra_rules):
    return {"source_id": "crawler_v2", "timezone": "+08:00", "image_urls_format": "preserve",
            "business_rules": [{"biz_code": "A0002", "search_category": "A0002",
                                "demand_category": "客餐厅", "node_id": 0}, *extra_rules]}


def message(endpoint=parser.SEARCH, data=None, **changes):
    if data is None:
        data = {"items": [{"model_type": "note", "note": {"id": "n1", "title": "中文笔记"}}]}
    result = {"schemaVersion": 1, "messageId": "synthetic-message", "taskId": 42,
              "bizCode": "A0002", "targetApp": "com.xingin.xhs", "createdAt": 1792702800,
              "sourceEndpoint": "so.xiaohongshu.com/" + endpoint,
              "resourceId": "capture:search:page:hash", "sourcesTruncated": False,
              "sources": [{"sourceTaskId": 42, "sourceBizCode": "A0002", "sourceWord": "沙发"}],
              "data": {"code": 0, "success": True, "data": data}}
    result.update(changes)
    return result


def plan(msg=None, cfg=None):
    return parser.build_xhs_plan(msg if msg is not None else message(),
                                 cfg if cfg is not None else config())


class XhsParserTests(unittest.TestCase):
    def test_actual_search_shape_twenty_cards_thirteen_unique_notes(self):
        notes = [{"model_type": "note", "note": {
            "id": "n" + str(index), "title": "笔记" + str(index),
            "desc": "正文", "liked_count": index,
            "user": {"userid": "u" + str(index), "nickname": "昵称"},
            "images_list": [{"url": "https://example.invalid/1.jpg"}],
        }} for index in range(13)]
        items = notes + [copy.deepcopy(notes[0]), copy.deepcopy(notes[1]),
                         {"model_type": "user", "id": "not-a-note", "user": {"id": "u"}},
                         {"model_type": "query", "id": "recommendation"},
                         {"model_type": "ad", "note": {"id": "advert"}},
                         {"id": "widget"}, None]
        result = plan(message(data={"items": items}))
        self.assertEqual(20, len(items))
        self.assertEqual(13, len(result["rows"]["xhs_note"]))
        self.assertEqual(13, len(result["rows"]["xhs_note_source"]))
        self.assertEqual(13, len(result["rows"]["xhs_user"]))
        self.assertEqual(1, result["priorities"]["xhs_note"])
        self.assertNotIn("capture:search:page:hash", [row["note_id"] for row in result["rows"]["xhs_note"]])
        self.assertEqual(1, len(result["warnings"]))

    def test_note_card_aliases(self):
        result = plan(message(data={"items": [
            {"note_card": {"note_id": "n1"}}, {"noteCard": {"noteId": "n2"}},
            {"note": {"id": "n3"}}, {"note_id": "n4"},
        ]}))
        self.assertEqual(["n1", "n2", "n3", "n4"], [row["note_id"] for row in result["rows"]["xhs_note"]])

    def test_note_wrapper_id_fallback_preserves_valid_cards(self):
        items = [{"id": "n1", "model_type": "note", "note_card": {"title": "卡片标题"}},
                 {"note_id": "n2", "noteCard": {"title": "第二张卡片"}},
                 {"noteId": "n3", "note": {"title": "第三张卡片"}}]
        result = plan(message(data={"items": items}))
        self.assertFalse(result["empty"])
        self.assertEqual(["n1", "n2", "n3"], [row["note_id"] for row in result["rows"]["xhs_note"]])
        self.assertEqual(3, len(result["rows"]["xhs_note_source"]))

    def test_recognized_malformed_note_cannot_be_acknowledged_as_empty(self):
        for item in ({"model_type": "note", "note_card": {"title": "缺ID"}},
                     {"noteCard": {}}, {"model_type": "note", "title": "缺ID"},
                     {"note": None}, {"note_card": "invalid"}):
            with self.subTest(item=item), self.assertRaises(IngestError):
                plan(message(data={"items": [item]}))
        result = plan(message(data={"items": [{"model_type": "ad", "note": {"title": "广告"}}]}))
        self.assertTrue(result["empty"])
        self.assertEqual(1, len(result["warnings"]))

    def test_legitimate_empty_tail_is_distinct_from_missing_path(self):
        result = plan(message(data={"items": []}))
        self.assertTrue(result["empty"])
        self.assertEqual({}, result["rows"])
        with self.assertRaisesRegex(IngestError, "路径缺失"):
            plan(message(data={"unexpected": []}))

    def test_search_and_posted_accept_direct_data_arrays(self):
        for endpoint in (parser.SEARCH, parser.POSTED):
            with self.subTest(endpoint=endpoint):
                result = plan(message(endpoint, [{"note_id": "n-direct", "title": "直接数组"}]))
                self.assertEqual("n-direct", result["rows"]["xhs_note"][0]["note_id"])
                self.assertTrue(plan(message(endpoint, []))["empty"])

    def test_search_and_posted_accept_single_data_note(self):
        for endpoint in (parser.SEARCH, parser.POSTED):
            with self.subTest(endpoint=endpoint):
                result = plan(message(endpoint, {"note": {"id": "n-single", "title": "单条笔记"}}))
                self.assertEqual("n-single", result["rows"]["xhs_note"][0]["note_id"])
                with self.assertRaisesRegex(IngestError, "有效ID"):
                    plan(message(endpoint, {"note": {"title": "缺ID"}}))

    def test_comments_accept_direct_data_array_with_capture_context(self):
        result = plan(message(parser.COMMENTS, [{"id": "c-array", "content": "数组评论"}],
                              resourceId="capture:note:n-direct:abcdef"))
        self.assertEqual(("c-array", "n-direct"), tuple(result["rows"]["xhs_note_comment"][0][k]
                                                     for k in ("comment_id", "note_id")))
        self.assertTrue(plan(message(parser.COMMENTS, []))["empty"])

    def test_unknown_business_does_not_rewrite_historical_code(self):
        msg = message(bizCode="xhs_sofa", sources=[{"sourceTaskId": 42, "sourceBizCode": "xhs_sofa", "sourceWord": "沙发"}])
        result = plan(msg)
        self.assertEqual("xhs_sofa", result["rows"]["xhs_note_source"][0]["search_category"])
        self.assertEqual("message_code", result["business_matches"][0]["match_type"])
        cfg = config({"biz_code": "xhs_sofa", "search_category": "A0002", "demand_category": "客餐厅", "node_id": 0})
        result = plan(msg, cfg)
        self.assertEqual("xhs_sofa", result["biz_code"])
        self.assertEqual("A0002", result["rows"]["xhs_note_source"][0]["search_category"])
        self.assertEqual("override", result["business_matches"][0]["match_type"])

    def test_multiple_business_sources_apply_to_every_note(self):
        other = {"biz_code": "B0001", "search_category": "家具", "demand_category": "卧室", "node_id": 3}
        msg = message(data={"items": [{"note": {"id": "n1"}}, {"note": {"id": "n2"}}]}, sources=[
            {"sourceTaskId": 42, "sourceBizCode": "A0002", "sourceWord": "沙发"},
            {"sourceTaskId": 43, "sourceBizCode": "B0001", "sourceWord": "床"},
        ])
        rows = plan(msg, config(other))["rows"]["xhs_note_source"]
        self.assertEqual(4, len(rows))
        self.assertEqual({("n1", 42), ("n1", 43), ("n2", 42), ("n2", 43)}, {(r["note_id"], r["task_id"]) for r in rows})
        self.assertEqual({"crawler_v2:42", "crawler_v2:43"}, {r["task_code"] for r in rows})
        self.assertEqual({"A0002", "家具"}, {r["search_category"] for r in rows})

    def test_unconfigured_source_business_is_identified_even_in_empty_page(self):
        msg = message(data={"items": []}, sources=[{"sourceTaskId": 77, "sourceBizCode": "UNCONFIGURED"}])
        result = plan(msg)
        self.assertTrue(result["empty"])
        matches = {item["biz_code"]: item for item in result["business_matches"]}
        self.assertEqual("UNCONFIGURED", matches["UNCONFIGURED"]["search_category"])
        self.assertEqual("message_code", matches["UNCONFIGURED"]["match_type"])

    def test_empty_configuration_automatically_associates_each_business_with_every_note(self):
        msg = message(data={"items": [{"note": {"id": "n1"}}, {"note": {"id": "n2"}}]}, sources=[
            {"sourceTaskId": 42, "sourceBizCode": "A0002", "sourceWord": "沙发"},
            {"sourceTaskId": 43, "sourceBizCode": "NEW_BUSINESS", "sourceWord": "床"},
        ])
        result = plan(msg, {})
        rows = result["rows"]["xhs_note_source"]
        self.assertEqual({("n1", 42), ("n1", 43), ("n2", 42), ("n2", 43)},
                         {(row["note_id"], row["task_id"]) for row in rows})
        self.assertEqual({"A0002", "NEW_BUSINESS"}, {row["search_category"] for row in rows})
        self.assertEqual({"沙发", "床"}, {row["keyword"] for row in rows})
        self.assertTrue(all("demand_category" not in row and "node_id" not in row for row in rows))
        self.assertEqual([
            {"biz_code": "A0002", "search_category": "A0002", "demand_category": None,
             "node_id": None, "match_type": "message_code"},
            {"biz_code": "NEW_BUSINESS", "search_category": "NEW_BUSINESS", "demand_category": None,
             "node_id": None, "match_type": "message_code"}], result["business_matches"])

    def test_missing_or_invalid_business_codes_are_rejected_without_mapping_configuration(self):
        for code in (None, "", "  ", "x" * 65, 123, True, {"code": "A0002"}):
            with self.subTest(code_type=type(code).__name__), self.assertRaisesRegex(IngestError, "bizCode"):
                plan(message(bizCode=code), {})
            with self.subTest(source_code_type=type(code).__name__), self.assertRaisesRegex(IngestError, "sourceBizCode"):
                plan(message(data={"items": []}, sources=[{"sourceTaskId": 77, "sourceBizCode": code}]), {})

    def test_automatic_and_explicit_businesses_can_share_a_page(self):
        msg = message(sources=[{"sourceTaskId": 42, "sourceBizCode": "A0002", "sourceWord": "沙发"},
                               {"sourceTaskId": 43, "sourceBizCode": "NEW", "sourceWord": "床"}])
        result = plan(msg)
        rows = {row["task_id"]: row for row in result["rows"]["xhs_note_source"]}
        self.assertEqual(("客餐厅", 0), (rows[42]["demand_category"], rows[42]["node_id"]))
        self.assertNotIn("demand_category", rows[43])
        self.assertNotIn("node_id", rows[43])
        self.assertEqual({"override", "message_code"}, {item["match_type"] for item in result["business_matches"]})

    def test_automatic_business_hash_ignores_unrelated_overrides(self):
        base = plan(cfg={})["profile_hash"]
        other = {"business_rules": [{"biz_code": "UNUSED", "search_category": "other"}]}
        self.assertEqual(base, plan(cfg=other)["profile_hash"])

    def test_existing_explicit_only_profile_hash_is_compatible_with_previous_parser(self):
        # Captured from the original explicit-only parser before automatic matching.
        self.assertEqual("90fbc4e0162640174882f5752daad4158da10153311cf024f58f0c0413778e4c",
                         plan()["profile_hash"])

    def test_source_without_task_id_or_conflicting_current_biz_is_rejected(self):
        for sources in ([{"sourceBizCode": "A0002"}],
                        [{"sourceTaskId": 42, "sourceBizCode": "B0001"}]):
            with self.subTest(sources=sources), self.assertRaises(IngestError):
                plan(message(sources=sources))

    def test_current_task_is_retained_when_sources_only_lists_another_task(self):
        msg = message(sources=[{"sourceTaskId": 44, "sourceBizCode": "A0002", "sourceWord": "椅子"}])
        rows = plan(msg)["rows"]["xhs_note_source"]
        self.assertEqual({42, 44}, {row["task_id"] for row in rows})

    def test_response_status_and_structure_validation(self):
        for response in ({"code": -100, "success": True, "data": {"items": []}},
                         {"code": 0, "success": False, "data": {"items": []}},
                         {"data": {"items": []}}, {"code": 0},
                         {"code": False, "data": {"items": []}},
                         {"code": 0, "data": {"items": {}}}):
            with self.subTest(response=response), self.assertRaises(IngestError):
                msg = message()
                msg["data"] = response
                plan(msg)

    def test_envelope_validation(self):
        for changes in ({"schemaVersion": True}, {"schemaVersion": 2}, {"targetApp": "other.app"},
                        {"messageId": ""}, {"createdAt": None}, {"sourceEndpoint": "api/unknown"},
                        {"sourcesTruncated": True}, {"taskId": 0}):
            with self.subTest(changes=changes), self.assertRaises(IngestError):
                plan(message(**changes))

    def test_detail_fills_both_note_tables_without_search_source(self):
        msg = message(parser.IMAGEFEED, [{"note_list": [{"id": "n1", "title": "详情", "desc": "完整正文",
                        "liked_count": 7, "user": {"id": "u1", "nickname": "作者"},
                        "share_info": {"url": "https://example.invalid/n1"}, "has_related_goods": False}]}])
        result = plan(msg)
        self.assertEqual("完整正文", result["rows"]["xhs_note"][0]["content"])
        self.assertEqual("完整正文", result["rows"]["xhs_note_detail"][0]["desc"])
        self.assertEqual(1, result["rows"]["xhs_note"][0]["detail_fetched"])
        self.assertEqual(0, result["rows"]["xhs_note_detail"][0]["has_related_goods"])
        self.assertEqual(2, result["priorities"]["xhs_note"])
        self.assertNotIn("xhs_note_source", result["rows"])

    def test_detailfeed_empty_and_nested_note(self):
        self.assertTrue(plan(message(parser.DETAIL, {"items": []}))["empty"])
        result = plan(message(parser.DETAIL, {"note": {"id": "n1", "title": "详情", "desc": ""}}))
        self.assertEqual("n1", result["rows"]["xhs_note_detail"][0]["note_id"])

    def test_detail_preview_does_not_mark_body_fetched(self):
        result = plan(message(parser.IMAGEFEED, [{"note_list": [{"id": "n1", "title": "预览"}]}]))
        self.assertNotIn("xhs_note_detail", result["rows"])
        self.assertNotIn("detail_fetched", result["rows"]["xhs_note"][0])
        self.assertEqual(1, result["priorities"]["xhs_note"])
        self.assertEqual(1, len(result["warnings"]))
        full = plan(message(parser.IMAGEFEED, [{"note_list": [{"id": "n1", "title": "无正文", "desc": ""}]}]))
        self.assertEqual(1, full["rows"]["xhs_note"][0]["detail_fetched"])
        self.assertEqual(2, full["priorities"]["xhs_note"])

    def test_mixed_full_detail_and_preview_preserves_per_row_detail_flag(self):
        result = plan(message(parser.IMAGEFEED, [{"note_list": [
            {"id": "n1", "desc": "完整"}, {"id": "n2", "title": "推荐预览"}]}]))
        notes = result["rows"]["xhs_note"]
        self.assertEqual(1, notes[0]["detail_fetched"])
        self.assertNotIn("detail_fetched", notes[1])
        self.assertEqual(1, result["priorities"]["xhs_note"])
        self.assertEqual(1, len(result["rows"]["xhs_note_detail"]))

    def test_duplicate_note_preview_cannot_replace_full_detail_in_same_page(self):
        complete = {"id": "n1", "title": "完整标题", "desc": "完整正文", "liked_count": 8}
        preview = {"id": "n1", "title": "截断标题", "liked_count": 2, "view_count": 12}
        for notes in ([complete, preview], [preview, complete]):
            with self.subTest(full_first=notes[0] == complete):
                result = plan(message(parser.IMAGEFEED, [{"note_list": notes}]))
                row = result["rows"]["xhs_note"][0]
                self.assertEqual(("完整标题", "完整正文", 8, 12, 1),
                                 tuple(row[k] for k in ("title", "content", "liked_count", "view_count", "detail_fetched")))
                self.assertEqual(complete, json.loads(row["raw_json"]))

    def test_comments_keep_parent_target_and_capture_note_context(self):
        msg = message(parser.COMMENTS, {"comments": [{"id": "c1", "content": "主评论", "user_info": {"user_id": "u1"},
                        "sub_comments": [{"id": "s1", "content": "回复", "target_comment": {"id": "c2"},
                                          "user_info": {"user_id": "u2", "nickname": "回复者"}}]}]},
                      resourceId="capture:note:n-context:abcdef")
        result = plan(msg)
        main = result["rows"]["xhs_note_comment"][0]
        sub = result["rows"]["xhs_note_sub_comment"][0]
        self.assertEqual("c1", main["comment_id"])
        self.assertEqual(("s1", "n-context", "c1", "c2"),
                         tuple(sub[k] for k in ("sub_comment_id", "note_id", "parent_comment_id", "target_comment_id")))
        self.assertEqual("回复者", sub["user_nickname"])
        self.assertNotIn("xhs_note_source", result["rows"])

    def test_comment_context_raw_note_id_and_no_capture_page_fallback(self):
        result = plan(message(parser.COMMENTS, {"note_id": "n-raw", "comments": [{"id": "c1"}]}))
        self.assertEqual("n-raw", result["rows"]["xhs_note_comment"][0]["note_id"])
        with self.assertRaisesRegex(IngestError, "无法从capture上下文恢复"):
            plan(message(parser.COMMENTS, {"comments": [{"id": "c1"}]}))
        self.assertTrue(plan(message(parser.COMMENTS, {"comments": []}))["empty"])

    def test_comment_explicit_parent_and_missing_ids(self):
        result = plan(message(parser.COMMENTS, {"note_id": "n1", "comments": [
            {"id": "s1", "parent_comment_id": "p1", "target_comment_id": "t1"}]}))
        self.assertEqual("p1", result["rows"]["xhs_note_sub_comment"][0]["parent_comment_id"])
        with self.assertRaisesRegex(IngestError, "comment_id"):
            plan(message(parser.COMMENTS, {"note_id": "n1", "comments": [{"content": "无ID"}]}))

    def test_imagefeed_inline_comments_use_only_unambiguous_note_id(self):
        result = plan(message(parser.IMAGEFEED, [{"note_list": [{"id": "n1", "title": "详情"}],
                                             "comment_list": [{"id": "c1"}]}]))
        self.assertEqual("n1", result["rows"]["xhs_note_comment"][0]["note_id"])
        with self.assertRaises(IngestError):
            plan(message(parser.IMAGEFEED, [{"note_list": [{"id": "n1", "title": "a"}, {"id": "n2", "title": "b"}],
                                           "comment_list": [{"id": "c1"}]}]))

    def test_sparse_fields_do_not_invent_counts_or_flags(self):
        result = plan(message(data={"items": [{"note": {"id": "n1"}}]}))
        note = result["rows"]["xhs_note"][0]
        for key in ("liked_count", "comment_count", "detail_fetched", "liked", "user_id", "image_urls", "title"):
            self.assertNotIn(key, note)
        explicit = plan(message(data={"items": [{"note": {"id": "n1", "liked_count": 0, "liked": False, "desc": ""}}]}))["rows"]["xhs_note"][0]
        self.assertEqual((0, 0, ""), tuple(explicit[k] for k in ("liked_count", "liked", "content")))

    def test_seconds_milliseconds_and_iso_times_are_same_plus_eight(self):
        instant = "2026-10-23T01:00:00Z"
        seconds = int(dt.datetime.fromisoformat(instant.replace("Z", "+00:00")).timestamp())
        msg = message(data={"items": [{"note": {"id": "n1", "timestamp": seconds * 1000,
                                              "update_time": "2026-10-23 09:00:00"}}]}, createdAt=instant)
        result = plan(msg)
        self.assertEqual(seconds, result["event_time"])
        note = result["rows"]["xhs_note"][0]
        self.assertEqual("2026-10-23 09:00:00", note["publish_time"])
        self.assertEqual(note["publish_time"], note["modify_time"])
        self.assertEqual(note["publish_time"], note["collect_time"])

    def test_json_and_image_preserve_newline_json_formats(self):
        note = {"id": "n1", "title": "emoji😀", "images_list": [
            {"url_default": "https://example.invalid/a"}, {"url": "https://example.invalid/b"}],
            "tag_info": {"name": "客厅"}, "user": {"id": "u1", "nickname": "昵称"}}
        msg = message(data={"items": [{"note": note}]})
        row = plan(msg)["rows"]["xhs_note"][0]
        self.assertNotIn("image_urls", row)
        self.assertEqual(note["images_list"], json.loads(row["images_list_json"]))
        self.assertEqual(note, json.loads(row["raw_json"]))
        cfg = config()
        cfg["image_urls_format"] = "newline"
        self.assertEqual("https://example.invalid/a\nhttps://example.invalid/b", plan(msg, cfg)["rows"]["xhs_note"][0]["image_urls"])
        cfg["image_urls_format"] = "json"
        self.assertEqual(["https://example.invalid/a", "https://example.invalid/b"], json.loads(plan(msg, cfg)["rows"]["xhs_note"][0]["image_urls"]))

    def test_existing_json_text_is_normalized_without_double_encoding(self):
        msg = message(data={"items": [{"note": {"id": "n1", "tag_info_json": '{"name": "家具"}',
                                              "geo_info": '{"city": "上海"}'}}]})
        row = plan(msg)["rows"]["xhs_note"][0]
        self.assertEqual({"name": "家具"}, json.loads(row["tag_info_json"]))
        self.assertEqual({"city": "上海"}, json.loads(row["geo_info_json"]))
        with self.assertRaisesRegex(IngestError, "有效JSON文本"):
            plan(message(data={"items": [{"note": {"id": "n1", "tag_info_json": "bad JSON"}}]}))

    def test_varchar_and_json_limits_reject_without_truncating(self):
        boundary = {"id": "n1", "title": "中" * 512, "tag_info": "x" * 1022}
        self.assertEqual(512, len(plan(message(data={"items": [{"note": boundary}]}))["rows"]["xhs_note"][0]["title"]))
        for changed in ({"title": "secret-marker" + "中" * 512}, {"tag_info": "secret-marker" + "x" * 1022}):
            note = {**boundary, **changed}
            with self.subTest(changed=changed), self.assertRaises(IngestError) as caught:
                plan(message(data={"items": [{"note": note}]}))
            self.assertNotIn("secret-marker", str(caught.exception))

    def test_text_limit_counts_utf8_bytes(self):
        with self.assertRaisesRegex(IngestError, "UTF-8字节长度"):
            plan(message(parser.COMMENTS, {"note_id": "n1", "comments": [{"id": "c1", "content": "中" * 21846}]}))

    def test_numeric_ranges_precision_nonfinite_and_display_count(self):
        result = plan(message(data={"items": [{"note": {"id": "n1", "liked_count": "1.2万", "price": "123.45", "click_score": "0.12345678"}}]}))
        row = result["rows"]["xhs_note"][0]
        self.assertEqual(12000, row["liked_count"])
        self.assertEqual("123.45", row["price"])
        for fields in ({"liked_count": 2 ** 31}, {"price": "1.001"}, {"click_score": "100"},
                       {"liked_count": float("inf")}, {"tag_info": {"value": float("nan")}}):
            with self.subTest(fields=fields), self.assertRaises(IngestError):
                plan(message(data={"items": [{"note": {"id": "n1", **fields}}]}))

    def test_video_info_structures_are_json_text_and_raw_card_remains_structured(self):
        for video in ({"duration": 12, "streams": [{"codec": "h264", "width": 1080}]},
                      [{"codec": "h265"}], {}, []):
            with self.subTest(video_type=type(video).__name__):
                row = plan(message(data={"items": [{"note": {"id": "n1", "video_info_v2": video}}]}))["rows"]["xhs_note"][0]
                self.assertIsInstance(row["video_info_v2"], str)
                self.assertEqual(json.loads(row["video_info_v2"]), video)
                self.assertEqual(json.loads(row["raw_json"])["video_info_v2"], video)

    def test_existing_video_text_is_preserved_and_missing_video_is_sparse(self):
        for video in (' { "duration": 12, "streams": [] } ', "legacy video text"):
            row = plan(message(data={"items": [{"note": {"id": "n1", "video_info_v2": video}}]}))["rows"]["xhs_note"][0]
            self.assertEqual(row["video_info_v2"], video)
        row = plan(message(data={"items": [{"note": {"id": "n1", "video_info_v2": None}}]}))["rows"]["xhs_note"][0]
        self.assertNotIn("video_info_v2", row)

    def test_video_json_still_enforces_utf8_text_capacity_without_truncation(self):
        video = {"blob": "中" * 21841}
        row = plan(message(data={"items": [{"note": {"id": "n1", "video_info_v2": video}}]}))["rows"]["xhs_note"][0]
        self.assertEqual(json.loads(row["video_info_v2"]), video)
        self.assertLessEqual(len(row["video_info_v2"].encode("utf-8")), 65535)
        with self.assertRaisesRegex(IngestError, "video_info_v2.*UTF-8字节长度"):
            plan(message(data={"items": [{"note": {"id": "n1", "video_info_v2": {"blob": "中" * 21842}}}]}))

    def test_video_compatibility_does_not_stringify_arbitrary_text_objects(self):
        for field in ("content", "video_duration", "debug_info_str"):
            with self.subTest(field=field), self.assertRaisesRegex(IngestError, field):
                plan(message(data={"items": [{"note": {"id": "n1", field: {"invalid": "object"}}}]}))

    def test_click_score_rounds_to_eight_places_and_preserves_original_raw_json(self):
        for value, expected in ((0.12345678912345, "0.12345679"),
                                (0.1 + 0.2, "0.30000000"),
                                ("0.100000000", "0.10000000"),
                                ("0.123456785", "0.12345679"),
                                ("-0.123456785", "-0.12345679"),
                                ("99.999999994", "99.99999999"),
                                ("-99.999999994", "-99.99999999"),
                                ("1e-9", "0.00000000"),
                                ("5e-9", "0.00000001"),
                                ("-5e-9", "-0.00000001")):
            with self.subTest(value=value):
                row = plan(message(data={"items": [{"note": {"id": "n1", "click_score": value}}]}))["rows"]["xhs_note"][0]
                self.assertEqual(row["click_score"], expected)
                self.assertEqual(json.loads(row["raw_json"])["click_score"], value)

    def test_click_score_rejects_true_overflow_and_carry_after_rounding(self):
        for value in ("100", "-100", "99.999999995", "-99.999999995", "1e999999999"):
            with self.subTest(value=value), self.assertRaisesRegex(IngestError, r"DECIMAL\(10,8\)可存范围"):
                plan(message(data={"items": [{"note": {"id": "n1", "click_score": value}}]}))

    def test_click_score_rejects_invalid_values_and_price_keeps_strict_precision(self):
        for value in (True, "NaN", "Infinity", "-Infinity", "not-a-score", {"invalid": 1}):
            with self.subTest(value=value), self.assertRaises(IngestError):
                plan(message(data={"items": [{"note": {"id": "n1", "click_score": value}}]}))
        with self.assertRaisesRegex(IngestError, "price 超出目标列精度"):
            plan(message(data={"items": [{"note": {"id": "n1", "click_score": 0.123456789, "price": "1.001"}}]}))

    def test_user_info_nested_basic_info_statistics_and_public_columns(self):
        raw = {"basic_info": {"user_id": "u1", "nickname": "作者", "desc": "介绍", "images": [{"url": "https://example.invalid/avatar"}]},
               "interactions": [{"type": "fans", "count": "12"}, {"type": "follows", "count": 3}],
               "tags": [{"name": "家具"}]}
        result = plan(message(parser.USER, raw))
        user = result["rows"]["xhs_user_detail"][0]
        self.assertEqual(("u1", "作者", "介绍", 12, 3), tuple(user[k] for k in ("user_id", "nickname", "desc", "fans_count", "follows_count")))
        self.assertEqual(raw, json.loads(user["raw_json"]))
        self.assertNotIn("xhs_note_source", result["rows"])

    def test_posted_notes_preserve_explicit_sources(self):
        result = plan(message(parser.POSTED, {"notes": [{"note_id": "n1", "title": "发布列表"}]}))
        self.assertEqual("posted", result["kind"])
        self.assertEqual("crawler_v2:42", result["rows"]["xhs_note_source"][0]["task_code"])

    def test_profile_hash_only_uses_rules_relevant_to_message(self):
        base_hash = plan()["profile_hash"]
        other = {"biz_code": "UNUSED", "search_category": "其他", "demand_category": "其他", "node_id": 0}
        self.assertEqual(base_hash, plan(cfg=config(other))["profile_hash"])
        changed = config()
        changed["business_rules"][0]["search_category"] = "明确修改"
        self.assertNotEqual(base_hash, plan(cfg=changed)["profile_hash"])
        changed = config()
        changed["image_urls_format"] = "json"
        self.assertNotEqual(base_hash, plan(cfg=changed)["profile_hash"])

    def test_config_normalization_is_deterministic_and_strict(self):
        self.assertEqual("preserve", parser.normalize_xhs_config({})["image_urls_format"])
        for cfg in ({"source_id": "中文"}, {"source_id": "x" * 33}, {"timezone": "UTC"},
                    {"image_urls_format": "csv"}, {"business_rules": {}},
                    config({"biz_code": "A0002"})):
            with self.subTest(cfg=cfg), self.assertRaises(IngestError):
                parser.normalize_xhs_config(cfg)

    def test_every_configured_rule_requires_explicit_nonempty_category(self):
        for category in ("", "  ", None):
            with self.subTest(category=category), self.assertRaisesRegex(IngestError, "search_category"):
                parser.normalize_xhs_config({"business_rules": [{"biz_code": "xhs_sofa", "search_category": category}]})
        self.assertEqual([], parser.normalize_xhs_config({})["business_rules"])
        self.assertEqual("A0002", plan(cfg={})["rows"]["xhs_note_source"][0]["search_category"])

    def test_parser_does_not_mutate_message_or_config(self):
        msg, cfg = message(), config()
        before_msg, before_cfg = copy.deepcopy(msg), copy.deepcopy(cfg)
        plan(msg, cfg)
        self.assertEqual(before_msg, msg)
        self.assertEqual(before_cfg, cfg)


if __name__ == "__main__":
    unittest.main()
