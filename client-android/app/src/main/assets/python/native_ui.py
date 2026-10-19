"""Dictionary-based selectors over the task-scoped Android accessibility bridge."""

import json


def _selector(value):
    if not isinstance(value, dict):
        raise TypeError("控件选择器必须是 dict")
    return json.dumps(value, ensure_ascii=False, allow_nan=False)


class NativeUi:
    def __init__(self, bridge):
        self._bridge = bridge

    def __getattr__(self, name):
        # Preserve the shipped positional Android API, including dump/screenshot.
        return getattr(self._bridge, name)

    def find_all(self, selector):
        return json.loads(str(self._bridge.find_all(_selector(selector))))

    def wait_for(self, selector, timeout=10):
        raw = self._bridge.wait_for(_selector(selector), int(timeout))
        return None if raw is None else json.loads(str(raw))

    def set_text(self, selector, value, index=0):
        return bool(self._bridge.set_text(_selector(selector), str(value), int(index)))

    def click_center(self, selector, index=0, jitter_px=3):
        return bool(self._bridge.click_center(_selector(selector), int(index), int(jitter_px)))

    def tap(self, x, y, jitter_px=3):
        return bool(self._bridge.tap(int(x), int(y), int(jitter_px)))

    def swipe(self, x1, y1, x2, y2, duration_ms=300, jitter_px=3):
        return bool(self._bridge.swipe(int(x1), int(y1), int(x2), int(y2),
                                      int(duration_ms), int(jitter_px)))

    def long_press(self, x, y, duration_ms=600, jitter_px=3):
        return bool(self._bridge.long_press(int(x), int(y), int(duration_ms), int(jitter_px)))

    def scroll_down(self, jitter_px=3):
        return bool(self._bridge.scroll_down(int(jitter_px)))

    def scroll_up(self, jitter_px=3):
        return bool(self._bridge.scroll_up(int(jitter_px)))
