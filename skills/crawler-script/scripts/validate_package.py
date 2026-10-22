"""Read-only, dependency-free checks for a crawler script package; never imports it."""
from __future__ import annotations

import argparse
import ast
import inspect
import json
import os
from pathlib import Path
import re
import stat
import sys


RUNTIME_MODULES = {
    "base_task", "pyrunner", "native_app", "native_ui", "native_hook",
    "native_vision", "native_tasks",
}
FILE_MAX = 512 * 1024
PACKAGE_MAX = 4 * 1024 * 1024
DEFAULT_CATALOG = Path(__file__).resolve().parents[1] / "references" / "sdk-catalog.json"
LIMITATIONS = [
    "只读取文件和分析 AST；未导入或执行候选脚本，也未连接平台、数据库或设备。",
    "动态导入、别名、反射、跨函数数据流和运行时返回值不能完整静态验证。",
    "语法按 Python 3.12 检查；依赖提示不能证明目标 APK 已安装或支持该模块。",
    "通过不证明页面流程、数据完整性、队列确认或真机采集成功。",
]


class ConfigurationError(ValueError):
    pass


def diagnostic(code, message, path="", line=0):
    return {"code": code, "path": path, "line": line, "message": message}


def path_ok(path):
    return bool(re.fullmatch(r"[A-Za-z0-9_./-]{1,255}", path)) and all(
        part not in ("", ".", "..") for part in path.split("/"))


def is_link(path):
    info = path.lstat()
    return stat.S_ISLNK(info.st_mode) or bool(
        getattr(info, "st_file_attributes", 0) & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400))


def read_package(root, report):
    """Bound traversal and bytes, and reject links/junctions before following them."""
    files, total, directory_count = {}, 0, 0
    pending = [root]
    while pending:
        directory = pending.pop()
        directory_count += 1
        if directory_count > 1000:
            report["errors"].append(diagnostic("directory_limit", "目录数量超过 1000，停止遍历。"))
            break
        for path in sorted(directory.iterdir()):
            relative = path.relative_to(root).as_posix()
            if not path_ok(relative):
                report["errors"].append(diagnostic("path", "路径不符合平台相对路径规则。", relative))
                continue
            if is_link(path):
                report["errors"].append(diagnostic("link", "包内不能包含符号链接或目录联接。", relative))
                continue
            if path.is_dir():
                pending.append(path)
                continue
            if not path.is_file():
                report["errors"].append(diagnostic("file_type", "只支持普通 UTF-8 文本文件。", relative))
                continue
            report["checkedFiles"].append(relative)
            if len(report["checkedFiles"]) > 100:
                report["errors"].append(diagnostic("file_count", "文件数量超过 100，停止读取。"))
                return files
            with path.open("rb") as source:
                content = source.read(FILE_MAX + 1)
            total += len(content)
            if len(content) > FILE_MAX:
                report["errors"].append(diagnostic("file_size", "单文件超过 512 KiB。", relative))
                continue
            if total > PACKAGE_MAX:
                report["errors"].append(diagnostic("package_size", "整包超过 4 MiB，停止读取。"))
                return files
            try:
                files[relative] = content.decode("utf-8")
            except UnicodeDecodeError:
                report["errors"].append(diagnostic("encoding", "脚本仓库只支持 UTF-8 文本资源。", relative))
            top = relative.split("/", 1)[0]
            if top.removesuffix(".py") in RUNTIME_MODULES:
                report["errors"].append(diagnostic("runtime_shadow", "不能覆盖 APK 内置运行库模块。", relative))
    return files


def dotted(node):
    if isinstance(node, ast.Name):
        return [node.id]
    if isinstance(node, ast.Attribute):
        parent = dotted(node.value)
        return parent + [node.attr] if parent else []
    return []


def bound_names(target):
    if isinstance(target, ast.Name):
        return {target.id}
    if isinstance(target, (ast.Tuple, ast.List)):
        return set().union(*(bound_names(item) for item in target.elts))
    if isinstance(target, ast.Starred):
        return bound_names(target.value)
    return set()


