"""Local image matching and bundled OCR; all returned rectangles use screenshot pixels."""

import json
import os
import base64
import hashlib


def _region(value):
    if value is None:
        return None
    if not isinstance(value, dict):
        raise TypeError("识别区域必须为包含 left/top/right/bottom 的 dict")
    return json.dumps(value, allow_nan=False)


class NativeVision:
    def __init__(self, bridge, task):
        self._bridge = bridge
        self._task = task

    def _path(self, value):
        if value is None:
            return None
        value = os.fspath(value)
        if not isinstance(value, str) or not value:
            raise ValueError("图片路径不能为空")
        if not os.path.isabs(value):
            value = os.path.join(str(self._task.ctx.getScriptDirectory()), value)
        return os.path.abspath(value)

    def find_image(self, template, threshold=0.9, region=None, screenshot_path=None):
        raw = self._bridge.findImage(self._template(template), self._path(screenshot_path),
                                     float(threshold), _region(region))
        return json.loads(str(raw))

    def _template(self, template):
        path = self._path(template)
        if not path.lower().endswith(".json"):
            return path
        # The script repository distributes UTF-8 assets, so PNG templates may travel in JSON.
        # Cache by content under the bound version directory; no backend binary-schema changes.
        root = str(self._task.ctx.getScriptDirectory())
        with open(path, "r", encoding="utf-8") as asset:
            data = asset.read(512 * 1024 + 1)
        if len(data.encode("utf-8")) > 512 * 1024:
            raise ValueError("模板 JSON 不能超过 512 KiB")
        content = json.loads(data)
        if not isinstance(content, dict) or not isinstance(content.get("image_base64"), str):
            raise ValueError("模板 JSON 必须包含 image_base64 字符串")
        png = base64.b64decode(content["image_base64"], validate=True)
        if not png.startswith(b"\x89PNG\r\n\x1a\n"):
            raise ValueError("模板 JSON 的 image_base64 必须是 PNG 图像")
        cache = os.path.join(root, ".vision-templates")
        os.makedirs(cache, exist_ok=True)
        target = os.path.join(cache, hashlib.sha256(png).hexdigest() + ".png")
        if not os.path.isfile(target):
            pending = target + ".tmp"
            try:
                with open(pending, "wb") as output:
                    output.write(png)
                os.replace(pending, target)
            finally:
                if os.path.exists(pending):
                    os.remove(pending)
        return target

    def ocr(self, screenshot_path=None, region=None):
        return json.loads(str(self._bridge.ocr(self._path(screenshot_path), _region(region))))

    def find_text(self, text, contains=False, index=0, region=None, screenshot_path=None):
        if not isinstance(text, str) or not text:
            raise ValueError("待查找文字不能为空")
        if not isinstance(index, int) or isinstance(index, bool) or index < 0:
            raise ValueError("文字匹配 index 必须是非负整数")
        matches = []
        result = self.ocr(screenshot_path=screenshot_path, region=region)
        for block in result.get("blocks", []):
            # Prefer line boxes: a multi-line block's center may not hit the requested text.
            for line in block.get("lines") or [block]:
                elements = line.get("elements") or []
                exact = [item for item in elements if item.get("text") == text]
                if exact:
                    candidates = exact
                elif line.get("text") == text:
                    candidates = [line]
                elif contains:
                    candidates = [item for item in elements if text in item.get("text", "")]
                    if not candidates and text in line.get("text", ""):
                        candidates = [line]
                else:
                    candidates = []
                for item in candidates:
                    hit = self._text_hit(item)
                    if hit is not None:
                        matches.append(hit)
        return matches[index] if index < len(matches) else None

    @staticmethod
    def _text_hit(item):
        hit = dict(item)
        rect = hit.get("bounds")
        if (not isinstance(rect, dict)
                or any(not isinstance(rect.get(k), int) or isinstance(rect.get(k), bool)
                       for k in ("left", "top", "right", "bottom"))
                or rect["left"] >= rect["right"] or rect["top"] >= rect["bottom"]):
            return None
        hit["x"] = (rect["left"] + rect["right"] - 1) // 2
        hit["y"] = (rect["top"] + rect["bottom"] - 1) // 2
        return hit

    def _click(self, hit, jitter_px):
        if hit is None:
            return False
        if not isinstance(jitter_px, int) or isinstance(jitter_px, bool) or jitter_px < 0:
            raise ValueError("随机偏移必须是非负整数")
        rect = hit["bounds"]
        x, y = hit["x"], hit["y"]
        radius = min(jitter_px, x - rect["left"], rect["right"] - 1 - x,
                     y - rect["top"], rect["bottom"] - 1 - y)
        if radius < 0:
            raise RuntimeError("识别结果没有有效的可点击区域")
        return bool(self._task.ui.tap(x, y, radius))

    def click_image(self, template, threshold=0.9, region=None, jitter_px=3):
        return self._click(self.find_image(template, threshold=threshold, region=region), jitter_px)

    def click_text(self, text, contains=False, index=0, region=None, jitter_px=3):
        return self._click(self.find_text(text, contains=contains, index=index, region=region), jitter_px)
