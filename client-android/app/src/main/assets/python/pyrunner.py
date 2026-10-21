"""脚本包动态加载器：sys.path 管理、模块缓存清理、入口 TaskClass 实例化与执行。

约定：脚本包入口文件（默认 main.py）暴露 TaskClass，包内可自由多模块（绝对导入）。
对 Kotlin 只暴露 run_task()，返回 JSON 串（Kotlin 用 org.json 解析，避免 PyObject 转换）。
"""

import importlib
import importlib.util
import json
import os
import sys
import traceback


def run_task(script_dir, purge_root, entry, ctx):
    """执行一次任务。返回 JSON 串 {ok: bool, result: str|error: str}。

    purge_root = 脚本落盘根目录（scripts/）：热更新换版本目录、以及跨业务的同名模块
    （如都叫 task.py）全靠它把 sys.modules 里的旧缓存清干净。
    error 最多保留堆栈尾部16000字符；执行器单独分批上报异常日志，结果字段仍用末行摘要。
    """
    try:
        result = _run(script_dir, purge_root, entry, ctx)
        return json.dumps({"ok": True, "result": result}, ensure_ascii=False, default=str)
    except Exception:
        return json.dumps({"ok": False, "error": traceback.format_exc()[-16000:]}, ensure_ascii=False)


def _run(script_dir, purge_root, entry, ctx):
    _prepare(script_dir, purge_root)
    name = entry[:-3] if entry.endswith(".py") else entry
    mod = importlib.import_module(name)
    cls = getattr(mod, "TaskClass", None)
    if cls is None:
        raise RuntimeError("入口 %s 未暴露 TaskClass（示例：TaskClass = MyTask）" % entry)
    task = cls(ctx)
    try:
        task.setup()
        return task.run()
    finally:
        task.teardown()


def initialize_script(script_dir, purge_root, ctx):
    """App lifecycle, separate from BaseTask.setup; missing init.py keeps old packages compatible."""
    try:
        _prepare(script_dir, purge_root)
        path = os.path.join(script_dir, "init.py")
        if not os.path.isfile(path):
            return json.dumps({"ok": True, "hook": None})
        # Load the actual package file, never an unrelated module named init on sys.path.
        spec = importlib.util.spec_from_file_location("_crawler_script_init", path)
        mod = importlib.util.module_from_spec(spec)
        sys.modules[spec.name] = mod
        spec.loader.exec_module(mod)
        initialize = getattr(mod, "initialize", None)
        if initialize is not None:
            if not callable(initialize):
                raise TypeError("init.py initialize 必须是函数")
            initialize(ctx)
        hook = getattr(mod, "HOOK", None)
        if hook is not None and not isinstance(hook, dict):
            raise TypeError("init.py HOOK 必须是 dict 或 None")
        return json.dumps({"ok": True, "hook": hook}, ensure_ascii=False, allow_nan=False)
    except Exception:
        return json.dumps({"ok": False, "error": traceback.format_exc()[-800:]}, ensure_ascii=False)


def _prepare(script_dir, purge_root):
    script_dir = os.path.abspath(script_dir)
    if not os.path.isdir(script_dir):
        raise RuntimeError("脚本目录不存在：" + script_dir)
    purge_root = os.path.abspath(purge_root)
    # sys.path 里脚本根下的旧目录（其他业务/历史版本）必须清掉：
    # 它们若排在前面，import main/task 会命中别的业务的同名文件（跨业务串台）
    sys.path[:] = [
        p for p in sys.path
        if not (isinstance(p, str) and os.path.abspath(p).startswith(purge_root + os.sep))
    ]
    sys.path.insert(0, script_dir)
    _purge(purge_root)


def _purge(purge_root):
    """清理脚本模块及无 __file__ 的命名空间包，避免不同业务的 pages 串台。"""
    def in_root(path):
        return isinstance(path, str) and os.path.abspath(path).startswith(purge_root + os.sep)

    for name, mod in list(sys.modules.items()):
        if not (
            in_root(getattr(mod, "__file__", None))
            or any(in_root(path) for path in (getattr(mod, "__path__", None) or ()))
        ):
            continue
        del sys.modules[name]
