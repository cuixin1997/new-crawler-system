"""Small, explicit XHS import workflow. Opening this window never consumes MQ."""
from __future__ import annotations

import copy
import datetime as dt
import json
from pathlib import Path
import queue
import re
import threading
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
from typing import Callable

from core import RabbitClient, parse_message
from gui import IngestorApp, settings_path
from xhs_parser import build_xhs_plan, normalize_xhs_config
from xhs_settings import load_local_settings, save_local_settings
from xhs_store import XhsStore, XhsWorker


TABLES = ("xhs_user", "xhs_note", "xhs_note_detail", "xhs_note_comment",
          "xhs_note_sub_comment", "xhs_user_detail", "xhs_note_source")
DEFAULT_RABBIT = {"host": "", "port": 5672, "username": "", "password": "",
                  "virtualHost": "/", "tls": False, "managementPort": 15672,
                  "managementTls": False}
DEFAULT_MYSQL = {"host": "", "port": 3306, "user": "", "password": "", "database": ""}
DEFAULT_CONFIG = {"source_id": "crawler_v2", "timezone": "+08:00",
                  "image_urls_format": "preserve", "business_rules": []}
DEMO_CONFIG = {**DEFAULT_CONFIG, "business_rules": [
    {"biz_code": "demo_xhs", "search_category": "DEMO", "demand_category": "演示", "node_id": 0}]}
DEMO_MESSAGE = {
    "schemaVersion": 1, "messageId": "demo-xhs-search-1", "taskId": 42,
    "runCount": 1, "level": 0, "bizCode": "demo_xhs", "targetApp": "com.xingin.xhs",
    "resourceType": "xhs", "createdAt": 1792742400,
    "sourceEndpoint": "so.xiaohongshu.com/api/sns/v10/search/notes",
    "sources": [{"sourceTaskId": 42, "sourceBizCode": "demo_xhs", "sourceWord": "沙发", "level": 0}],
    "sourcesTruncated": False,
    "data": {"code": 0, "success": True, "data": {"items": [
        {"model_type": "note", "note": {"id": "demo-note-1", "title": "合成沙发笔记",
         "desc": "用于离线解析预览", "liked_count": 3,
         "user": {"user_id": "demo-user-1", "nickname": "合成用户"}}}
    ]}},
}

_PRIVATE_KEY = re.compile(r"token|password|passwd|secret|authorization|cookie|raw[_-]?(?:json|body)|headers", re.I)
_QUERY_SECRET = re.compile(r"([?&](?:[^=&#\s]*(?:token|password|secret|auth|cookie)[^=&#\s]*)=)[^&#\s]*", re.I)
_NAMED_SECRET = re.compile(r"([\"']?(?:[\w.-]*(?:token|password|passwd|secret|authorization|cookie)[\w.-]*)[\"']?\s*[:=]\s*)(?:\"[^\"]*\"|'[^']*'|[^\s,;}&]+)", re.I)


def safe_text(value, secrets=(), limit=500) -> str:
    """Do not send credential or signed URL fragments to Tk widgets/logs."""
    text = str(value)
    for secret in secrets:
        if secret:
            text = text.replace(str(secret), "[已隐藏]")
    text = _QUERY_SECRET.sub(r"\1[已隐藏]", text)
    text = _NAMED_SECRET.sub(r"\1[已隐藏]", text)
    return text[:limit]


def preview_safe(value, secrets=()):
    if isinstance(value, dict):
        return {safe_text(k, secrets, 100): preview_safe(v, secrets)
                for k, v in value.items() if not _PRIVATE_KEY.search(str(k))}
    if isinstance(value, list):
        return [preview_safe(v, secrets) for v in value[:20]]
    if isinstance(value, str):
        # JSON stored inside another field can contain opaque auth data. Never render it.
        if value.lstrip().startswith(("{", "[")):
            try:
                return preview_safe(json.loads(value), secrets)
            except (ValueError, TypeError):
                return "[嵌套原文已隐藏]"
        return safe_text(value, secrets, 2000)
    return value


def public_settings(rabbit: dict, mysql: dict, xhs: dict) -> dict:
    """Export only supported settings; supplied or nested credential keys are ignored."""
    return {"version": 2, "mode": "xhs",
            "rabbit": {k: rabbit[k] for k in ("host", "port", "username", "virtualHost", "tls", "managementPort", "managementTls") if k in rabbit},
            "mysql": {k: mysql[k] for k in ("host", "port", "user", "database") if k in mysql},
            "xhs": normalize_xhs_config(copy.deepcopy(xhs))}


def local_settings_path() -> Path:
    return settings_path().with_name("xhs-settings.json")


