"""Isolated skill regression: temporary files and fake bridges only; no DB/device/network."""
from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parents[2]
SKILL = ROOT / "skills" / "crawler-script"
RUNTIME = ROOT / "client-android/app/src/main/assets/python"
CATALOG = ROOT / "shared/script-sdk.json"


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


checker = load("crawler_skill_validator", SKILL / "scripts/validate_package.py")
sys.path.insert(0, str(RUNTIME))
patterns = load("crawler_skill_patterns", SKILL / "assets/package-template/services/runtime_patterns.py")
from native_tasks import NativeTasks


ENTRY = "from base_task import BaseTask\nclass TaskClass(BaseTask):\n    def run(self):\n        pass\n"


class ValidationTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="crawler-skill-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.write("app.py", ENTRY)

    def write(self, path, content):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")

    def check(self, source=None, **options):
        if source is not None:
            self.write("app.py", "from base_task import BaseTask\nclass TaskClass(BaseTask):\n    def run(self):\n" +
                       "".join("        " + line + "\n" for line in source.splitlines()))
        return checker.validate_package(self.root, catalog=CATALOG, **options)

    def codes(self, result, key="errors"):
        return {item["code"] for item in result[key]}

    def test_valid_python_keywords_and_required_keyword_only_upload(self):
        result = self.check('self.ui.tap(1, 2, jitter_px=0)\nself.hook.poll(path="/items", timeout=1)\nself.tasks.upload([], record_key="batch-1")',
                            capabilities="accessibility,hook")
        self.assertTrue(result["valid"], result)

    def test_jvm_keywords_are_rejected_and_positional_calls_pass(self):
        for call in ('self.ui.click_text("搜索", contains=True)', 'self.ui.screenshot(name="x")',
                     'self.hook.wait(path="/items", timeout_seconds=2)'):
            with self.subTest(call=call):
                self.assertIn("sdk_arguments", self.codes(self.check(call, capabilities="accessibility,hook")))
        self.assertTrue(self.check('self.ui.click_text("搜索", True)\nself.hook.wait("", "/items", 2)',
                                   capabilities="accessibility,hook")["valid"])

    def test_app_result_typo_is_rejected(self):
        for expression in ('result["hookConfirmed"]', 'result.get("hookConfirmed", False)',
                           'self.app.open("com.example.app")["hookConfirmed"]'):
            with self.subTest(expression=expression):
                self.assertIn("return_field", self.codes(self.check('result = self.app.open("com.example.app")\n' + expression)))
        self.assertTrue(self.check('result = self.app.open("com.example.app")\nready = result["hookReady"]')["valid"])
        self.assertIn("return_field", self.codes(self.check(
            'result = self.app.open("com.example.app")\nif result.get("hookConfirmed"):\n    return 1')))

    def test_unknown_sdk_method_missing_argument_and_property_call(self):
        for call, code in [('self.ui.not_a_method()', 'sdk_method'), ('self.tasks.upload({})', 'sdk_arguments'),
                           ('self.params()', 'sdk_property'), ('self.tasks.upload({}, "key")', 'sdk_arguments')]:
            with self.subTest(call=call):
                self.assertIn(code, self.codes(self.check(call, capabilities="accessibility")))

    def test_capabilities_and_vision_existing_image(self):
        self.assertIn("capability", self.codes(self.check('self.ui.tap(1, 2)')))
        self.assertIn("capability", self.codes(self.check('self.hook.poll()')))
        self.assertIn("capability", self.codes(self.check('self.vision.ocr()')))
        self.assertTrue(self.check('self.vision.ocr(screenshot_path="screen.png")')["valid"])

    def test_alias_and_star_arguments_report_uncertainty(self):
        result = self.check('ui = self.ui\nui.click_text("x", contains=True)\nself.ui.tap(*points)\ngetattr(self.ui, method)()',
                            capabilities="accessibility")
        self.assertTrue(result["valid"], result)
        self.assertTrue({"sdk_alias", "dynamic_arguments", "dynamic_sdk"} <= self.codes(result, "warnings"))

    def test_page_task_and_annotated_helper_context(self):
        self.write("pages/search.py", 'from base_task import BaseTask\nclass Search:\n    def __init__(self, task: BaseTask):\n        self.task = task\n    def visit(self):\n        self.task.ui.click_text("x", contains=True)\n')
        self.write("helpers.py", 'from base_task import BaseTask\ndef click(task: BaseTask):\n    task.ui.click_text("x", contains=True)\n')
        result = self.check(capabilities="accessibility")
        self.assertEqual({item["path"] for item in result["errors"]}, {"pages/search.py", "helpers.py"})

    def test_plain_page_self_is_not_assumed_to_be_task(self):
        self.write("pages/search.py", 'class Search:\n    def visit(self):\n        self.ui.my_business_method()\n        self.task.ui.refresh()\n')
        result = self.check()
        self.assertTrue(result["valid"])
        self.assertIn("unproven_task", self.codes(result, "warnings"))

    def test_return_tracking_does_not_leak_into_shadowed_or_uncertain_scopes(self):
        sources = [
            'extractor = lambda result: result["hookConfirmed"]',
            'result: dict = {"hookConfirmed": True}\nvalue = result["hookConfirmed"]',
            'items = [{"hookConfirmed": True}]\nvalues = [result["hookConfirmed"] for result in items]',
            'items = [{"hookConfirmed": True}]\nfor result in items:\n    value = result["hookConfirmed"]',
            'if condition:\n    result = {"hookConfirmed": True}\nvalue = result["hookConfirmed"]',
            'try:\n    value = operation()\nexcept Exception as result:\n    value = result["hookConfirmed"]',
            'with context() as result:\n    value = result["hookConfirmed"]',
        ]
        for source in sources:
            with self.subTest(source=source):
                result = self.check('result = self.app.open("com.example.app")\n' + source)
                self.assertNotIn("return_field", self.codes(result), result)

    def test_init_context_and_log_positional_only(self):
        for expression in ('ctx.ui.tap(1, 2)', 'ctx.tasks.upload({}, record_key="x")', 'ctx.spawn_child()'):
            self.write("init.py", "def initialize(ctx):\n    " + expression + "\n")
            self.assertIn("init_context", self.codes(self.check()))
        self.write("init.py", 'def initialize(ctx):\n    ctx.log(msg="x")\n')
        self.assertIn("sdk_arguments", self.codes(self.check()))
        self.write("init.py", 'def initialize(ctx):\n    ctx.log(ctx.getBizCode())\n')
        self.assertTrue(self.check()["valid"])

    def test_python_312_syntax_and_compile_checks(self):
        self.write("broken.py", "return 3\n")
        self.assertIn("syntax", self.codes(self.check()))
        self.write("broken.py", "def bad(:\n")
        self.assertIn("syntax", self.codes(self.check()))

    def test_candidate_is_never_executed(self):
        marker = self.root / "executed"
        self.write("app.py", ENTRY + f"open({str(marker)!r}, 'w').write('bad')\nraise RuntimeError('should not execute')\n")
        self.assertTrue(self.check()["valid"])
        self.assertFalse(marker.exists())

    def test_unknown_import_warning_and_explicit_allow(self):
        self.write("deps.py", "import json\nimport requests\nimport unavailable_package\n")
        result = self.check()
        self.assertTrue(result["valid"])
        self.assertIn("dependency", self.codes(result, "warnings"))
        self.assertNotIn("dependency", self.codes(self.check(allow_import=["unavailable_package"]), "warnings"))

    def test_local_and_relative_imports(self):
        self.write("services/helper.py", "from . import other\n")
        self.write("services/other.py", "VALUE = 1\n")
        self.assertTrue(self.check()["valid"])
        self.write("deps.py", "from services.missing import absent\n")
        self.assertIn("local_import", self.codes(self.check()))
        self.write("deps.py", "from . import absent\n")
        self.assertIn("relative_import", self.codes(self.check()))

    def test_dynamic_import_and_entry_are_warnings(self):
        self.write("app.py", 'from plugin import Factory\nTaskClass = Factory()\n__import__(name)\n')
        result = self.check()
        self.assertTrue(result["valid"])
        self.assertTrue({"dynamic_entry", "dynamic_import"} <= self.codes(result, "warnings"))

    def test_invalid_entry_types(self):
        for source, code in [('TaskClass = 42', 'task_class'), ('TaskClass = None', 'task_class'),
                             ('class TaskClass: pass', 'task_base'), ('class Other: pass', 'task_export')]:
            self.write("app.py", source)
            self.assertIn(code, self.codes(self.check()), source)

    def test_local_inheritance_and_alias_export(self):
        self.write("app.py", 'from base_task import BaseTask as Root\nclass First(Root): pass\nclass Actual(First): pass\nTaskClass = Actual\n')
        self.assertTrue(self.check()["valid"])

    def test_runtime_shadow_and_invalid_path(self):
        self.write("pyrunner.py", "pass\n")
        self.write("invalid name.py", "pass\n")
        result = self.check()
        self.assertTrue({"runtime_shadow", "path"} <= self.codes(result))

    def test_binary_and_file_size(self):
        (self.root / "binary.dat").write_bytes(b"\xff\xfe")
        self.write("large.txt", "x" * (checker.FILE_MAX + 1))
        self.assertTrue({"encoding", "file_size"} <= self.codes(self.check()))

    def test_package_and_file_count_limits(self):
        for index in range(9):
            self.write(f"large{index}.txt", "x" * checker.FILE_MAX)
        self.assertIn("package_size", self.codes(self.check()))
        for path in self.root.glob("large*.txt"):
            path.unlink()
        for index in range(100):
            self.write(f"small{index}.txt", "")
        self.assertIn("file_count", self.codes(self.check()))

    def test_symlink_not_followed(self):
        with tempfile.TemporaryDirectory(prefix="crawler-outside-") as outside:
            target = Path(outside)
            (target / "secret.py").write_text("raise Exception()", encoding="utf-8")
            try:
                (self.root / "outside").symlink_to(target, target_is_directory=True)
            except OSError:
                self.skipTest("当前 Windows 用户不支持创建符号链接")
            result = self.check()
            self.assertIn("link", self.codes(result))
            self.assertNotIn("outside/secret.py", result["checkedFiles"])

    def test_cli_exit_codes_and_json(self):
        command = [sys.executable, "-B", "-X", "utf8", str(SKILL / "scripts/validate_package.py"), str(self.root),
                   "--catalog", str(CATALOG), "--json"]
        good = subprocess.run(command, capture_output=True, text=True, encoding="utf-8")
        self.assertEqual(good.returncode, 0, good.stdout + good.stderr)
        self.assertTrue(json.loads(good.stdout)["valid"])
        self.write("app.py", "TaskClass = None")
        bad = subprocess.run(command, capture_output=True, text=True, encoding="utf-8")
        self.assertEqual(bad.returncode, 1, bad.stdout + bad.stderr)
        missing = subprocess.run(command + ["--catalog", str(self.root / "missing.json")], capture_output=True, text=True, encoding="utf-8")
        self.assertEqual(missing.returncode, 2)
        self.assertEqual(json.loads(missing.stdout)["errors"][0]["code"], "configuration")

    def test_template_is_static_valid_but_marked_unfinished(self):
        result = checker.validate_package(SKILL / "assets/package-template", catalog=CATALOG, capabilities="accessibility,hook")
        self.assertTrue(result["valid"], result)
        self.assertIn("unfinished", self.codes(result, "warnings"))


