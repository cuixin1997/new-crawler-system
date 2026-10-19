"""Exercise the shipped Python application bridge contract without an Android device."""

import importlib.util
import json
from pathlib import Path
import sys
import tempfile
import unittest


RUNTIME = Path(__file__).resolve().parents[1] / "src/main/assets/python"
sys.path.insert(0, str(RUNTIME))
from base_task import BaseTask
from native_app import NativeApp


class NativeFailure(Exception):
    pass


class FakeBridge:
    def __init__(self):
        self.calls = []
        self.result = json.dumps({"ok": True, "package": "com.demo.app", "requestAccepted": True,
                                  "foregroundConfirmed": False, "hookReady": None})
        self.active = True
        self.error = None

    def _call(self, method, *args):
        if self.error is not None:
            raise self.error
        if not self.active:
            raise NativeFailure("任务已取消")
        self.calls.append((method, args))
        return self.result

    def openApp(self, *args):
        return self._call("openApp", *args)

    def openUrl(self, *args):
        return self._call("openUrl", *args)

    def stopApp(self, *args):
        return self._call("stopApp", *args)

    def restartApp(self, *args):
        return self._call("restartApp", *args)

    def appInfo(self, *args):
        return self._call("appInfo", *args)

    def isInstalled(self, *args):
        self._call("isInstalled", *args)
        return False

    def foregroundPackage(self, *args):
        self._call("foregroundPackage", *args)
        return "com.demo.app"

    def waitForeground(self, *args):
        self._call("waitForeground", *args)
        return True


class TaskContext:
    def __init__(self, bridge):
        self.bridge = bridge
        self.lookups = 0

    def getTaskId(self):
        return 1

    def getBizCode(self):
        return "demo"

    def getParamsJson(self):
        return "{}"

    def getTimeoutSeconds(self):
        return 60

    def getApp(self):
        self.lookups += 1
        return self.bridge


