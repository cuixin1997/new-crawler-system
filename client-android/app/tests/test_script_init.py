"""Run the shipped Python loader against real temporary multi-file packages."""
import importlib.util
import json
from pathlib import Path
import sys
import tempfile
import unittest


RUNTIME = Path(__file__).resolve().parents[1] / "src/main/assets/python/pyrunner.py"
spec = importlib.util.spec_from_file_location("production_pyrunner", RUNTIME)
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class InitContext:
    def __init__(self):
        self.logs = []

    def log(self, line):
        self.logs.append(line)

    def getBizCode(self):
        return "demo"


class ScriptInitTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="crawler-script-init-")
        self.root = Path(self.temp.name)
        self.ctx = InitContext()

    def tearDown(self):
        runner._purge(str(self.root))
        sys.path[:] = [p for p in sys.path if not str(p).startswith(str(self.root))]
        self.temp.cleanup()

    def package(self, name, files):
        directory = self.root / name
        for path, content in files.items():
            target = directory / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding="utf-8")
        directory.mkdir(exist_ok=True)
        return directory

    def initialize(self, directory):
        return json.loads(runner.initialize_script(str(directory), str(self.root), self.ctx))

    def test_old_package_needs_no_init(self):
        directory = self.package("old", {"app.py": "raise AssertionError('must not import tasks at startup')"})
        self.assertEqual({"ok": True, "hook": None}, self.initialize(directory))

    def test_declaration_and_optional_initialize(self):
        directory = self.package("new", {
            "init.py": "from services.rules import HOOK\ndef initialize(ctx):\n    ctx.log(ctx.getBizCode())\n",
            "services/rules.py": "HOOK={'package':'com.demo.app','rules':[{'path':'/notes'}]}",
        })
        result = self.initialize(directory)
        self.assertTrue(result["ok"])
        self.assertEqual("/notes", result["hook"]["rules"][0]["path"])
        self.assertEqual(["demo"], self.ctx.logs)

    def test_other_business_and_new_version_do_not_reuse_modules(self):
        for package, path in (("first/1", "/one"), ("second/1", "/two"), ("first/2", "/three")):
            directory = self.package(package, {
                "init.py": "from services.rules import HOOK",
                "services/rules.py": "HOOK={'package':'com.demo.app','rules':[{'path':%r}]}" % path,
            })
            self.assertEqual(path, self.initialize(directory)["hook"]["rules"][0]["path"])

    def test_initialization_errors_are_reported(self):
        for name, source in (("bad_type", "HOOK=[]"), ("bad_function", "initialize=3"),
                             ("exception", "def initialize(ctx):\n    raise ValueError('broken initialization')"),
                             ("nan", "HOOK={'value':float('nan')}")):
            with self.subTest(name=name):
                result = self.initialize(self.package(name, {"init.py": source}))
                self.assertFalse(result["ok"])
                self.assertTrue(result["error"])

    def test_task_lifecycle_remains_per_task(self):
        directory = self.package("task", {
            "init.py": "def initialize(ctx):\n    ctx.log('init')",
            "app.py": "class TaskClass:\n    def __init__(self, ctx): self.ctx=ctx\n"
                      "    def setup(self): self.ctx.log('setup')\n"
                      "    def run(self): self.ctx.log('run'); return 'done'\n"
                      "    def teardown(self): self.ctx.log('teardown')\n",
        })
        self.assertTrue(self.initialize(directory)["ok"])
        for _ in range(2):
            result = json.loads(runner.run_task(str(directory), str(self.root), "app.py", self.ctx))
            self.assertEqual("done", result["result"])
        self.assertEqual(["init", "setup", "run", "teardown", "setup", "run", "teardown"], self.ctx.logs)

    def test_task_error_retains_traceback_beyond_old_800_character_limit(self):
        directory = self.package("traceback", {
            "app.py": "class TaskClass:\n    def __init__(self, ctx): pass\n"
                      "    def setup(self): pass\n"
                      "    def run(self): raise ValueError('diagnostic-' + 'x'*1500 + '-actual-error')\n"
                      "    def teardown(self): pass\n",
        })
        result = json.loads(runner.run_task(str(directory), str(self.root), "app.py", self.ctx))
        self.assertFalse(result["ok"])
        self.assertGreater(len(result["error"]), 800)
        self.assertIn('Traceback', result["error"])
        self.assertIn('ValueError: diagnostic-', result["error"])
        self.assertTrue(result["error"].endswith('-actual-error\n'))

    def test_daily_file_diagnostics_keep_complete_long_task_and_init_errors(self):
        for mode in ("task", "init"):
            with self.subTest(mode=mode):
                message = "trace-start-" + "中" * 40000 + "-trace-end"
                source = "raise ValueError(%r)" % message
                if mode == "task":
                    files = {"app.py": "class TaskClass:\n    def __init__(self, ctx): pass\n"
                             "    def setup(self): pass\n    def teardown(self): pass\n"
                             "    def run(self): " + source + "\n"}
                else:
                    files = {"init.py": source + "\n"}
                directory = self.package("complete_" + mode, files)
                result = (json.loads(runner.run_task(str(directory), str(self.root), "app.py", self.ctx))
                          if mode == "task" else self.initialize(directory))
                self.assertFalse(result["ok"])
                self.assertTrue(result["error"].startswith("Traceback"))
                self.assertIn("ValueError: " + message, result["error"])
                self.assertTrue(result["error"].endswith("-trace-end\n"))


if __name__ == "__main__":
    unittest.main()