class FakeTask:
    def __init__(self):
        self.expired = False
        self.cancelled = False
        self.sleeps = []
        self.tasks = None

    def sleep(self, seconds):
        self.sleeps.append(seconds)
        if self.cancelled:
            raise RuntimeError("cancelled")

    def timeout_reached(self):
        return self.expired

    def remaining_seconds(self):
        return 0 if self.expired else 30


class PatternTests(unittest.TestCase):
    def test_upload_retry_preserves_key_and_payload_even_if_first_attempt_mutates(self):
        task, calls = FakeTask(), []
        class Uploads:
            def upload(self, data, **kwargs):
                calls.append((json.loads(json.dumps(data)), kwargs.copy()))
                if len(calls) == 1:
                    data[0]["id"] = "mutated"
                    raise ConnectionError("retryable")
                return {"confirmed": True}
        task.tasks = Uploads()
        original = [{"id": "note-1"}]
        result = patterns.upload_batch(task, original, record_key="batch-stable", attempts=2,
                                       retry_if=lambda error: isinstance(error, ConnectionError))
        self.assertTrue(result["confirmed"])
        self.assertEqual(calls[0], calls[1])
        self.assertEqual(original, [{"id": "note-1"}])

    def test_upload_no_implicit_retry(self):
        task, calls = FakeTask(), []
        class Uploads:
            def upload(self, data, **kwargs):
                calls.append(data)
                raise RuntimeError("unknown outcome")
        task.tasks = Uploads()
        with self.assertRaises(RuntimeError):
            patterns.upload_batch(task, [], record_key="one")
        self.assertEqual(len(calls), 1)
        with self.assertRaises(ValueError):
            patterns.upload_batch(task, [], record_key="one", attempts=2)

    def test_expired_or_cancelled_task_never_retries(self):
        for state in ("expired", "cancelled"):
            task, calls = FakeTask(), []
            class Uploads:
                def upload(self, data, **kwargs):
                    calls.append(data)
                    setattr(task, state, True)
                    raise ConnectionError("failure")
            task.tasks = Uploads()
            with self.assertRaises((RuntimeError, TimeoutError)):
                patterns.upload_batch(task, [], record_key="stable", attempts=3, retry_if=lambda error: True)
            self.assertEqual(len(calls), 1)

    def test_ui_click_uses_fresh_selector_after_wait(self):
        task, calls = FakeTask(), []
        class UI:
            def wait_for(self, selector, timeout):
                calls.append(("wait", selector, timeout))
                return {"bounds": {"left": 1, "top": 2}, "nodeId": "stale-after-wait"}
            def click_center(self, selector, index):
                calls.append(("resolve-and-click", selector, index))
                return True
        task.ui = UI()
        selector = {"text": "Search"}
        self.assertTrue(patterns.wait_and_click(task, selector))
        self.assertEqual([call[0] for call in calls], ["wait", "resolve-and-click"])
        task.expired = True
        with self.assertRaises(TimeoutError):
            patterns.wait_and_click(task, selector)
        self.assertEqual(len(calls), 2)

    def test_hook_empty_full_and_truncated_capture(self):
        task = FakeTask()
        class Hook:
            capture = None
            def poll(self, host, path, timeout):
                return self.capture
        task.hook = Hook()
        self.assertIsNone(patterns.poll_json_capture(task, host="api.example.com", path="/items"))
        capture = {"request": {"url": "https://api.example.com/items"}, "response": {"body": '{"items":[]}'}}
        task.hook.capture = capture
        event, body = patterns.poll_json_capture(task, host="api.example.com", path="/items")
        self.assertIs(event, capture)
        self.assertEqual(body, {"items": []})
        capture["response"]["bodyTruncated"] = True
        with self.assertRaises(ValueError):
            patterns.poll_json_capture(task, host="api.example.com", path="/items")
        # Real SDK facade also refuses the truncated response before calling native upload.
        with self.assertRaises(ValueError):
            NativeTasks(object()).upload_capture(capture, record_key="stable")


if __name__ == "__main__":
    unittest.main(verbosity=2)