def command_signature(command):
    kinds = {
        "positional_only": inspect.Parameter.POSITIONAL_ONLY,
        "positional_or_keyword": inspect.Parameter.POSITIONAL_OR_KEYWORD,
        "keyword_only": inspect.Parameter.KEYWORD_ONLY,
    }
    source = command["signature"]
    parsed = ast.parse("def f" + source[source.index("("):] + ": pass").body[0].args
    inferred = {arg.arg: "positional_only" for arg in parsed.posonlyargs}
    inferred.update({arg.arg: "positional_or_keyword" for arg in parsed.args})
    inferred.update({arg.arg: "keyword_only" for arg in parsed.kwonlyargs})
    result = []
    for parameter in command["parameters"]:
        kind = parameter.get("kind", inferred.get(parameter["name"]))
        default = object() if "=" in parameter["label"] else inspect.Parameter.empty
        result.append(inspect.Parameter(parameter["name"], kinds[kind], default=default))
    return inspect.Signature(result)


class PackageVisitor(ast.NodeVisitor):
    def __init__(self, path, tree, files, commands, capabilities, allow_import, report):
        self.path, self.files, self.commands = path, files, commands
        self.capabilities, self.allow_import, self.report = capabilities, allow_import, report
        self.task_classes = set()
        self.task_self = False
        self.page_task = False
        self.task_names, self.init_names, self.result_names = set(), set(), set()
        self.aliases = set()
        self.base_names = {"BaseTask", "base_task.BaseTask"}
        for node in ast.walk(tree):
            if isinstance(node, ast.ImportFrom) and node.module == "base_task":
                self.base_names.update(alias.asname or alias.name for alias in node.names if alias.name == "BaseTask")
            elif isinstance(node, ast.Import):
                self.base_names.update((alias.asname or alias.name) + ".BaseTask"
                                       for alias in node.names if alias.name == "base_task")
        classes = [node for node in ast.walk(tree) if isinstance(node, ast.ClassDef)]
        for _ in range(len(classes) + 1):
            for cls in classes:
                if any(".".join(dotted(base)) in self.base_names | self.task_classes for base in cls.bases):
                    self.task_classes.add(cls.name)

    def add(self, level, code, message, node):
        item = diagnostic(code, message, self.path, getattr(node, "lineno", 0))
        if item not in self.report[level]:
            self.report[level].append(item)

    def receiver(self, node):
        parts = dotted(node)
        if self.page_task and len(parts) >= 3 and parts[:2] == ["self", "task"]:
            return parts[2:]
        if parts and (parts[0] in self.task_names or (parts[0] == "self" and self.task_self)):
            return parts[1:]
        if len(parts) == 2 and parts[0] in self.init_names:
            return ["init", parts[1]]
        return None

    def command(self, node):
        parts = self.receiver(node)
        if not parts:
            return None, False
        if len(parts) == 1:
            return self.commands.get("task." + parts[0]), False
        if len(parts) == 2 and parts[0] in {"ui", "hook", "app", "vision", "tasks", "init"}:
            return self.commands.get(".".join(parts)), True
        return None, False

    def visit_ClassDef(self, node):
        previous = self.task_self, self.page_task, self.result_names
        self.task_self = node.name in self.task_classes
        self.page_task = any(isinstance(item, ast.AnnAssign) and dotted(item.target) in (["task"], ["self", "task"])
                             and ".".join(dotted(item.annotation)) in self.base_names | self.task_classes
                             for item in ast.walk(node))
        for method in node.body:
            if not isinstance(method, (ast.FunctionDef, ast.AsyncFunctionDef)):
                continue
            typed = {arg.arg for arg in method.args.posonlyargs + method.args.args + method.args.kwonlyargs
                     if ".".join(dotted(arg.annotation)) in self.base_names | self.task_classes}
            if any(isinstance(item, ast.Assign) and any(dotted(target) == ["self", "task"] for target in item.targets)
                   and isinstance(item.value, ast.Name) and item.value.id in typed for item in ast.walk(method)):
                self.page_task = True
        self.result_names = set()
        self.generic_visit(node)
        self.task_self, self.page_task, self.result_names = previous

    def visit_FunctionDef(self, node):
        previous = self.task_names, self.init_names, self.result_names, self.aliases
        self.task_names = {arg.arg for arg in node.args.posonlyargs + node.args.args + node.args.kwonlyargs
                           if ".".join(dotted(arg.annotation)) in self.base_names | self.task_classes}
        self.init_names = {arg.arg for arg in node.args.args[:1]} if self.path == "init.py" and node.name == "initialize" else set()
        self.result_names, self.aliases = set(), set()
        self.generic_visit(node)
        self.task_names, self.init_names, self.result_names, self.aliases = previous

    visit_AsyncFunctionDef = visit_FunctionDef

    def visit_Assign(self, node):
        self.record_assignment(node.targets, node.value, node)
        self.generic_visit(node)

    def visit_AnnAssign(self, node):
        self.record_assignment([node.target], node.value, node)
        if isinstance(node.target, ast.Name) and ".".join(dotted(node.annotation)) in self.base_names | self.task_classes:
            self.task_names.add(node.target.id)
        self.generic_visit(node)

    def record_assignment(self, targets, value, node):
        command = self.command(value.func)[0] if isinstance(value, ast.Call) else None
        names = set().union(*(bound_names(target) for target in targets))
        for name in names:
            self.result_names.discard(name)
            self.aliases.discard(name)
            self.task_names.discard(name)
            if command and command["id"] in {"app.open", "app.open_url", "app.restart"}:
                self.result_names.add(name)
            elif self.receiver(value) is not None:
                self.aliases.add(name)
                self.add("warnings", "sdk_alias", "SDK 别名的后续调用不能完整静态验证。", node)

    def visit_AugAssign(self, node):
        self.record_assignment([node.target], None, node)
        self.generic_visit(node)

    def visit_NamedExpr(self, node):
        self.record_assignment([node.target], node.value, node)
        self.generic_visit(node)

    def visit_Delete(self, node):
        self.record_assignment(node.targets, None, node)

    def visit_Lambda(self, node):
        shadowed = {arg.arg for arg in node.args.posonlyargs + node.args.args + node.args.kwonlyargs}
        self.lexical_scope(node, shadowed)

    def lexical_scope(self, node, shadowed):
        previous = self.result_names, self.task_names, self.init_names, self.task_self, self.page_task
        self.result_names = set()
        self.task_names = self.task_names - shadowed
        self.init_names = self.init_names - shadowed
        if "self" in shadowed:
            self.task_self = self.page_task = False
        self.generic_visit(node)
        self.result_names, self.task_names, self.init_names, self.task_self, self.page_task = previous

    def visit_ListComp(self, node):
        shadowed = {item.id for generator in node.generators for item in ast.walk(generator.target) if isinstance(item, ast.Name)}
        self.lexical_scope(node, shadowed)

    visit_SetComp = visit_ListComp
    visit_DictComp = visit_ListComp
    visit_GeneratorExp = visit_ListComp

    def uncertain_flow(self, node):
        # Never infer a return type across a branch, loop, exception or context manager.
        # The initial condition/iterable still sees the known incoming assignment.
        incoming = {"test", "iter", "subject"}
        for field in incoming:
            value = getattr(node, field, None)
            if isinstance(value, ast.AST):
                self.visit(value)
        if isinstance(node, (ast.With, ast.AsyncWith)):
            for item in node.items:
                self.visit(item.context_expr)
                if item.optional_vars is not None:
                    self.record_assignment([item.optional_vars], None, node)
                self.result_names.clear()
        self.result_names.clear()
        if isinstance(node, (ast.For, ast.AsyncFor)):
            self.record_assignment([node.target], None, node)
        for field, value in ast.iter_fields(node):
            if field in incoming or field == "items" and isinstance(node, (ast.With, ast.AsyncWith)):
                continue
            if isinstance(value, ast.AST):
                self.visit(value)
            elif isinstance(value, list):
                self.result_names.clear()
                for child in value:
                    if isinstance(child, ast.AST):
                        self.visit(child)
        self.result_names.clear()

    visit_If = uncertain_flow
    visit_For = uncertain_flow
    visit_AsyncFor = uncertain_flow
    visit_While = uncertain_flow
    visit_Try = uncertain_flow
    visit_TryStar = uncertain_flow
    visit_With = uncertain_flow
    visit_AsyncWith = uncertain_flow
    visit_Match = uncertain_flow

    def invalid_result_field(self, value, key, node):
        known = isinstance(value, ast.Name) and value.id in self.result_names
        if isinstance(value, ast.Call):
            command = self.command(value.func)[0]
            known = bool(command and command["id"] in {"app.open", "app.open_url", "app.restart"})
        if known and isinstance(key, ast.Constant) and key.value == "hookConfirmed":
            self.add("errors", "return_field", "应用命令返回 hookReady（True/False/None），没有 hookConfirmed。", node)

    def visit_Subscript(self, node):
        self.invalid_result_field(node.value, node.slice, node)
        self.generic_visit(node)

    def visit_Call(self, node):
        if isinstance(node.func, ast.Attribute) and node.func.attr == "get" and node.args:
            self.invalid_result_field(node.func.value, node.args[0], node)
        command, sdk_group = self.command(node.func)
        if command is None and sdk_group:
            self.add("errors", "sdk_method", "当前 SDK 目录没有这个方法。", node)
        elif command is not None:
            if command["kind"] != "method":
                self.add("errors", "sdk_property", "SDK 属性不能作为方法调用。", node)
            elif any(isinstance(arg, ast.Starred) for arg in node.args) or any(kw.arg is None for kw in node.keywords):
                self.add("warnings", "dynamic_arguments", "含 *args/**kwargs，无法完整校验 SDK 参数。", node)
            else:
                try:
                    signature = command_signature(command)
                    positional_only = {name for name, parameter in signature.parameters.items()
                                       if parameter.kind is inspect.Parameter.POSITIONAL_ONLY}
                    invalid = {kw.arg for kw in node.keywords} & positional_only
                    if invalid:
                        raise TypeError("这些参数只能按位置传入：" + ", ".join(sorted(invalid)))
                    bound = signature.bind(*[object() for _ in node.args], **{kw.arg: object() for kw in node.keywords})
                    del bound
                except TypeError as error:
                    self.add("errors", "sdk_arguments", str(error), node)
            self.check_capability(command, node)
        parts = dotted(node.func)
        if not self.page_task and parts[:2] == ["self", "task"] and len(parts) >= 4:
            self.add("warnings", "unproven_task", "self.task 未标注为 BaseTask，无法确认其 SDK 类型；按业务类型核对。", node)
        if parts and parts[0] in self.aliases:
            self.add("warnings", "sdk_alias", "SDK 别名的后续调用不能完整静态验证。", node)
        if parts in (["__import__"], ["importlib", "import_module"]):
            self.add("warnings", "dynamic_import", "动态导入的模块需要另行核对 APK 环境。", node)
        if parts == ["getattr"] and node.args and self.receiver(node.args[0]) is not None:
            self.add("warnings", "dynamic_sdk", "动态获取的 SDK 属性或方法不能完整静态验证。", node)
        self.generic_visit(node)

    def visit_Attribute(self, node):
        parts = dotted(node)
        if len(parts) == 2 and parts[0] in self.init_names and parts[1] not in {"getBizCode", "log"}:
            self.add("errors", "init_context", "初始化上下文只有 getBizCode/log，没有任务、UI 或上传能力。", node)
        receiver = self.receiver(node)
        if receiver in (["ui"], ["hook"]):
            needed = "accessibility" if receiver == ["ui"] else "hook"
            if needed not in self.capabilities:
                self.add("errors", "capability", "该调用需要声明能力：" + needed, node)
        self.generic_visit(node)

    def check_capability(self, command, node):
        group = command["group"]
        needed = {"ui": "accessibility", "hook": "hook"}.get(group)
        if group == "vision":
            if command["name"].startswith("click_"):
                needed = "accessibility"
            else:
                args = {kw.arg: kw.value for kw in node.keywords if kw.arg}
                names = [parameter["name"] for parameter in command["parameters"]]
                args.update({names[index]: value for index, value in enumerate(node.args) if index < len(names)})
                screenshot = args.get("screenshot_path", ast.Constant(None))
                if isinstance(screenshot, ast.Constant) and screenshot.value is None:
                    needed = "accessibility"
                elif not isinstance(screenshot, ast.Constant) and "accessibility" not in self.capabilities:
                    self.add("warnings", "dynamic_capability", "确认 screenshot_path 非空；自动截屏需要 accessibility。", node)
        if needed and needed not in self.capabilities:
            self.add("errors", "capability", "该调用需要声明能力：" + needed, node)

    def check_import(self, module, node, level=0):
        if level:
            parent = self.path.split("/")[:-1]
            if level > len(parent):
                self.add("errors", "relative_import", "相对导入超出当前包；根入口通常使用绝对导入。", node)
                return
            prefix = parent[:len(parent) - level + 1]
            target = "/".join(prefix + module.split("."))
            if not any(path == target + ".py" or path.startswith(target + "/") for path in self.files):
                self.add("errors", "local_import", "相对导入目标不在候选包中。", node)
            return
        first = module.split(".")[0]
        local = first + ".py" in self.files or any(path.startswith(first + "/") for path in self.files)
        target = module.replace(".", "/")
        if local and not any(path == target + ".py" or path.startswith(target + "/") for path in self.files):
            self.add("errors", "local_import", "导入的本地模块不在候选包中。", node)
        allowed = set(sys.stdlib_module_names) | RUNTIME_MODULES | {"requests"} | self.allow_import
        if not local and first not in allowed:
            self.add("warnings", "dependency", "未确认 APK 依赖：" + first + "；请核对后再用 --allow-import 声明。", node)

    def visit_Import(self, node):
        for alias in node.names:
            self.check_import(alias.name, node)

    def visit_ImportFrom(self, node):
        if node.module:
            self.check_import(node.module, node, node.level)
        else:
            for alias in node.names:
                self.check_import(alias.name, node, node.level)

    def visit_Raise(self, node):
        if isinstance(node.exc, ast.Call) and dotted(node.exc.func) == ["NotImplementedError"]:
            self.add("warnings", "unfinished", "存在未实现入口或步骤，不能作为业务采集完成交付。", node)
        self.generic_visit(node)