class NativeAppTests(unittest.TestCase):
    def setUp(self):
        self.bridge = FakeBridge()
        self.app = NativeApp(self.bridge)

    def test_actions_map_to_native_methods_with_default_and_explicit_seconds(self):
        for method, native, default in (("open", "openApp", 15), ("stop", "stopApp", 10),
                                        ("restart", "restartApp", 20)):
            with self.subTest(method=method):
                result = getattr(self.app, method)("com.demo.app")
                self.assertEqual((native, ("com.demo.app", default)), self.bridge.calls[-1])
                self.assertIs(True, result["requestAccepted"])
                self.assertIs(False, result["foregroundConfirmed"])
                self.assertIsNone(result["hookReady"])
                getattr(self.app, method)("com.demo.app", timeout=7)
                self.assertEqual((native, ("com.demo.app", 7)), self.bridge.calls[-1])

    def test_queries_keep_boolean_and_string_types(self):
        self.assertIs(False, self.app.is_installed("com.demo.app"))
        self.assertEqual(("isInstalled", ("com.demo.app",)), self.bridge.calls[-1])
        self.assertEqual("com.demo.app", self.app.foreground_package())
        self.assertEqual(("foregroundPackage", ()), self.bridge.calls[-1])
        self.assertIs(True, self.app.wait_foreground("com.demo.app"))
        self.assertEqual(("waitForeground", ("com.demo.app", 15)), self.bridge.calls[-1])
        self.assertIs(True, self.app.wait_foreground("com.demo.app", timeout=3))
        self.assertEqual(("waitForeground", ("com.demo.app", 3)), self.bridge.calls[-1])

    def test_open_url_maps_package_link_and_timeout_without_claiming_business_page(self):
        link = "xhsdiscover://item/demo"
        self.app.open_url("com.demo.app", link)
        self.assertEqual(("openUrl", ("com.demo.app", link, 15)), self.bridge.calls[-1])
        self.app.open_url("com.demo.app", link, timeout=4)
        self.assertEqual(("openUrl", ("com.demo.app", link, 4)), self.bridge.calls[-1])
        self.bridge.result = '{"ok":false,"code":"LAUNCH_REJECTED","message":"系统拒绝启动"}'
        with self.assertRaisesRegex(RuntimeError, "LAUNCH_REJECTED"):
            self.app.open_url("com.demo.app", link)

    def test_info_not_installed_is_successful_query(self):
        self.bridge.result = '{"ok":true,"installed":false,"package":"com.demo.app"}'
        result = self.app.info("com.demo.app")
        self.assertIs(False, result["installed"])
        self.assertEqual(("appInfo", ("com.demo.app",)), self.bridge.calls[-1])

    def test_failed_actions_and_info_raise_instead_of_returning_truthy_error_dict(self):
        self.bridge.result = '{"ok":false,"code":"ROOT_DENIED","message":"ROOT 授权失败"}'
        for method in ("open", "stop", "restart", "info"):
            with self.subTest(method=method), self.assertRaisesRegex(RuntimeError, "ROOT_DENIED.*ROOT 授权失败"):
                getattr(self.app, method)("com.demo.app")

    def test_malformed_native_response_is_readable(self):
        for response in (None, "not json", "[]", "null", '{"installed":true}',
                         '{"ok":"true"}', '{"ok":1}', '{"ok":null}'):
            self.bridge.result = response
            with self.subTest(response=response), self.assertRaisesRegex(RuntimeError, "无效"):
                self.app.open("com.demo.app")

    def test_native_errors_and_cancellation_propagate_unchanged(self):
        error = NativeFailure("任务已取消")
        self.bridge.error = error
        for invoke in (lambda: self.app.open("com.demo.app"), lambda: self.app.stop("com.demo.app"),
                       lambda: self.app.open_url("com.demo.app", "https://example.com/item"),
                       lambda: self.app.restart("com.demo.app"), lambda: self.app.info("com.demo.app"),
                       lambda: self.app.is_installed("com.demo.app"), self.app.foreground_package,
                       lambda: self.app.wait_foreground("com.demo.app")):
            with self.assertRaises(NativeFailure) as raised:
                invoke()
            self.assertIs(error, raised.exception)

    def test_base_task_lazily_caches_wrapper_but_cached_bridge_still_checks_lifecycle(self):
        context = TaskContext(self.bridge)
        task = BaseTask(context)
        self.assertEqual(0, context.lookups)
        cached = task.app
        self.assertIs(cached, task.app)
        self.assertEqual(1, context.lookups)
        cached.open("com.demo.app")
        self.bridge.active = False
        with self.assertRaisesRegex(NativeFailure, "取消"):
            cached.open("com.demo.app")

    def test_missing_native_bridge_is_readable(self):
        task = BaseTask(TaskContext(None))
        with self.assertRaisesRegex(RuntimeError, "没有原生应用桥"):
            _ = task.app

    def test_initialization_context_has_no_task_app_commands(self):
        spec = importlib.util.spec_from_file_location("native_app_test_runner", RUNTIME / "pyrunner.py")
        runner = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(runner)

        class InitContext:
            def getBizCode(self):
                return "demo"

            def log(self, message):
                pass

        with tempfile.TemporaryDirectory(prefix="crawler-native-init-") as directory:
            package = Path(directory) / "package"
            package.mkdir()
            (package / "init.py").write_text(
                "def initialize(ctx):\n"
                "    assert not hasattr(ctx, 'getApp')\n"
                "    assert not hasattr(ctx, 'app')\n", encoding="utf-8")
            try:
                result = json.loads(runner.initialize_script(str(package), directory, InitContext()))
                self.assertIs(True, result["ok"])
            finally:
                runner._purge(directory)
                sys.path[:] = [p for p in sys.path if not str(p).startswith(directory)]


if __name__ == "__main__":
    unittest.main()
