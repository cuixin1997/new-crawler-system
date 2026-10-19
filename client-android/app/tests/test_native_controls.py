"""Verify selector/vision contracts and backward compatibility at the Python/Java boundary."""

import json
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock
import base64
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src/main/assets/python"))
from base_task import BaseTask
from native_ui import NativeUi
from native_hook import NativeHook
from native_vision import NativeVision


class NativeControlsTests(unittest.TestCase):
    def test_selectors_stay_structured_and_legacy_methods_keep_raw_json(self):
        bridge = Mock()
        bridge.find_all.return_value = '[{"text":"搜索","editable":true}]'
        bridge.dump.return_value = '[{"bounds":"[0,0][2,2]"}]'
        ui = NativeUi(bridge)
        self.assertTrue(ui.find_all({"editable": True})[0]["editable"])
        self.assertEqual({"editable": True}, json.loads(bridge.find_all.call_args.args[0]))
        self.assertEqual(bridge.dump.return_value, ui.dump())
        with self.assertRaises(TypeError):
            ui.find_all("搜索")
        with self.assertRaises(ValueError):
            ui.find_all({"index": float("nan")})

    def test_wait_timeout_is_none_and_gestures_forward_every_parameter(self):
        bridge = Mock()
        bridge.wait_for.return_value = None
        ui = NativeUi(bridge)
        self.assertIsNone(ui.wait_for({"id": "field"}, timeout=0))
        ui.click_center({"desc": "target"}, index=2, jitter_px=0)
        self.assertEqual((2, 0), bridge.click_center.call_args.args[1:])
        ui.tap(10, 20, jitter_px=0)
        bridge.tap.assert_called_once_with(10, 20, 0)
        ui.swipe(10, 20, 30, 40, duration_ms=750, jitter_px=5)
        bridge.swipe.assert_called_once_with(10, 20, 30, 40, 750, 5)
        ui.long_press(20, 30, duration_ms=800, jitter_px=2)
        bridge.long_press.assert_called_once_with(20, 30, 800, 2)

    def test_native_cancel_is_not_swallowed_or_retried(self):
        bridge = Mock()
        bridge.click_center.side_effect = RuntimeError("任务已取消")
        ui = NativeUi(bridge)
        with self.assertRaisesRegex(RuntimeError, "取消"):
            ui.click_center({"text": "搜索"})
        self.assertEqual(1, bridge.click_center.call_count)

    def test_poll_returns_dict_or_none_and_legacy_wait_is_unchanged(self):
        bridge = Mock()
        hook = NativeHook(bridge)
        bridge.poll.return_value = None
        self.assertIsNone(hook.poll(timeout=0))
        bridge.poll.assert_called_once_with("", "", 0)
        bridge.poll.return_value = '{"app":"com.demo.app"}'
        self.assertEqual({"app": "com.demo.app"}, hook.poll("host", "/path", timeout=2))
        bridge.wait.return_value = '{"legacy":true}'
        self.assertEqual('{"legacy":true}', hook.wait("host", "/path", 3))

    def vision(self):
        bridge = Mock()
        task = Mock()
        task.ctx.getScriptDirectory.return_value = str(Path("sample-business").resolve())
        return NativeVision(bridge, task), bridge, task

    def test_template_paths_use_current_task_directory_and_preserve_scores(self):
        vision, bridge, _ = self.vision()
        bridge.findImage.return_value = '{"x":12,"y":18,"score":0.97}'
        result = vision.find_image("images/button.png", threshold=.95,
                                   region={"left": 0, "top": 0, "right": 100, "bottom": 100})
        path, screenshot, threshold, region = bridge.findImage.call_args.args
        self.assertEqual(str(Path("sample-business/images/button.png").resolve()), path)
        self.assertIsNone(screenshot)
        self.assertEqual(.95, threshold)
        self.assertEqual(100, json.loads(region)["right"])
        self.assertEqual(.97, result["score"])
        bridge.findImage.return_value = 'null'
        self.assertIsNone(vision.find_image("missing.png"))

    def test_ocr_search_uses_line_bounds_and_validates_index(self):
        vision, bridge, _ = self.vision()
        bridge.ocr.return_value = json.dumps({"blocks": [{"text": "标题\n搜索", "lines": [
            {"text": "标题", "bounds": {"left": 2, "top": 2, "right": 10, "bottom": 10}},
            {"text": "搜索", "bounds": {"left": 4, "top": 12, "right": 24, "bottom": 22}}]}]})
        hit = vision.find_text("搜索")
        self.assertEqual((13, 16), (hit["x"], hit["y"]))
        self.assertIsNone(vision.find_text("不存在"))
        self.assertIsNone(vision.find_text("搜索", index=1))
        with self.assertRaises(ValueError):
            vision.find_text("搜索", index=-1)

    def test_ocr_matches_without_a_valid_box_are_not_clickable(self):
        vision, bridge, task = self.vision()
        for bounds in (None, {}, {"left": 10, "right": 2, "top": 0, "bottom": 4}):
            bridge.ocr.return_value = json.dumps({"blocks": [{"text": "搜索", "bounds": bounds}]})
            self.assertIsNone(vision.find_text("搜索"))
            self.assertFalse(vision.click_text("搜索"))
        task.ui.tap.assert_not_called()

    def test_ocr_buttons_on_one_line_use_word_box_without_duplicate_hits(self):
        vision, bridge, _ = self.vision()
        bridge.ocr.return_value = json.dumps({"blocks": [{"lines": [{"text": "取消 确定",
            "bounds": {"left": 0, "top": 0, "right": 100, "bottom": 20}, "elements": [
                {"text": "取消", "bounds": {"left": 0, "top": 0, "right": 30, "bottom": 20}},
                {"text": "确定", "bounds": {"left": 70, "top": 0, "right": 100, "bottom": 20}}]}]}]})
        self.assertEqual(84, vision.find_text("确定")["x"])
        self.assertEqual(84, vision.find_text("确定", contains=True)["x"])
        self.assertIsNone(vision.find_text("确定", contains=True, index=1))

    def test_json_template_asset_decodes_to_content_addressed_private_cache(self):
        vision, bridge, task = self.vision()
        png = b"\x89PNG\r\n\x1a\n" + b"native decode validates the remaining image"
        bridge.findImage.return_value = "null"
        with tempfile.TemporaryDirectory() as root:
            task.ctx.getScriptDirectory.return_value = root
            path = Path(root) / "button.json"
            path.write_text(json.dumps({"image_base64": base64.b64encode(png).decode("ascii")}), encoding="utf-8")
            self.assertIsNone(vision.find_image("button.json"))
            decoded = Path(bridge.findImage.call_args.args[0])
            self.assertEqual(png, decoded.read_bytes())
            self.assertEqual(Path(root) / ".vision-templates", decoded.parent)
            path.write_text('{"image_base64":"invalid!"}', encoding="utf-8")
            with self.assertRaises(ValueError):
                vision.find_image("button.json")

    def test_vision_click_jitter_cannot_escape_small_match(self):
        vision, bridge, task = self.vision()
        bridge.findImage.return_value = json.dumps({"x": 10, "y": 20,
            "bounds": {"left": 10, "top": 20, "right": 12, "bottom": 22}, "score": 1})
        self.assertTrue(vision.click_image("small.png", jitter_px=20))
        task.ui.tap.assert_called_once_with(10, 20, 0)
        bridge.findImage.return_value = "null"
        self.assertFalse(vision.click_image("absent.png"))
        self.assertEqual(1, task.ui.tap.call_count)

    def test_base_task_caches_facades_and_sleep_uses_native_lifecycle(self):
        ctx = Mock()
        ctx.getParamsJson.return_value = "{}"
        ctx.getRunCount.return_value = 0
        ctx.getLevel.return_value = -1
        ctx.getParentTaskId.return_value = 0
        task = BaseTask(ctx)
        self.assertIs(task.ui, task.ui)
        self.assertIs(task.hook, task.hook)
        self.assertIs(task.vision, task.vision)
        ctx.getUi.assert_called_once()
        ctx.getHook.assert_called_once()
        ctx.getVision.assert_called_once()
        task.sleep(.25)
        ctx.sleepSeconds.assert_called_once_with(.25)
        ctx.sleepSeconds.side_effect = RuntimeError("任务已取消")
        with self.assertRaisesRegex(RuntimeError, "取消"):
            task.sleep(10)


if __name__ == "__main__":
    unittest.main()