def validate_package(package, *, entry="app.py", capabilities="none", catalog=None, allow_import=()):
    if sys.version_info < (3, 12):
        raise ConfigurationError("请使用 Python 3.12 或更新版本运行校验器。")
    raw_root = Path(package).absolute()
    if not raw_root.is_dir() or is_link(raw_root):
        raise ConfigurationError("包目录必须是存在的普通目录，不能是链接或目录联接。")
    root = raw_root.resolve()
    if not path_ok(entry) or "/" in entry or not entry.endswith(".py"):
        raise ConfigurationError("entry 必须是根目录的 .py 文件名。")
    caps = {value.strip() for value in capabilities.split(",") if value.strip()}
    if not caps <= {"none", "accessibility", "hook"} or "none" in caps and len(caps) > 1:
        raise ConfigurationError("capabilities 只支持 none 或 accessibility,hook。")
    catalog = Path(catalog) if catalog else DEFAULT_CATALOG
    try:
        data = json.loads(catalog.read_text(encoding="utf-8"))
        commands = {command["id"]: command for command in data["commands"]}
        if len(commands) != len(data["commands"]):
            raise ValueError("重复的 SDK ID")
        for command in commands.values():
            if command["kind"] == "method":
                command_signature(command)
    except (OSError, ValueError, KeyError, TypeError, SyntaxError) as error:
        raise ConfigurationError("SDK 目录不可用或格式无效；请重新同步技能目录。") from error
    report = {"valid": False, "errors": [], "warnings": [], "checkedFiles": [],
              "catalogVersion": data.get("catalogVersion", "unknown"), "pythonTarget": "3.12",
              "limitations": LIMITATIONS.copy()}
    if sys.version_info[:2] != (3, 12):
        report["warnings"].append(diagnostic("host_python", "宿主不是 Python 3.12；标准库名称检查仅作提示，目标环境仍需核对。"))
    try:
        files = read_package(root, report)
    except OSError as error:
        raise ConfigurationError("无法完整读取包目录，请检查文件权限。") from error
    trees = {}
    for path, content in files.items():
        if not path.endswith(".py"):
            continue
        try:
            tree = ast.parse(content, filename=path, feature_version=(3, 12))
            compile(tree, path, "exec", dont_inherit=True)
            trees[path] = tree
        except (SyntaxError, ValueError) as error:
            report["errors"].append(diagnostic("syntax", getattr(error, "msg", str(error)), path, getattr(error, "lineno", 0) or 0))
    if entry not in files:
        report["errors"].append(diagnostic("entry", "候选包缺少入口文件。", entry))
    elif entry in trees:
        exports = any(isinstance(node, ast.ClassDef) and node.name == "TaskClass"
                      or isinstance(node, (ast.Assign, ast.AnnAssign)) and any(
                          isinstance(target, ast.Name) and target.id == "TaskClass"
                          for target in (node.targets if isinstance(node, ast.Assign) else [node.target]))
                      for node in trees[entry].body)
        if not exports:
            report["errors"].append(diagnostic("task_export", "入口需显式定义 TaskClass 或通过 TaskClass = ... 导出。", entry))
        entry_visitor = PackageVisitor(entry, trees[entry], files, commands, caps, set(), report)
        local_classes = {node.name: node for node in trees[entry].body if isinstance(node, ast.ClassDef)}
        for node in trees[entry].body:
            value = None
            if isinstance(node, ast.ClassDef) and node.name == "TaskClass":
                value = ast.Name(id=node.name)
            elif isinstance(node, (ast.Assign, ast.AnnAssign)) and any(
                isinstance(target, ast.Name) and target.id == "TaskClass"
                for target in (node.targets if isinstance(node, ast.Assign) else [node.target])):
                value = node.value
            if value is None:
                continue
            if isinstance(value, (ast.Constant, ast.Dict, ast.List, ast.Set, ast.Tuple, ast.Lambda)):
                report["errors"].append(diagnostic("task_class", "TaskClass 必须是任务类，不能是常量、容器或 lambda。", entry, node.lineno))
            elif isinstance(value, ast.Name) and value.id in local_classes:
                cls = local_classes[value.id]
                if value.id not in entry_visitor.task_classes:
                    level = "errors" if not cls.bases else "warnings"
                    report[level].append(diagnostic("task_base", "TaskClass 应继承 base_task.BaseTask；此处未确认继承关系。", entry, node.lineno))
            else:
                report["warnings"].append(diagnostic("dynamic_entry", "TaskClass 来自动态表达式或外部模块，需另行核实入口类型。", entry, node.lineno))
    for path, tree in trees.items():
        PackageVisitor(path, tree, files, commands, caps, {module.split(".")[0] for module in allow_import}, report).visit(tree)
    report["valid"] = not report["errors"]
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", help="待校验的完整脚本包目录（不会执行）")
    parser.add_argument("--entry", default="app.py")
    parser.add_argument("--capabilities", default="none")
    parser.add_argument("--catalog", type=Path, default=DEFAULT_CATALOG)
    parser.add_argument("--allow-import", action="append", default=[], metavar="MODULE")
    parser.add_argument("--json", action="store_true", help="输出机器可读结果")
    args = parser.parse_args(argv)
    try:
        report = validate_package(args.package, entry=args.entry, capabilities=args.capabilities,
                                  catalog=args.catalog, allow_import=args.allow_import)
    except ConfigurationError as error:
        report = {"valid": False, "errors": [diagnostic("configuration", str(error))], "warnings": [],
                  "checkedFiles": [], "catalogVersion": "unknown", "limitations": LIMITATIONS.copy()}
        code = 2
    else:
        code = 0 if report["valid"] else 1
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print("静态校验通过" if report["valid"] else "静态校验未通过")
        for level in ("errors", "warnings"):
            for item in report[level]:
                print(f"{level}: {item['path']}:{item['line']} [{item['code']}] {item['message']}")
        print(f"检查 {len(report['checkedFiles'])} 个文件；目录版本 {report['catalogVersion']}")
        print("未运行候选脚本；静态通过不代表真机或业务验收通过。")
    return code


if __name__ == "__main__":
    raise SystemExit(main())