class XhsIngestorApp(tk.Tk):
    _style = IngestorApp._style
    _config = IngestorApp._config
    _tree = staticmethod(IngestorApp._tree)

    def __init__(self, demo=False):
        super().__init__()
        self.demo = bool(demo)
        self.title("小红书数据入库 · MQ → MySQL" + (" · 离线演示" if demo else ""))
        self.geometry("1260x850")
        self.minsize(1050, 720)
        self.configure(bg="#F6F8FB")
        self.events = queue.Queue()
        self.worker = None
        self.job_running = False
        self.closing = False
        self.generation = 0
        self.preflight_generation = None
        self.preview_generation = None
        self.sample = None
        self.sample_origin = None
        self.plan = None
        self.queue_rows = []
        self.inbox_rows = []
        self.inbox_offset = 0
        self.business_rules = []
        self.displayed_matches = []
        self._secrets = []
        self._suspend_changes = True
        self._locked_widgets = []
        self.password_entries = {}
        self.password_buttons = {}
        self._after_id = None
        self._startup_after_id = None
        self._poll_after_id = None
        self._poll_running = False
        self._poll_serial = 0
        self._last_queue_update = None
        self._write_job_running = False
        self._write_snapshot = None
        self._pending_start = None
        self._start_serial = 0
        self._preparing = False
        self._retry_requested = None
        self._failed_queues = []
        self._saved_queue_names = []
        self._advanced_open = False
        self._rabbit_snapshot = None
        self._stats = {"imported": 0, "duplicate": 0, "failed": 0, "failed_attempts": 0, "rows": 0}
        self._style()
        style = ttk.Style(self)
        style.configure("TNotebook", borderwidth=0)
        style.configure("TNotebook.Tab", background="#EAF0FA", foreground="#526580", padding=(16, 8))
        style.map("TNotebook.Tab", background=[("selected", "#3B5CCC")], foreground=[("selected", "white")])
        self._variables()
        self._rabbit_snapshot = tuple(self._queue_scope().items())
        self._build()
        for variables in (self.rabbit_vars, self.mysql_vars, self.xhs_vars):
            for variable in variables.values():
                variable.trace_add("write", self._connection_changed)
        self._suspend_changes = False
        self.protocol("WM_DELETE_WINDOW", self._close)
        self._after_id = self.after(80, self._drain)
        if demo:
            self.load_demo()
        else:
            self.restore_settings()

    def _variables(self):
        def variables(values):
            return {k: tk.BooleanVar(value=v) if isinstance(v, bool) else tk.StringVar(value=str(v)) for k, v in values.items()}
        self.rabbit_vars = variables(DEFAULT_RABBIT)
        self.mysql_vars = variables(DEFAULT_MYSQL)
        self.xhs_vars = variables({k: v for k, v in DEFAULT_CONFIG.items() if k != "business_rules"})
        self.rule_vars = variables({"biz_code": "", "search_category": "", "demand_category": "", "node_id": 0})
        self.status = tk.StringVar(value="离线演示：不会连接 MQ 或 MySQL" if self.demo else "选择队列后点击开始，程序会自动检查并入库。")
        self.run_status = tk.StringVar(value="准备入库")
        self.run_help = tk.StringVar(value="首次使用先设置连接；已有配置可直接读取队列。")
        self.rabbit_summary = tk.StringVar(value="尚未设置消息来源")
        self.mysql_summary = tk.StringVar(value="尚未设置目标数据库")
        self.selection_summary = tk.StringVar(value="尚未选择队列")
        self.queue_update_status = tk.StringVar(value="尚未刷新")
        self.issue_title = tk.StringVar()
        self.issue_detail = tk.StringVar()
        self.issue_outcome = tk.StringVar()
        self.issue_next = tk.StringVar()
        self.metric_vars = {name: tk.StringVar(value="0") for name in ("imported", "duplicate", "failed", "failed_attempts", "rows")}
        self.run_stats = tk.StringVar(value="成功 0 · 重复 0 · 失败 0 · 写入 0 行")
        self.queue_summary = tk.StringVar(value="尚未读取队列")
        self.preflight_status = tk.StringVar(value="尚未预检")
        self.preview_status = tk.StringVar(value="尚未载入消息样本")
        self.inbox_status = tk.StringVar(value="失败")
        self.inbox_query = tk.StringVar()
        self.inbox_page = tk.StringVar(value="第 1 页")

    def _lockable(self, widget, state="normal"):
        self._locked_widgets.append((widget, state))
        return widget

    def _button(self, parent, text, command, lock=True, **options):
        button = ttk.Button(parent, text=text, command=command, **options)
        if lock:
            self._lockable(button)
        return button

    def _build(self):
        header = ttk.Frame(self, padding=(24, 14, 24, 6))
        header.pack(fill="x")
        ttk.Label(header, text="小红书数据入库", style="Title.TLabel").pack(side="left")
        ttk.Label(header, text="  离线演示 · 合成数据" if self.demo else "  选队列，点击开始", style="Sub.TLabel").pack(side="left", pady=(7, 0))
        self.save_button = self._button(header, "保存", self.save_settings)
        self.save_button.pack(side="right", padx=(6, 0))
        if self.demo:
            self.save_button.state(["disabled"])
        self._button(header, "连接设置", self.show_connections).pack(side="right", padx=(6, 0))
        self._button(header, "更多工具", self.toggle_diagnostics, lock=False).pack(side="right")
        ttk.Label(self, text="连接与业务自动检查 · 只有点击开始才会入库", style="Sub.TLabel", padding=(24, 0, 24, 6)).pack(anchor="w")
        self.tabs = ttk.Notebook(self)
        self.tabs.pack(fill="both", expand=True, padx=22, pady=(0, 8))
        for name, title in (("queues", "入库工作台"), ("connection", "连接设置"), ("rules", "业务识别"), ("preview", "可选预览"), ("inbox", "收据与重试"), ("log", "详细日志")):
            frame = ttk.Frame(self.tabs, padding=16)
            setattr(self, name + "_tab", frame)
            self.tabs.add(frame, text=title)
        self._connections()
        self._rules()
        self._queues()
        self._preview()
        self._inbox()
        self.log_text = self._text(self.log_tab)
        for frame in (self.connection_tab, self.rules_tab, self.preview_tab, self.inbox_tab, self.log_tab):
            self.tabs.hide(frame)
        self.tabs.select(self.queues_tab)
        ttk.Label(self, textvariable=self.status, style="Sub.TLabel", padding=(24, 0, 24, 10)).pack(fill="x")

    def show_home(self):
        self.tabs.select(self.queues_tab)
        if not self._advanced_open:
            self.tabs.hide(self.connection_tab)

    def show_connections(self):
        self.tabs.add(self.connection_tab)
        self.tabs.select(self.connection_tab)

    def show_diagnostic(self, frame):
        self.tabs.add(frame)
        self.tabs.select(frame)

    def toggle_diagnostics(self):
        self._advanced_open = not self._advanced_open
        frames = (self.connection_tab, self.rules_tab, self.preview_tab, self.inbox_tab, self.log_tab)
        if self._advanced_open:
            for frame in frames:
                self.tabs.add(frame)
        else:
            self.show_home()
            for frame in frames:
                self.tabs.hide(frame)

    def _connection_summaries(self):
        rabbit, mysql = self.rabbit_vars, self.mysql_vars
        self.rabbit_summary.set(safe_text(f"{rabbit['host'].get() or '尚未设置'}:{rabbit['port'].get()}  ·  {rabbit['virtualHost'].get() or '/'}", self._secrets, 110))
        self.mysql_summary.set(safe_text(f"{mysql['host'].get() or '尚未设置'}:{mysql['port'].get()}  /  {mysql['database'].get() or '未选择数据库'}", self._secrets, 110))

    def save_and_return(self):
        if self.save_settings():
            self.show_home()
            self.refresh_queues()

    def _fields(self, frame, specs, variables, connection):
        frame.columnconfigure(1, weight=1)
        for i, (key, label) in enumerate(specs):
            ttk.Label(frame, text=label).grid(row=i, column=0, sticky="w", padx=(0, 16), pady=8)
            if isinstance(variables[key], tk.BooleanVar):
                widget = ttk.Checkbutton(frame, text="启用", variable=variables[key])
            else:
                widget = ttk.Entry(frame, textvariable=variables[key], show="●" if key == "password" else "")
            widget.grid(row=i, column=1, sticky="ew", pady=8)
            self._lockable(widget)
            if key == "password":
                self.password_entries[connection] = widget
                button = self._button(frame, "显示", lambda name=connection: self.toggle_password(name), width=6)
                button.grid(row=i, column=2, padx=(8, 0), pady=8)
                self.password_buttons[connection] = button

    def toggle_password(self, connection):
        entry = self.password_entries[connection]
        visible = bool(entry.cget("show"))
        entry.configure(show="" if visible else "●")
        self.password_buttons[connection].configure(text="隐藏" if visible else "显示")

    def _connections(self):
        f = self.connection_tab
        f.columnconfigure((0, 1), weight=1)
        rabbit = ttk.LabelFrame(f, text="RabbitMQ", padding=16)
        rabbit.grid(row=0, column=0, sticky="nsew", padx=(0, 10))
        mysql = ttk.LabelFrame(f, text="目标 MySQL · 已有业务库", padding=16)
        mysql.grid(row=0, column=1, sticky="nsew", padx=(10, 0))
        self._fields(rabbit, [("host", "主机"), ("port", "AMQP 端口"), ("username", "用户名"), ("password", "密码"), ("virtualHost", "虚拟主机"), ("tls", "AMQP TLS"), ("managementPort", "管理端口"), ("managementTls", "管理 HTTPS")], self.rabbit_vars, "rabbit")
        self._fields(mysql, [("host", "主机"), ("port", "端口"), ("user", "用户名"), ("password", "密码"), ("database", "数据库名")], self.mysql_vars, "mysql")
        ttk.Label(mysql, text="业务表必须已经存在。\n初始化只创建工具的收据表和版本状态表。\n不会创建或修改七张业务表的结构。\n点击保存后，下次自动恢复连接与密码。", style="Sub.TLabel", justify="left").grid(row=6, column=0, columnspan=3, sticky="w", pady=(18, 0))
        bar = ttk.Frame(f)
        bar.grid(row=1, column=0, columnspan=2, sticky="ew", pady=(18, 10))
        for text, command in (("测试 MQ", self.test_rabbit), ("测试 MySQL", self.test_mysql), ("只读预检", self.preflight), ("初始化工具表…", self.initialize_store)):
            self._button(bar, text, command).pack(side="left", padx=(0, 8))
        self._button(bar, "保存并返回工作台", self.save_and_return, style="Accent.TButton").pack(side="right")
        self._button(bar, "导入配置…", self.load_settings).pack(side="right", padx=8)
        ttk.Label(f, textvariable=self.preflight_status, style="Sub.TLabel").grid(row=2, column=0, columnspan=2, sticky="w", pady=(0, 8))
        self.preflight_text = self._text(f, height=5, grid=True)

    def _rules(self):
        f = self.rules_tab
        f.columnconfigure(0, weight=1)
        f.rowconfigure(2, weight=1)
        options = ttk.LabelFrame(f, text="入库约定", padding=12)
        options.grid(row=0, column=0, sticky="ew")
        for i, (key, label) in enumerate((("source_id", "来源标识"), ("timezone", "时间偏移"), ("image_urls_format", "图片地址格式"))):
            ttk.Label(options, text=label).grid(row=0, column=i * 2, padx=(0, 8))
            if key == "image_urls_format":
                field = ttk.Combobox(options, textvariable=self.xhs_vars[key], values=("preserve", "json", "newline"), state="readonly", width=16)
                self._lockable(field, "readonly")
            else:
                field = ttk.Entry(options, textvariable=self.xhs_vars[key], width=20)
                self._lockable(field)
            field.grid(row=0, column=i * 2 + 1, sticky="ew", padx=(0, 18))
            options.columnconfigure(i * 2 + 1, weight=1)
        ttk.Label(f, text="载入消息后自动识别：bizCode / sourceBizCode → search_category，无需填写映射。", style="Sub.TLabel").grid(row=1, column=0, sticky="w", pady=(16, 8))
        frame, self.rules_tree = self._tree(f, ("biz_code", "search_category", "demand_category", "node_id", "match_type"), ("消息业务码", "自动关联分类", "需求类别", "节点编号", "识别依据"), [220, 220, 190, 110, 180], height=8)
        frame.grid(row=2, column=0, sticky="nsew")
        self.rules_tree.bind("<<TreeviewSelect>>", self._rule_selected)
        self._button(f, "高级：历史分类覆盖…", self.toggle_rule_editor).grid(row=3, column=0, sticky="w", pady=(12, 0))
        editor = self.rule_editor = ttk.LabelFrame(f, text="可选覆盖：仅用于需要沿用其他历史分类的业务", padding=12)
        editor.grid(row=4, column=0, sticky="ew", pady=(10, 0))
        editor.grid_remove()
        for i, (key, label) in enumerate((("biz_code", "业务码"), ("search_category", "搜索分类"), ("demand_category", "需求类别"), ("node_id", "节点编号"))):
            ttk.Label(editor, text=label).grid(row=0, column=i, sticky="w", pady=(0, 5))
            field = ttk.Entry(editor, textvariable=self.rule_vars[key])
            field.grid(row=1, column=i, sticky="ew", padx=(0, 10))
            editor.columnconfigure(i, weight=1)
            self._lockable(field)
        self._button(editor, "保存覆盖", self.apply_rule).grid(row=1, column=4, padx=(4, 6))
        self._button(editor, "恢复自动识别", self.delete_rule).grid(row=1, column=5)
        ttk.Label(f, text="消息未提供的需求类别和节点不猜测、不覆盖；新来源使用数据库默认值。", style="Sub.TLabel").grid(row=5, column=0, sticky="w", pady=(12, 2))

    def toggle_rule_editor(self):
        if self.rule_editor.winfo_manager():
            self.rule_editor.grid_remove()
        else:
            self.rule_editor.grid()

    def _queues(self):
        f = self.queues_tab
        f.columnconfigure(0, weight=1)
        f.rowconfigure(2, weight=1)
        connections = ttk.Frame(f)
        connections.grid(row=0, column=0, sticky="ew", pady=(0, 8))
        connections.columnconfigure((0, 1), weight=1)
        for column, title, variable in ((0, "消息来源", self.rabbit_summary), (1, "写入数据库", self.mysql_summary)):
            card = ttk.LabelFrame(connections, text=title, padding=(12, 8))
            card.grid(row=0, column=column, sticky="ew", padx=(0, 7) if column == 0 else (7, 0))
            ttk.Label(card, textvariable=variable).pack(anchor="w")
        bar = ttk.Frame(f)
        bar.grid(row=1, column=0, sticky="ew", pady=(0, 6))
        self._button(bar, "刷新队列", self.refresh_queues, lock=False).pack(side="left")
        self._button(bar, "全选", self.select_all_queues).pack(side="left", padx=(8, 0))
        self._button(bar, "清空选择", self.clear_queue_selection).pack(side="left", padx=8)
        ttk.Label(bar, textvariable=self.queue_update_status, style="Sub.TLabel").pack(side="left", padx=(3, 0))
        ttk.Label(bar, textvariable=self.selection_summary, style="Sub.TLabel").pack(side="right")
        frame, self.queues_tree = self._tree(f, ("checked", "name", "ready", "unacked", "total"), ("同步", "队列名称 · 点击勾选", "待入库", "处理中", "总数"), [55, 570, 90, 90, 80], height=7, selectmode="extended")
        frame.grid(row=2, column=0, sticky="nsew")
        self._lockable(self.queues_tree)
        self.queues_tree.bind("<Button-1>", self._queue_clicked)
        self.queues_tree.bind("<space>", self._queue_space)
        self.queues_tree.bind("<<TreeviewSelect>>", self._queue_selection_changed)
        self.queues_tree.column("checked", stretch=False, anchor="center")
        bottom = ttk.Frame(f)
        bottom.grid(row=3, column=0, sticky="ew", pady=(8, 4))
        titles = ttk.Frame(bottom)
        titles.pack(side="left", fill="x", expand=True)
        ttk.Label(titles, textvariable=self.run_status, font=("Microsoft YaHei UI", 12, "bold")).pack(anchor="w")
        ttk.Label(titles, textvariable=self.run_help, style="Sub.TLabel", wraplength=650).pack(anchor="w", pady=(3, 0))
        self.stop_button = ttk.Button(bottom, text="停止消费", command=self.stop_worker, state="disabled")
        self.stop_button.pack(side="right", padx=(8, 0))
        self.start_button = self._button(bottom, "开始入库", self.start_worker, style="Accent.TButton")
        self.start_button.pack(side="right")
        metrics = ttk.Frame(f)
        metrics.grid(row=4, column=0, sticky="ew", pady=(6, 0))
        metrics.columnconfigure((0, 1, 2, 3, 4), weight=1)
        for column, (key, title) in enumerate((("imported", "成功消息"), ("duplicate", "重复消息"), ("failed", "失败（去重）"), ("failed_attempts", "失败尝试"), ("rows", "写入行数"))):
            card = ttk.Frame(metrics, style="Card.TFrame", padding=(14, 7))
            card.grid(row=0, column=column, sticky="ew", padx=(0, 6) if column < 4 else 0)
            ttk.Label(card, text=title, style="Card.TLabel").pack(side="left")
            ttk.Label(card, textvariable=self.metric_vars[key], style="Card.TLabel", font=("Microsoft YaHei UI", 17, "bold")).pack(side="right")
        self.issue_frame = ttk.LabelFrame(f, text="需要处理", padding=(12, 8))
        self.issue_frame.grid(row=5, column=0, sticky="ew", pady=(8, 0))
        self.issue_frame.columnconfigure(0, weight=1)
        ttk.Label(self.issue_frame, textvariable=self.issue_title, foreground="#A63E28", font=("Microsoft YaHei UI", 10, "bold")).grid(row=0, column=0, sticky="w")
        ttk.Label(self.issue_frame, textvariable=self.issue_detail, wraplength=900).grid(row=1, column=0, sticky="w", pady=(2, 0))
        ttk.Label(self.issue_frame, textvariable=self.issue_outcome, style="Sub.TLabel", wraplength=900).grid(row=2, column=0, sticky="w", pady=(2, 0))
        actions = ttk.Frame(self.issue_frame)
        actions.grid(row=3, column=0, sticky="ew", pady=(6, 0))
        ttk.Label(actions, textvariable=self.issue_next, style="Sub.TLabel").pack(side="left")
        self.recover_button = ttk.Button(actions, text="重试", command=self.retry_failed_work)
        self.recover_button.pack(side="right")
        ttk.Button(actions, text="查看详细日志", command=lambda: self.show_diagnostic(self.log_tab)).pack(side="right", padx=8)
        self.issue_frame.grid_remove()

    def _preview(self):
        f = self.preview_tab
        bar = ttk.Frame(f)
        bar.pack(fill="x", pady=(0, 10))
        self._button(bar, "读取本地 JSON 样本", self.open_sample).pack(side="left")
        self._button(bar, "重新解析预览", self.preview).pack(side="left", padx=8)
        self._button(bar, "取一条并回队…", self.sample_queue).pack(side="left")
        ttk.Label(f, textvariable=self.preview_status, style="Sub.TLabel", wraplength=1120).pack(anchor="w", pady=(0, 12))
        pane = ttk.Panedwindow(f, orient="horizontal")
        pane.pack(fill="both", expand=True)
        left, self.tables_tree = self._tree(pane, ("table", "rows"), ("目标业务表", "计划行数"), [250, 90], height=10)
        right = ttk.Frame(pane)
        pane.add(left, weight=1)
        pane.add(right, weight=3)
        ttk.Label(right, text="所选表前 20 行 · 已移除令牌、请求头和原始 JSON 字段", style="Sub.TLabel").pack(anchor="w", padx=(12, 0), pady=(0, 8))
        self.preview_text = self._text(right)
        self.tables_tree.bind("<<TreeviewSelect>>", self._show_table)
        self._render_tables()

    def _inbox(self):
        f = self.inbox_tab
        bar = ttk.Frame(f)
        bar.pack(fill="x", pady=(0, 12))
        ttk.Label(bar, text="状态").pack(side="left")
        combo = ttk.Combobox(bar, textvariable=self.inbox_status, values=("失败", "成功", "全部"), state="readonly", width=10)
        combo.pack(side="left", padx=8)
        self._lockable(combo, "readonly")
        field = ttk.Entry(bar, textvariable=self.inbox_query, width=32)
        field.pack(side="left", padx=(0, 8))
        self._lockable(field)
        self._button(bar, "查询收据", lambda: self.refresh_inbox(True)).pack(side="left")
        self._button(bar, "解析所选收据", self.inspect_inbox).pack(side="left", padx=8)
        self._button(bar, "按当前规则重试…", self.retry_inbox).pack(side="left")
        frame, self.inbox_tree = self._tree(f, ("message_id", "queue", "status", "rows", "error"), ("消息编号", "来源队列", "状态", "写入行数", "错误摘要"), [230, 250, 90, 90, 400], height=12)
        frame.pack(fill="both", expand=True)
        page = ttk.Frame(f)
        page.pack(fill="x", pady=12)
        self._button(page, "上一页", lambda: self.page_inbox(-1)).pack(side="left")
        ttk.Label(page, textvariable=self.inbox_page).pack(side="left", padx=14)
        self._button(page, "下一页", lambda: self.page_inbox(1)).pack(side="left")
        ttk.Label(f, text="收据保存在目标库的工具表中，每页 50 条。失败消息可按当前业务规则重试；重复 messageId 会由工具去重。", style="Sub.TLabel").pack(anchor="w")

    @staticmethod
    def _text(parent, height=None, grid=False):
        frame = ttk.Frame(parent)
        options = {"height": height} if height else {}
        widget = tk.Text(frame, wrap="word", state="disabled", bg="white", fg="#334155", relief="flat", padx=12, pady=10, **options)
        scroll = ttk.Scrollbar(frame, orient="vertical", command=widget.yview)
        widget.configure(yscrollcommand=scroll.set)
        widget.pack(side="left", fill="both", expand=True)
        scroll.pack(side="right", fill="y")
        if grid:
            frame.grid(row=3, column=0, columnspan=2, sticky="nsew")
            parent.rowconfigure(3, weight=1)
        else:
            frame.pack(fill="both", expand=True)
        return widget

    @staticmethod
    def _set_text(widget, text):
        widget.configure(state="normal")
        widget.delete("1.0", "end")
        widget.insert("1.0", text)
        widget.configure(state="disabled")

    def _safe_error(self, error):
        return safe_text(str(error) or type(error).__name__, self._secrets)

    def _guard(self, function):
        try:
            return function()
        except Exception as error:
            self.status.set(self._safe_error(error))
            self._show_issue("操作未完成", self._safe_error(error), "当前操作未开始新的入库。", "检查提示后可在当前页面重试。", "连接设置", self.show_connections)
            return None

    def _active(self):
        return bool(self.worker and self.worker.is_alive())

    def _idle(self):
        if self._active():
            raise ValueError("请先停止消费，等待当前消息事务结束")
        if self.closing:
            raise ValueError("窗口正在关闭")
        if self._write_job_running:
            raise ValueError("正在写入已锁定的目标，请等待当前操作结束")
        if self._preparing:
            raise ValueError("正在准备入库，请等待检查完成或点击取消检查")

    def _offline(self):
        if self.demo:
            self.status.set("离线演示不会连接 MQ 或 MySQL，也不会消费、初始化或重试。")
            return True
        return False

    def _configs(self):
        rabbit, mysql = self._config(self.rabbit_vars), self._config(self.mysql_vars)
        self._secrets = [rabbit.get("password", ""), mysql.get("password", "")]
        return rabbit, mysql

    def _xhs_config(self):
        return normalize_xhs_config({**{k: v.get() for k, v in self.xhs_vars.items()}, "business_rules": copy.deepcopy(self.business_rules)})

    def _connection_changed(self, *_):
        if self._write_job_running and not self._suspend_changes:
            self._suspend_changes = True
            try:
                for group in ("rabbit", "mysql", "xhs"):
                    for key, variable in getattr(self, group + "_vars").items():
                        variable.set(self._write_snapshot[group][key])
            finally:
                self._suspend_changes = False
            self.status.set("写入进行中，目标连接和入库规则已锁定；完成后可修改。")
            return
        self._secrets = [self.rabbit_vars["password"].get(), self.mysql_vars["password"].get()]
        if not self._suspend_changes:
            snapshot = tuple(self._queue_scope().items())
            rabbit_changed = snapshot != self._rabbit_snapshot
            self._rabbit_snapshot = snapshot
            self._invalidate("配置已更新，下次点击开始时会自动检查。", clear_queues=rabbit_changed)
        self._connection_summaries()

    def _invalidate(self, reason, clear_queues=False):
        self._cancel_preparation()
        self._retry_requested = None
        self._failed_queues = []
        self.issue_frame.grid_remove()
        self.generation += 1
        self.preflight_generation = self.preview_generation = None
        self.sample = self.sample_origin = self.plan = None
        self._render_rules()
        self.preflight_status.set("配置已变化 · 预检已失效")
        self.preview_status.set("配置已变化 · 旧样本和预览已清除")
        self._set_text(self.preflight_text, "")
        self._set_text(self.preview_text, "")
        self._render_tables()
        self.inbox_rows = []
        self.inbox_offset = 0
        self.inbox_tree.delete(*self.inbox_tree.get_children())
        self.inbox_page.set("第 1 页")
        if clear_queues:
            self._saved_queue_names = []
            self.queue_rows = []
            self.queues_tree.delete(*self.queues_tree.get_children())
            self.queue_summary.set("配置已变化 · 请重新刷新队列")
            self._last_queue_update = None
            self.queue_update_status.set("连接已变化 · 等待读取")
        self._queue_selection_changed()
        self.status.set(reason)

    def _task(self, label: str, function: Callable, done: Callable | None = None, on_error=None, write=False, write_kind="business"):
        if self.job_running or self.closing:
            self.status.set("上一项操作仍在进行，请稍候。")
            return
        self.job_running = True
        generation = self.generation
        secrets = tuple(self._secrets)
        context = {"write": write, "write_kind": write_kind,
                   "target": safe_text(self.mysql_summary.get(), secrets, 180)}
        if write:
            self._write_snapshot = {group: {key: variable.get() for key, variable in getattr(self, group + "_vars").items()}
                                    for group in ("rabbit", "mysql", "xhs")}
            self._write_job_running = True
            self._set_locked(True)
        self.status.set(label + "…")
        events = self.events
        def execute():
            try:
                event = ("done", generation, done, function(), label, context)
            except Exception as error:
                safe = safe_text(str(error) or type(error).__name__, secrets)
                if write:
                    safe = {"error": safe, "database_outcome": getattr(error, "database_outcome", "unknown"),
                            "outcome": getattr(error, "ingest_outcome", "unknown"),
                            "phase": getattr(error, "ingest_phase", "database")}
                event = ("error", generation, safe, label, on_error, context)
            events.put(event)
        try:
            threading.Thread(target=execute, daemon=True, name="xhs-ingestor-ui-job").start()
        except Exception as failure:
            self.job_running = self._write_job_running = False
            self._write_snapshot = None
            if not self._active() and not self._preparing:
                self._set_locked(False)
            error = safe_text(str(failure) or type(failure).__name__, secrets)
            payload = {"error": error, "database_outcome": "not_written", "outcome": "not_started", "phase": "startup"} if write else error
            if on_error:
                on_error(payload)
            elif write:
                self._show_write_failure(label, payload, context)
            else:
                self.status.set(label + "未启动：" + error)
            return False

    def _drain(self):
        if self._after_id:
            self.after_cancel(self._after_id)
            self._after_id = None
        for _ in range(100):
            try:
                event = self.events.get_nowait()
            except queue.Empty:
                break
            try:
                if isinstance(event, dict):
                    self._worker_event(event)
                elif event[0] == "queue_poll":
                    self._queue_poll_finished(*event[1:])
                else:
                    context = event[5] if len(event) > 5 else {}
                    self.job_running = False
                    if context.get("write"):
                        self._write_job_running = False
                        self._write_snapshot = None
                        if not self._active() and not self._preparing:
                            self._set_locked(False)
                    if self.closing:
                        if context.get("write"):
                            outcome = "已完成" if event[0] == "done" else "结果需核对：" + self._write_outcome_text(event[2], context)
                            self._log((event[4] if event[0] == "done" else event[3]) + " · " + context.get("target", "") + " · " + outcome)
                        continue
                    if event[1] != self.generation and not context.get("write"):
                        if not self.closing:
                            self.status.set("配置已经改变，已忽略旧操作的返回结果。请重新操作。")
                        continue
                    if event[0] == "done":
                        previous_status = self.status.get()
                        handled = None
                        if event[2]:
                            handled = event[2](event[3])
                        if handled is not False and self.status.get() == previous_status:
                            self.status.set(event[4] + "完成")
                    else:
                        callback = event[4] if len(event) > 4 else None
                        if callback:
                            callback(event[2])
                        elif context.get("write"):
                            self._show_write_failure(event[3], event[2], context)
                        else:
                            self.status.set(event[3] + "失败：" + event[2])
                            self._show_issue(event[3] + "未完成", event[2], "此检查或诊断操作没有执行新的入库。", "保留当前配置和选择，处理原因后重试。", "连接设置", self.show_connections)
                        self._log(event[3] + "失败：" + (event[2].get("error", "") if isinstance(event[2], dict) else event[2]))
            except Exception as error:
                self.status.set(self._safe_error(error))
        if self.winfo_exists():
            self._after_id = self.after(80, self._drain)

    def _log(self, text):
        import time
        self.log_text.configure(state="normal")
        self.log_text.insert("end", time.strftime("%H:%M:%S ") + safe_text(text, self._secrets, 3000) + "\n")
        lines = int(self.log_text.index("end-1c").split(".")[0])
        if lines > 1200:
            self.log_text.delete("1.0", f"{lines - 1000}.0")
        self.log_text.see("end")
        self.log_text.configure(state="disabled")

    def _write_outcome_text(self, error, context=None):
        if (context or {}).get("write_kind") == "metadata":
            return "未执行业务写入；辅助表的准备结果将在重试时重新检查。"
        outcome = error.get("database_outcome", "unknown") if isinstance(error, dict) else "unknown"
        return {"not_written": "本次未提交业务写入；此前的成功记录保留。",
                "committed": "业务数据已提交，后续确认未完成；重试会按收据去重。"}.get(outcome,
                "本次提交结果尚未确认，可能已经写入；重试会核对原消息收据。")

    def _show_write_failure(self, label, error, context):
        detail = error.get("error", "未知错误") if isinstance(error, dict) else error
        self.status.set(label + "未完成，请核对原目标的实际结果。")
        self._show_issue(label + "未完成", detail + " · 目标：" + context.get("target", ""),
                         self._write_outcome_text(error, context), "处理原因后按原消息收据重试。", "查看收据", lambda: self.show_diagnostic(self.inbox_tab))
        self.show_home()

    def _store_call(self, mysql, xhs, method, *args, **kwargs):
        if self.demo:
            raise ValueError("离线演示禁止连接数据库")
        store = XhsStore(mysql, xhs)
        try:
            return getattr(store, method)(*args, **kwargs)
        finally:
            store.close()

    def _rabbit_call(self, rabbit, method, *args):
        if self.demo:
            raise ValueError("离线演示禁止连接 MQ")
        client = RabbitClient(rabbit)
        try:
            return getattr(client, method)(*args)
        finally:
            client.close()

    def test_rabbit(self):
        def run():
            if self._offline(): return
            self._idle()
            rabbit, _ = self._configs()
            self._task("测试 MQ 连接", lambda: self._rabbit_call(rabbit, "test"))
        self._guard(run)

    def test_mysql(self):
        def run():
            if self._offline(): return
            self._idle()
            _, mysql = self._configs()
            xhs = self._xhs_config()
            self._task("测试 MySQL 连接", lambda: self._store_call(mysql, xhs, "test"))
        self._guard(run)

    def initialize_store(self):
        def run():
            if self._offline(): return
            self._idle()
            _, mysql = self._configs()
            xhs = self._xhs_config()
            if not messagebox.askyesno("初始化工具表", "将在当前目标库创建或检查 _xhs_ingest_inbox 收据表和 _xhs_ingest_state 版本状态表。\n不会创建七张业务表，也不会消费 MQ。\n确认在所填数据库执行？", parent=self):
                return
            self.preflight_generation = None
            self.preflight_status.set("初始化后需重新预检")
            self._task("初始化工具表", lambda: self._store_call(mysql, xhs, "initialize"), lambda _: self._log("工具表初始化完成，可直接开始入库"), write=True, write_kind="metadata")
        self._guard(run)

    def preflight(self):
        def run():
            if self._offline(): return
            self._idle()
            self.preflight_generation = None
            _, mysql = self._configs()
            xhs = self._xhs_config()
            self._task("只读预检目标库", lambda: self._store_call(mysql, xhs, "preflight"), self._preflight_loaded)
        self._guard(run)

    def _preflight_loaded(self, result):
        if not isinstance(result, dict) or result.get("ok") is not True:
            raise ValueError("预检未通过，请检查业务表、工具表和字段类型")
        self.preflight_generation = self.generation
        self.preflight_status.set("只读预检通过 · 当前连接和规则有效")
        self._set_text(self.preflight_text, json.dumps(preview_safe(result, self._secrets), ensure_ascii=False, indent=2))

    def _render_rules(self):
        self.rules_tree.delete(*self.rules_tree.get_children())
        matches = {rule["biz_code"]: {**rule, "match_type": "override"} for rule in self.business_rules}
        if self.plan:
            matches.update({rule["biz_code"]: rule for rule in self.plan.get("business_matches", [])})
        self.displayed_matches = [matches[biz] for biz in sorted(matches)]
        for i, rule in enumerate(self.displayed_matches):
            values = [rule.get(key) if rule.get(key) is not None else "未提供" for key in ("biz_code", "search_category", "demand_category", "node_id")]
            values.append("历史分类覆盖" if rule["match_type"] == "override" else "消息业务编号")
            self.rules_tree.insert("", "end", iid=str(i), values=values)

    def _rule_selected(self, _=None):
        selection = self.rules_tree.selection()
        if selection and not self._active():
            rule = self.displayed_matches[int(selection[0])]
            for key, variable in self.rule_vars.items():
                value = rule.get(key)
                variable.set(value if value is not None else 0 if key == "node_id" else "")

    def apply_rule(self):
        def run():
            self._idle()
            rule = {key: variable.get().strip() for key, variable in self.rule_vars.items()}
            normalized = normalize_xhs_config({**{k: v.get() for k, v in self.xhs_vars.items()}, "business_rules": [rule]})
            rule = normalized["business_rules"][0]
            self.business_rules = [r for r in self.business_rules if r["biz_code"] != rule["biz_code"]] + [rule]
            self._render_rules()
            self._invalidate("历史分类覆盖已更新，请重新载入样本并预检。")
            return rule
        return self._guard(run)

    def delete_rule(self):
        def run():
            self._idle()
            selection = self.rules_tree.selection()
            if not selection: raise ValueError("请选择要恢复自动识别的业务")
            biz = self.displayed_matches[int(selection[0])]["biz_code"]
            if not any(rule["biz_code"] == biz for rule in self.business_rules):
                raise ValueError("所选业务已按消息编号自动识别，无需删除映射")
            self.business_rules = [rule for rule in self.business_rules if rule["biz_code"] != biz]
            self._render_rules()
            self._invalidate("已恢复按消息编号自动识别，请重新载入样本并预检。")
        self._guard(run)

    def refresh_queues(self):
        if self._offline(): return
        self._guard(lambda: self._poll_queue_stats(manual=True))

    def _schedule_queue_poll(self, delay_ms=5000):
        if self._poll_after_id:
            self.after_cancel(self._poll_after_id)
            self._poll_after_id = None
        if not self.closing and not self.demo and self._complete_connections():
            self._poll_after_id = self.after(delay_ms, self._poll_queue_stats)

    def _poll_queue_stats(self, manual=False):
        if self._poll_after_id:
            self.after_cancel(self._poll_after_id)
        self._poll_after_id = None
        if self.demo or self.closing:
            return
        if self._poll_running:
            if manual:
                self.queue_update_status.set("正在刷新…")
            return
        try:
            rabbit = self._config(self.rabbit_vars)
        except ValueError as error:
            self.queue_update_status.set("配置未完成 · 暂缓刷新")
            if manual:
                self.status.set(safe_text(error, self._secrets))
            self._schedule_queue_poll()
            return
        if not rabbit.get("host") or not rabbit.get("username"):
            if manual:
                self._show_issue("消息来源尚未设置", "填写消息来源后即可读取队列。", "这项操作只读统计，不消费消息。", "连接设置保存后会自动刷新。", "连接设置", self.show_connections)
            return
        self._poll_serial += 1
        serial, generation, scope = self._poll_serial, self.generation, self._queue_scope()
        self._poll_running = True
        self.queue_update_status.set("正在刷新…")
        events, secrets = self.events, tuple(self._secrets)
        def execute():
            client = None
            try:
                client = RabbitClient(rabbit)
                rows, error = client.queues(), None
            except Exception as failure:
                rows, error = None, safe_text(str(failure) or type(failure).__name__, secrets)
            finally:
                if client is not None:
                    try: client.close()
                    except Exception: pass
            events.put(("queue_poll", generation, scope, serial, rows, error))
        try:
            threading.Thread(target=execute, daemon=True, name="xhs-queue-statistics").start()
        except Exception as failure:
            self._poll_running = False
            self.queue_update_status.set("刷新未启动 · 保留上次统计")
            self._log("队列刷新线程未能启动：" + safe_text(failure, secrets))
            self._schedule_queue_poll()
            return
        return serial

    def _queue_poll_finished(self, generation, scope, serial, rows, error):
        if serial != self._poll_serial:
            return
        self._poll_running = False
        if self.closing:
            return
        if generation != self.generation or scope != self._queue_scope():
            self._schedule_queue_poll()
            return
        if error:
            previous = self._last_queue_update or "尚无成功读取"
            self.queue_update_status.set("刷新失败 · " + previous)
            self._log("队列统计刷新失败，保留上次快照：" + error)
        else:
            self._queues_loaded(rows)
            self._last_queue_update = dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).strftime("%H:%M:%S")
            self.queue_update_status.set("已更新 " + self._last_queue_update)
        self._schedule_queue_poll()

    def _queues_loaded(self, rows):
        selected = set(self._selected_queues()) if self.queue_rows else set(self._saved_queue_names)
        self.queue_rows = rows
        self.queues_tree.delete(*self.queues_tree.get_children())
        for i, row in enumerate(rows):
            total = row.get("messages", row.get("ready", 0) + row.get("unacknowledged", 0))
            self.queues_tree.insert("", "end", iid=str(i), values=("☐", safe_text(row["name"], self._secrets, 255), row.get("ready", 0), row.get("unacknowledged", 0), total))
        chosen = [str(i) for i, row in enumerate(rows) if row["name"] in selected]
        if chosen:
            self.queues_tree.selection_set(chosen)
        self._queue_selection_changed()
        self.queue_summary.set(f"{len(rows)} 个队列 · 待入库 {sum(r.get('ready', 0) for r in rows)} · 处理中 {sum(r.get('unacknowledged', 0) for r in rows)}")
        if not self._active() and not self._preparing and not self._write_job_running:
            self.run_help.set("勾选需要同步的队列，再点击开始；检查会自动完成。" if rows else "当前没有队列，请检查消息来源的虚拟主机和权限。")
            if not self.issue_frame.winfo_manager():
                self.status.set("队列已更新，勾选后可直接开始入库。" if rows else "当前虚拟主机没有可用队列。")

    def _queue_selection_changed(self, _=None):
        selected = set(self.queues_tree.selection())
        for index in self.queues_tree.get_children():
            self.queues_tree.set(index, "checked", "☑" if index in selected else "☐")
        names = self._selected_queues()
        if self.queue_rows:
            self._saved_queue_names = names
        ready = sum(int(self.queue_rows[int(index)].get("ready", 0)) for index in selected)
        unacked = sum(int(self.queue_rows[int(index)].get("unacknowledged", 0)) for index in selected)
        total = sum(int(self.queue_rows[int(index)].get("messages", self.queue_rows[int(index)].get("ready", 0) + self.queue_rows[int(index)].get("unacknowledged", 0))) for index in selected)
        self.selection_summary.set(f"已选 {len(names)} · 待入库 {ready} · 处理中 {unacked} · 总数 {total}")

    def _queue_clicked(self, event):
        if self._active() or self._preparing or self.queues_tree.instate(["disabled"]):
            return "break"
        index = self.queues_tree.identify_row(event.y)
        if index:
            if index in self.queues_tree.selection():
                self.queues_tree.selection_remove(index)
            else:
                self.queues_tree.selection_add(index)
            self.queues_tree.focus(index)
            self._queue_selection_changed()
            return "break"

    def _queue_space(self, _=None):
        if self._active() or self._preparing:
            return "break"
        index = self.queues_tree.focus()
        if index:
            if index in self.queues_tree.selection():
                self.queues_tree.selection_remove(index)
            else:
                self.queues_tree.selection_add(index)
            self._queue_selection_changed()
        return "break"

    def select_all_queues(self):
        if not self._active() and not self._preparing:
            self.queues_tree.selection_set(self.queues_tree.get_children())
            self._queue_selection_changed()

    def clear_queue_selection(self):
        if not self._active() and not self._preparing:
            self.queues_tree.selection_remove(self.queues_tree.selection())
            self._saved_queue_names = []
            self._queue_selection_changed()

    def _selected_queues(self):
        return [self.queue_rows[int(index)]["name"] for index in self.queues_tree.selection()]

    def sample_queue(self):
        def run():
            if self._offline(): return
            self._idle()
            selected = self._selected_queues()
            if len(selected) != 1: raise ValueError("请选择一个队列读取样本")
            rabbit, _ = self._configs()
            name = selected[0]
            if not messagebox.askyesno("读取一条并回队", "将从所选队列读取一条消息并立即回队，不确认删除、不入库。\n可能影响消息投递顺序。是否继续？", parent=self):
                return
            self._task("读取队列样本并回队", lambda: self._rabbit_call(rabbit, "sample", name), lambda message: self._sample_loaded(message, name))
        self._guard(run)

    def open_sample(self):
        def run():
            self._idle()
            path = filedialog.askopenfilename(parent=self, title="选择小红书 MQ 消息信封 JSON", filetypes=[("JSON 文件", "*.json"), ("所有文件", "*.*")])
            if not path: return
            file = Path(path)
            if file.stat().st_size > 64 * 1024 * 1024: raise ValueError("样本超过 64 MiB")
            self._sample_loaded(parse_message(file.read_bytes().removeprefix(b"\xef\xbb\xbf")), "本地文件")
        self._guard(run)

    def _sample_loaded(self, message, origin=None):
        self.sample = self.plan = None
        self.preview_generation = None
        self._set_text(self.preview_text, "")
        if not isinstance(message, dict):
            self.preview_status.set("队列为空或消息信封格式不正确")
            self._render_tables()
            raise ValueError("没有读取到 JSON 对象消息，请确认队列和样本格式")
        self.sample = copy.deepcopy(message)
        self.sample_origin = origin
        self.preview_status.set("已载入样本，等待解析")
        self.show_diagnostic(self.preview_tab)
        return self.preview()

    def preview(self):
        def run():
            self._idle()
            self.preview_generation = None
            self.plan = None
            self._render_rules()
            self._render_tables()
            self._set_text(self.preview_text, "")
            if self.sample is None: raise ValueError("请先载入消息样本")
            self.plan = build_xhs_plan(self.sample, self._xhs_config())
            self._render_rules()
            self.preview_generation = self.generation
            counts = {table: len(rows) for table, rows in self.plan["rows"].items()}
            total = sum(counts.values())
            warnings = "；".join(safe_text(w, self._secrets, 180) for w in self.plan.get("warnings", []))
            self.preview_status.set(f"来源 {safe_text(self.sample_origin or '本地样本', self._secrets, 120)} · 业务 {safe_text(self.plan.get('biz_code', ''), self._secrets, 80)} · 消息 {safe_text(self.plan.get('message_id', ''), self._secrets, 64)} · {safe_text(self.plan.get('kind', ''), self._secrets, 50)} · 计划 {total} 行" + (" · 合法空结果" if self.plan.get("empty") else "") + ("\n" + warnings if warnings else ""))
            self._render_tables()
            first = next((table for table in TABLES if counts.get(table)), TABLES[0])
            self.tables_tree.selection_set(first)
            self._show_table()
            self.status.set("解析预览完成，尚未写入数据库或消费 MQ。")
            return self.plan
        result = self._guard(run)
        if result is None:
            self.preview_status.set("解析未通过 · " + self.status.get())
        return result

    def _render_tables(self):
        self.tables_tree.delete(*self.tables_tree.get_children())
        rows = self.plan.get("rows", {}) if self.plan else {}
        for table in TABLES:
            self.tables_tree.insert("", "end", iid=table, values=(table, len(rows.get(table, [])) if self.plan else "—"))

    def _show_table(self, _=None):
        selected = self.tables_tree.selection()
        if not selected or not self.plan:
            return
        table = selected[0]
        rows = self.plan["rows"].get(table, [])
        safe_rows = [preview_safe(row, self._secrets) for row in rows[:20]]
        text = f"{table} · 共 {len(rows)} 行 · 显示前 {len(safe_rows)} 行\n\n" + json.dumps(safe_rows, ensure_ascii=False, indent=2, default=str)
        self._set_text(self.preview_text, text)

    def _set_locked(self, locked):
        for widget, state in self._locked_widgets:
            if isinstance(widget, ttk.Treeview):
                # Treeview does not support the state option, but the state flag blocks pointer selection.
                widget.state(["disabled"] if locked else ["!disabled"])
            else:
                widget.configure(state="disabled" if locked else state)
        if self.demo:
            self.save_button.state(["disabled"])

    def _show_issue(self, title, detail, outcome, next_text, recover_text, action):
        self.issue_title.set(safe_text(title, self._secrets, 200))
        self.issue_detail.set(safe_text(detail, self._secrets, 650))
        self.issue_outcome.set(safe_text(outcome, self._secrets, 350))
        self.issue_next.set(safe_text(next_text, self._secrets, 180))
        self.recover_button.configure(text=recover_text, command=action, state="normal")
        self.issue_frame.grid()

    def _cancel_preparation(self):
        self._start_serial += 1
        self._pending_start = None
        was_preparing = self._preparing
        self._preparing = False
        if was_preparing and not self._active() and not self._write_job_running:
            self._set_locked(False)
            self.stop_button.configure(text="停止消费", state="disabled")

    def _pending_is_current(self, serial):
        return (not self.closing and self._pending_start is not None
                and serial == self._start_serial
                and self._pending_start["generation"] == self.generation)

    def _prepare_start_call(self, rabbit, mysql, xhs, initialize_missing=False):
        result = self._store_call(mysql, xhs, "prepare_start", initialize_missing=initialize_missing)
        if result.get("needs_initialization"):
            return result
        self._rabbit_call(rabbit, "test")
        return result

    def _begin_start(self, queues):
        self._idle()
        self._retry_requested = None
        if self.job_running:
            raise ValueError("当前检查仍在完成，请稍候再点击开始")
        if not queues:
            raise ValueError("请先勾选需要入库的队列")
        rabbit, mysql = self._configs()
        if not all((rabbit.get("host"), rabbit.get("username"), mysql.get("host"), mysql.get("user"), mysql.get("database"))):
            self._show_issue("连接信息尚未填写完整", "需要设置消息来源和目标数据库。", "尚未读取消息，未执行业务写入。", "填写一次连接，保存后即可返回开始。", "填写连接", self.show_connections)
            self.status.set("请先填写连接信息。")
            return
        xhs = self._xhs_config()
        if not self.save_settings():
            return
        self._cancel_preparation()
        serial = self._start_serial
        self._pending_start = {"generation": self.generation, "rabbit": rabbit, "mysql": mysql,
                               "xhs": xhs, "queues": list(queues)}
        self._preparing = True
        self._set_locked(True)
        self.issue_frame.grid_remove()
        self.show_home()
        self.stop_button.configure(text="取消检查", state="normal")
        self.run_status.set("正在自动检查")
        self.run_help.set("检查消息连接、业务表和工具表，通过后直接开始入库。")
        self._task("自动检查连接和目标库", lambda: self._prepare_start_call(rabbit, mysql, xhs),
                   lambda result: self._prepared_start(serial, result),
                   on_error=lambda error: self._preparation_failed(serial, error))

    def _prepared_start(self, serial, result):
        if not self._pending_is_current(serial):
            return False
        if not isinstance(result, dict) or result.get("ok") is not True:
            return self._preparation_failed(serial, "目标库检查没有返回有效结果")
        if result.get("needs_initialization"):
            self.run_status.set("首次使用，需要准备工具表")
            self.run_help.set("点击下方“初始化并继续”，完成后会自动开始所选队列。")
            self.status.set("业务表检查通过，等待初始化工具表。")
            self._show_issue("首次使用，需要准备目标库", "需要创建两张辅助表，用来记住已处理消息，支持去重和恢复。", "现有业务表和数据保持，尚未开始消费。", "完成这一步后会自动继续。", "初始化并继续", self.initialize_and_start)
            return
        self._launch_prepared(serial)

    def initialize_and_start(self):
        if self.demo or self._pending_start is None or self.job_running:
            return
        serial = self._start_serial
        if not self._pending_is_current(serial):
            return
        pending = self._pending_start
        self.recover_button.configure(state="disabled")
        self.run_status.set("正在准备工具表")
        self.run_help.set("完成后会自动检查并开始，无需重新选择队列。")
        self._task("初始化工具表并检查连接",
                   lambda: self._prepare_start_call(pending["rabbit"], pending["mysql"], pending["xhs"], True),
                   lambda result: self._prepared_start(serial, result),
                   on_error=lambda error: self._preparation_failed(serial, error), write=True, write_kind="metadata")

    def _preparation_failed(self, serial, error):
        if not self._pending_is_current(serial):
            return False
        if isinstance(error, dict):
            error = error.get("error", "初始化未完成")
        self._cancel_preparation()
        self.run_status.set("检查未通过")
        self.run_help.set("配置和队列选择已保留，处理原因后可以直接重试。")
        self.status.set("开始前检查未通过：" + safe_text(error, self._secrets, 350))
        self._show_issue("暂时无法开始入库", error, "尚未消费消息，本次没有业务写入。", "检查连接、权限或目标表后重试。", "重新检查并开始", self.start_worker)

    def _launch_prepared(self, serial):
        if not self._pending_is_current(serial):
            return False
        pending = self._pending_start
        self._pending_start = None
        self._preparing = False
        self._stats = {"imported": 0, "duplicate": 0, "failed": 0, "failed_attempts": 0, "rows": 0}
        for variable in self.metric_vars.values():
            variable.set("0")
        self.run_stats.set("成功 0 · 重复 0 · 失败 0 · 写入 0 行")
        self._failed_queues = []
        self.issue_frame.grid_remove()
        try:
            self.worker = XhsWorker(pending["rabbit"], pending["mysql"], pending["xhs"], pending["queues"], self.events.put)
            self.worker.start()
        except Exception as error:
            self.worker = None
            self._set_locked(False)
            self.stop_button.configure(state="disabled", text="停止消费")
            self._show_issue("入库进程未能启动", self._safe_error(error), "没有开始消费消息。", "处理原因后直接重试。", "重新开始", self.start_worker)
            self.run_status.set("启动未完成")
            return
        self._set_locked(True)
        self.stop_button.configure(text="停止入库", state="normal")
        self.run_status.set("正在连接入库进程")
        self.run_help.set(f"已检查通过，准备同步 {len(pending['queues'])} 个队列。")
        self.status.set("检查通过，正在开始入库。")
        self._log(f"开始入库：{len(pending['queues'])} 个队列；自动识别业务编号")

    def start_worker(self):
        def run():
            if self._offline(): return
            self._begin_start(self._selected_queues())
        self._guard(run)

    def stop_worker(self):
        if self._preparing:
            self._cancel_preparation()
            self.issue_frame.grid_remove()
            self.run_status.set("已取消开始")
            self.run_help.set("选择已保留；已发出的检查完成后可再次开始。")
            self.status.set("已取消，检查完成后不会启动消费。")
            return
        if self.worker:
            self.worker.stop()
            self.run_status.set("停止中 · 等待当前消息事务结束")
            self.stop_button.configure(state="disabled")

    def _worker_event(self, event):
        kind = event.get("type", event.get("kind", ""))
        stats = event.get("stats")
        if isinstance(stats, dict):
            for target, key in (("imported", "imported"), ("duplicate", "duplicates"), ("failed", "failed"), ("failed_attempts", "failed_attempts"), ("rows", "rows")):
                if isinstance(stats.get(key), int) and stats[key] >= 0:
                    self._stats[target] = stats[key]
        else:
            if kind in self._stats and kind != "rows" and (kind != "failed" or event.get("queue") or event.get("message_id")):
                self._stats[kind] += 1
                if kind == "failed":
                    self._stats["failed_attempts"] += 1
            if kind == "imported":
                self._stats["rows"] += int(event.get("rows", 0))
        self.run_stats.set(f"成功 {self._stats['imported']} · 重复 {self._stats['duplicate']} · 失败 {self._stats['failed']}（尝试 {self._stats['failed_attempts']} 次） · 写入 {self._stats['rows']} 行")
        for key, variable in self.metric_vars.items():
            variable.set(str(self._stats[key]))
        labels = {"imported": "已入库", "duplicate": "重复消息", "failed": "失败", "retrying": "正在重试", "stopped": "消费已停止", "ready": "连接就绪"}
        counts = event.get("table_counts", {})
        detail = " · ".join(f"{table} {counts[table]}" for table in TABLES if table in counts)
        text = labels.get(kind, "状态")
        if event.get("queue"): text += " · " + safe_text(event["queue"], self._secrets, 120)
        if event.get("message_id"): text += " · 消息 " + safe_text(event["message_id"], self._secrets, 64)
        if detail: text += " · " + detail
        if event.get("error"): text += " · " + safe_text(event["error"], self._secrets)
        self._log(text)
        if kind == "ready":
            self.run_status.set("正在入库")
            self.run_help.set("消息逐条解析并提交；重复消息会自动去重。")
            self.status.set("连接就绪，正在同步所选队列。")
        elif kind == "retrying":
            self.run_help.set("连接暂时异常，程序正在自动重试；队列选择会保留。")
        elif kind == "failed":
            self.show_home()
            name = event.get("queue", "")
            if name and name not in self._failed_queues:
                self._failed_queues.append(name)
            phase = event.get("phase", "message")
            outcome = event.get("database_outcome", "unknown")
            if outcome == "committed":
                result_text = "业务数据已提交，但消息确认未完成；重试会按收据去重。"
            elif phase == "preflight" or event.get("outcome") == "not_started":
                result_text = "尚未开始读取消息，本次没有业务写入。"
            elif outcome == "not_written":
                result_text = "本次未提交业务写入，消息已保留在队列；此前成功记录仍保留。"
            else:
                result_text = "本次提交状态需要核对；未确认消息保留在队列，重试会按收据去重。"
            self.run_status.set("有队列需要处理" if name else "连接需要处理")
            self.run_help.set("失败队列已暂停，其余队列可继续；配置与选择都已保留。" if name else "查看下方原因，处理后直接重试。")
            self._show_issue("入库未完成" + (" · " + name if name else ""), event.get("error", "未知错误"), result_text,
                             "处理原因后可直接重试，无需重新取样或预检。", "停止并重试" if self._active() else "重试失败队列", self.retry_failed_work)
            self.status.set("发现需要处理的问题，详情和恢复操作在工作台。")
        if kind == "stopped":
            self.run_status.set("已停止 · 有失败队列" if self._failed_queues else "已停止")
            self.run_help.set("配置和队列选择已保留，处理原因后直接重试。" if self._failed_queues else "配置和队列选择已保留，可直接再次开始。")
            self.status.set("入库已停止，消息按已提交收据去重保存。")
            self._set_locked(False)
            self.stop_button.configure(state="disabled")
            if self._failed_queues:
                self.recover_button.configure(text="重试失败队列", command=self.retry_failed_work)
            if self._retry_requested:
                self.after(50, self._resume_retry)
            if not self.demo and not self.closing:
                self._schedule_queue_poll(100)

    def retry_failed_work(self):
        if self.demo or self.closing:
            return
        if self._preparing:
            return
        queues = list(dict.fromkeys(self._selected_queues() + self._failed_queues))
        if self._active():
            self._retry_requested = {"queues": queues, "generation": self.generation}
            self.recover_button.configure(state="disabled")
            self.run_help.set("正在停止当前入库，结束后自动重试；已成功消息会去重。")
            self.stop_worker()
        else:
            self._guard(lambda: self._begin_start(queues))

    def _resume_retry(self):
        request = self._retry_requested
        if not request or self.closing or request["generation"] != self.generation:
            self._retry_requested = None
            return
        if self._active() or self.job_running:
            self.after(80, self._resume_retry)
            return
        self._retry_requested = None
        self._guard(lambda: self._begin_start(request["queues"]))

    def refresh_inbox(self, reset=False):
        def run():
            if self._offline(): return
            self._idle()
            if reset: self.inbox_offset = 0
            _, mysql = self._configs()
            xhs = self._xhs_config()
            status = {"失败": "failed", "成功": "imported", "全部": ""}[self.inbox_status.get()]
            query_text, offset = self.inbox_query.get().strip(), self.inbox_offset
            self._task("查询收据", lambda: self._store_call(mysql, xhs, "list_messages", status=status, q=query_text, limit=50, offset=offset), self._inbox_loaded)
        self._guard(run)

    def _inbox_loaded(self, rows):
        self.inbox_rows = rows
        self.inbox_tree.delete(*self.inbox_tree.get_children())
        for i, row in enumerate(rows):
            values = (row.get("message_id", ""), row.get("queue_name", ""), row.get("status", ""), row.get("row_count", 0), row.get("error", ""))
            self.inbox_tree.insert("", "end", iid=str(i), values=tuple(safe_text(value, self._secrets) for value in values))
        self.inbox_page.set(f"第 {self.inbox_offset // 50 + 1} 页 · {len(rows)} 条")

    def page_inbox(self, direction):
        if self._offline(): return
        if direction > 0 and len(self.inbox_rows) < 50:
            self.status.set("已到最后一页")
            return
        if self.job_running:
            self.status.set("请等待当前查询完成")
            return
        self.inbox_offset = max(0, self.inbox_offset + direction * 50)
        self.refresh_inbox()

    def _selected_inbox(self):
        selected = self.inbox_tree.selection()
        if not selected: raise ValueError("请先选择一条收据")
        return self.inbox_rows[int(selected[0])]

    def inspect_inbox(self):
        def run():
            if self._offline(): return
            self._idle()
            row = self._selected_inbox()
            _, mysql = self._configs()
            xhs = self._xhs_config()
            self._task("读取收据消息", lambda: self._store_call(mysql, xhs, "get_message", row["message_id"]), lambda message: self._sample_loaded(message, row.get("queue_name", "收据")))
        self._guard(run)

    def retry_inbox(self):
        def run():
            if self._offline(): return
            self._idle()
            row = self._selected_inbox()
            if row.get("status") != "failed": raise ValueError("仅失败收据支持手动重试")
            _, mysql = self._configs()
            xhs = self._xhs_config()
            target = safe_text(f"{mysql.get('host', '')}:{mysql.get('port', '')} / {mysql.get('database', '')}", self._secrets, 180)
            if not messagebox.askyesno("按当前规则重试", "将自动识别业务编号并按当前入库约定重新解析此失败消息，写入目标业务表。\n成功后，同一 messageId 的 MQ 重投递会被去重。是否继续？", parent=self):
                return
            def done(result):
                self._log("重试完成 · " + safe_text(result.get("status", ""), self._secrets) + " · " + " · ".join(f"{key} {value}" for key, value in result.get("table_counts", {}).items() if key in TABLES))
                self.inbox_rows = []
                self.inbox_tree.delete(*self.inbox_tree.get_children())
                self.status.set("手工重试已完成 · 目标：" + target)
            self._task("按当前规则重试", lambda: self._store_call(mysql, xhs, "retry", row["message_id"]), done, write=True)
        self._guard(run)

    def load_demo(self):
        def run():
            self._idle()
            self._suspend_changes = True
            try:
                for key, variable in self.xhs_vars.items(): variable.set(DEMO_CONFIG[key])
                self.business_rules = copy.deepcopy(DEMO_CONFIG["business_rules"])
            finally:
                self._suspend_changes = False
            self._render_rules()
            self._invalidate("已载入合成业务映射，未连接任何服务。", clear_queues=True)
            self._queues_loaded([{"name": "demo_xhs_notes", "ready": 1, "unacknowledged": 0, "consumers": 0}])
            self.queues_tree.selection_set("0")
            self._sample_loaded(copy.deepcopy(DEMO_MESSAGE), "离线合成样本")
            if self.demo:
                self.show_home()
                if not self._advanced_open:
                    self.tabs.hide(self.preview_tab)
            self.status.set("已载入合成样本与演示映射，未连接服务、未写入数据库。")
        return self._guard(run)

    def save_settings(self):
        def run():
            self._idle()
            if self.demo:
                self.status.set("离线演示不保存本机配置，请正常启动工具后填写并保存。")
                return
            rabbit, mysql = self._configs()
            data = public_settings(rabbit, mysql, self._xhs_config())
            data["ui"] = {"selected_queues": self._selected_queues() if self.queue_rows else self._saved_queue_names,
                          "queue_scope": self._queue_scope()}
            save_local_settings(local_settings_path(), data,
                                {"rabbit": rabbit["password"], "mysql": mysql["password"]})
            self.status.set("已保存到本机，下次启动自动恢复连接、密码和入库约定。")
            return True
        return self._guard(run)

    def _queue_scope(self):
        return {key: self.rabbit_vars[key].get() for key in ("host", "port", "username", "virtualHost", "tls")}

    def _complete_connections(self):
        return all(self.rabbit_vars[key].get().strip() for key in ("host", "username")) and all(
            self.mysql_vars[key].get().strip() for key in ("host", "user", "database"))

    def apply_settings(self, data):
        self._apply_settings(data)

    def _apply_settings(self, data, passwords=None):
        self._idle()
        if not isinstance(data, dict) or not isinstance(data.get("xhs"), dict): raise ValueError("请选择小红书专用设置文件")
        xhs = normalize_xhs_config(data["xhs"])
        for key in ("rabbit", "mysql"):
            if not isinstance(data.get(key, {}), dict): raise ValueError("连接设置格式不正确")
        connections = {}
        for key, variables, defaults in (("rabbit", self.rabbit_vars, DEFAULT_RABBIT),
                                         ("mysql", self.mysql_vars, DEFAULT_MYSQL)):
            values = {}
            for name, variable in variables.items():
                value = (passwords or {}).get(key, "") if name == "password" else data.get(key, {}).get(name, defaults[name])
                if isinstance(variable, tk.BooleanVar):
                    if not isinstance(value, bool):
                        raise ValueError("连接设置中的开关必须为 true 或 false")
                elif not isinstance(value, (str, int)) or isinstance(value, bool):
                    raise ValueError("连接设置中的文本和端口格式不正确")
                values[name] = value
            connections[key] = values
        self._suspend_changes = True
        try:
            for key, variables in (("rabbit", self.rabbit_vars), ("mysql", self.mysql_vars)):
                for name, variable in variables.items():
                    # A partial import is a fresh connection profile, never a patch
                    # over the previous host/database/vhost or authentication flags.
                    variable.set(connections[key][name])
            for key, variable in self.xhs_vars.items(): variable.set(xhs[key])
            self.business_rules = copy.deepcopy(xhs["business_rules"])
        finally:
            self._suspend_changes = False
        self._secrets = [self.rabbit_vars["password"].get(), self.mysql_vars["password"].get()]
        self._rabbit_snapshot = tuple(self._queue_scope().items())
        for connection, entry in self.password_entries.items():
            entry.configure(show="●")
            self.password_buttons[connection].configure(text="显示")
        self._render_rules()
        self._invalidate("设置已载入。填写密码并保存后，可在工作台直接开始。", clear_queues=True)
        ui = data.get("ui", {})
        if isinstance(ui, dict) and ui.get("queue_scope") == self._queue_scope():
            names = ui.get("selected_queues", [])
            if isinstance(names, list) and len(names) <= 500 and all(isinstance(name, str) and 0 < len(name) <= 255 for name in names):
                self._saved_queue_names = list(dict.fromkeys(names))
        self._connection_summaries()

    def restore_settings(self):
        if self.demo:
            return
        def run():
            path = local_settings_path()
            if not path.exists():
                return
            data, passwords = load_local_settings(path)
            self._apply_settings(data, passwords)
            self.status.set("已自动恢复本机配置和队列选择，可直接开始入库。")
            if self._complete_connections():
                self.run_help.set("正在读取队列；勾选后可直接开始。")
                generation = self.generation
                self._startup_after_id = self.after(300, lambda: self._startup_refresh(generation))
        self._guard(run)

    def _startup_refresh(self, generation):
        self._startup_after_id = None
        if not self.demo and not self.closing and generation == self.generation and not self.job_running and not self._preparing and not self._active():
            self.refresh_queues()

    def load_settings(self):
        def run():
            self._idle()
            path = filedialog.askopenfilename(parent=self, title="载入小红书入库设置", filetypes=[("JSON 文件", "*.json")])
            if not path: return
            file = Path(path)
            if file.stat().st_size > 2 * 1024 * 1024: raise ValueError("设置文件超过 2 MiB")
            self.apply_settings(json.loads(file.read_text(encoding="utf-8-sig")))
        self._guard(run)

    def _close(self):
        if self.closing: return
        self._cancel_preparation()
        self._retry_requested = None
        if self._poll_after_id:
            self.after_cancel(self._poll_after_id)
            self._poll_after_id = None
        self.closing = True
        if self.job_running or self._active():
            self.stop_worker()
            self.status.set("等待当前操作和消息事务结束后关闭…")
            def wait():
                if self.job_running or self._active():
                    self.after(100, wait)
                else:
                    self.destroy()
            self.after(100, wait)
        else:
            self.destroy()

    def destroy(self):
        if getattr(self, "_destroyed", False):
            return
        self._destroyed = True
        self.closing = True
        self._cancel_preparation()
        self._retry_requested = None
        if self._poll_after_id:
            try: self.after_cancel(self._poll_after_id)
            except tk.TclError: pass
            self._poll_after_id = None
        if self._startup_after_id:
            try: self.after_cancel(self._startup_after_id)
            except tk.TclError: pass
            self._startup_after_id = None
        if self._after_id:
            try: self.after_cancel(self._after_id)
            except tk.TclError: pass
            self._after_id = None
        # Variable traces retain the window; release owned Tk variables on the UI
        # thread so later background-thread garbage collection cannot finalize them.
        variable_names = [name for name, value in vars(self).items() if isinstance(value, tk.Variable)]
        dictionaries = [value for value in vars(self).values() if isinstance(value, dict)
                        and value and all(isinstance(item, tk.Variable) for item in value.values())]
        for variable in [getattr(self, name) for name in variable_names] + [item for values in dictionaries for item in values.values()]:
            for modes, command in variable.trace_info():
                variable.trace_remove(modes, command)
        super().destroy()
        for name in variable_names:
            setattr(self, name, None)
        for values in dictionaries:
            values.clear()
