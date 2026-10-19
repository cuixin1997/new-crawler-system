"""Add non-exceptional polling without changing legacy HOOK JSON-string methods."""

import json


class NativeHook:
    def __init__(self, bridge):
        self._bridge = bridge

    def __getattr__(self, name):
        return getattr(self._bridge, name)

    def poll(self, host="", path="", timeout=3):
        raw = self._bridge.poll(str(host), str(path), int(timeout))
        return None if raw is None else json.loads(str(raw))
