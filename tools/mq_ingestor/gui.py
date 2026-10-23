"""Tk desktop client. All network/SQL operations run outside the UI thread."""
from __future__ import annotations

import copy
import json
import os
from pathlib import Path
import queue
import threading
import time
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
from typing import Any, Callable

from core import (
    IngestWorker, MySqlStore, RabbitClient, detect_record_paths,
    parse_message, preview_rows, source_paths, suggest_mapping,
)


DEMO_MESSAGE = {
    "schemaVersion": 1, "messageId": "offline-demo-message-001",
    "sourceEndpoint": "example.invalid/api/notes", "bizCode": "DEMO",
    "targetApp": "demo.app", "taskId": 1, "runCount": 1,
    "createdAt": 1792717200,
    "data": {"data": {"items": [
        {"noteId": "demo-001", "title": "演示笔记：浅色客厅", "likeCount": 128,
         "user": {"nickname": "演示用户"}},
        {"noteId": "demo-002", "title": "演示笔记：原木餐厅", "likeCount": 64,
         "user": {"nickname": "演示用户"}},
    ]}},
}
DEMO_COLUMNS = [
    {"name": "note_id", "type": "varchar(64)", "nullable": False, "default": None, "generated": False, "primary": True},
    {"name": "title", "type": "varchar(255)", "nullable": False, "default": None, "generated": False, "primary": False},
    {"name": "like_count", "type": "bigint", "nullable": True, "default": None, "generated": False, "primary": False},
    {"name": "nickname", "type": "varchar(100)", "nullable": True, "default": None, "generated": False, "primary": False},
]


def settings_path() -> Path:
    base = Path(os.environ.get("LOCALAPPDATA") or Path.home() / ".local" / "share")
    return base / "CrawlerMqIngestor" / "settings.json"


def public_settings(rabbit: dict, mysql: dict, profiles: list[dict]) -> dict:
    """Settings exports are portable and intentionally omit all passwords."""
    return {"version": 1,
            "rabbit": {k: v for k, v in rabbit.items() if k != "password"},
            "mysql": {k: v for k, v in mysql.items() if k != "password"},
            "profiles": copy.deepcopy(profiles)}


class IngestorApp(tk.Tk):
    def __init__(self, demo: bool = False):
        super().__init__()
        self.demo = demo
        self.title("待入库消息 · RabbitMQ → MySQL" + (" · 离线演示" if demo else ""))
        self.geometry("1220x830")
        self.minsize(1000, 690)
        self.configure(bg="#F6F8FB")
        self.events: queue.Queue = queue.Queue()
        self.worker: IngestWorker | None = None
        self.job_running = False
        self.closing = False
        self.profiles: list[dict] = []
        self.sample: dict | None = None
        self.sample_origin: str | None = None
        self.schema: list[dict] = []
        self.schema_table = ""
        self.schema_connection = None
        self.mapping: list[dict] = []
        self.queue_rows: list[dict] = []
        self.inbox_rows: list[dict] = []
        self.inbox_offset = 0
        self._style()
        self._variables()
        self._build()
        self.protocol("WM_DELETE_WINDOW", self._close)
        self.after(80, self._drain)
        if demo:
            self.load_demo()

    def _style(self):
        s = ttk.Style(self)
        s.theme_use("clam")
        s.configure(".", font=("Microsoft YaHei UI", 10), background="#F6F8FB", foreground="#273449")
        s.configure("TFrame", background="#F6F8FB")
        s.configure("Card.TFrame", background="white")
        s.configure("Card.TLabel", background="white")
        s.configure("Title.TLabel", font=("Microsoft YaHei UI", 19, "bold"))
        s.configure("Sub.TLabel", foreground="#64748B")
        s.configure("Accent.TButton", background="#3B5CCC", foreground="white", padding=(14, 8))
        s.map("Accent.TButton", background=[("active", "#2D49AC"), ("disabled", "#CBD5E1")])
        s.configure("TButton", padding=(10, 6))
        s.configure("Treeview", rowheight=31, background="white", fieldbackground="white", borderwidth=0)
        s.configure("Treeview.Heading", background="#EDF1FA", foreground="#334155", font=("Microsoft YaHei UI", 10, "bold"))
        s.map("Treeview", background=[("selected", "#E4EBFF")], foreground=[("selected", "#243F9A")])
        s.configure("TNotebook.Tab", padding=(18, 10))
        s.configure("TLabelframe", background="#F6F8FB", bordercolor="#DCE3EE")
        s.configure("TLabelframe.Label", foreground="#334155", font=("Microsoft YaHei UI", 11, "bold"))

    def _variables(self):
        def variables(d):
            return {k: tk.BooleanVar(value=v) if isinstance(v, bool) else tk.StringVar(value=str(v)) for k, v in d.items()}
        self.rabbit_vars = variables({"host": "", "port": 5672, "username": "", "password": "", "virtualHost": "/", "tls": False, "managementPort": 15672, "managementTls": False})
        self.mysql_vars = variables({"host": "", "port": 3306, "user": "", "password": "", "database": ""})
        self.status = tk.StringVar(value="离线演示：不会连接 MQ 或 MySQL" if self.demo else "尚未连接。打开工具不会自动消费。")
        self.run_status = tk.StringVar(value="已停止")
        self.queue_total = tk.StringVar(value="—")
        self.queue_ready = tk.StringVar(value="—")
        self.queue_unacked = tk.StringVar(value="—")
        self.queue_consumers = tk.StringVar(value="—")
        self.run_stats = tk.StringVar(value="成功 0 条消息 · 重复 0 · 入库 0 行 · 失败 0")
        self.map_queue = tk.StringVar()
        self.map_table = tk.StringVar()
        self.record_path = tk.StringVar()
        self.write_mode = tk.StringVar(value="insert")
        self.edit_column = tk.StringVar()
        self.edit_path = tk.StringVar()
        self.inbox_status = tk.StringVar(value="全部")
        self.inbox_query = tk.StringVar()
        self.inbox_page = tk.StringVar(value="第 1 页")
        self.profile_summary = tk.StringVar(value="尚无已保存映射")
        self.mapping_reason = tk.StringVar(value="选中字段可查看自动匹配依据，并手动调整来源路径。")

    def _build(self):
        header = ttk.Frame(self, padding=(24, 18, 24, 8))
        header.pack(fill="x")
        ttk.Label(header, text="待入库消息", style="Title.TLabel").pack(side="left")
        ttk.Label(header, text="  RabbitMQ → 独立 MySQL", style="Sub.TLabel").pack(side="left", pady=(7, 0))
        ttk.Button(header, text="保存设置", command=self.save_settings).pack(side="right", padx=(6, 0))
        ttk.Button(header, text="载入设置", command=self.load_settings).pack(side="right")
        ttk.Label(self, text="先连接并预览映射，再手动开始消费。设置文件不保存密码。", style="Sub.TLabel", padding=(24, 0, 24, 12)).pack(anchor="w")
        self.tabs = ttk.Notebook(self)
        self.tabs.pack(fill="both", expand=True, padx=22, pady=(0, 10))
        self.connection_tab = ttk.Frame(self.tabs, padding=18)
        self.queues_tab = ttk.Frame(self.tabs, padding=18)
        self.mapping_tab = ttk.Frame(self.tabs, padding=16)
        self.preview_tab = ttk.Frame(self.tabs, padding=18)
        self.inbox_tab = ttk.Frame(self.tabs, padding=18)
        self.log_tab = ttk.Frame(self.tabs, padding=16)
        for frame, title in [(self.connection_tab, "连接设置"), (self.queues_tab, "队列与运行"), (self.mapping_tab, "字段映射"), (self.preview_tab, "数据预览"), (self.inbox_tab, "暂存与重试"), (self.log_tab, "运行日志")]:
            self.tabs.add(frame, text=title)
        self._connections()
        self._queues()
        self._mapping()
        self._preview()
        self._inbox()
        self.log_text = tk.Text(self.log_tab, wrap="word", state="disabled", bg="white", fg="#334155", relief="flat", padx=12, pady=12)
        self.log_text.pack(fill="both", expand=True)
        ttk.Label(self, textvariable=self.status, style="Sub.TLabel", padding=(24, 0, 24, 10), anchor="w").pack(fill="x")

    def _fields(self, frame, specs, variables):
        frame.columnconfigure(1, weight=1)
        for i, (key, label) in enumerate(specs):
            ttk.Label(frame, text=label).grid(row=i, column=0, sticky="w", padx=(0, 16), pady=9)
            if isinstance(variables[key], tk.BooleanVar):
                ttk.Checkbutton(frame, text="启用", variable=variables[key]).grid(row=i, column=1, sticky="w", pady=9)
            else:
                ttk.Entry(frame, textvariable=variables[key], show="●" if key == "password" else "").grid(row=i, column=1, sticky="ew", pady=9)

    def _connections(self):
        f = self.connection_tab
        f.columnconfigure((0, 1), weight=1)
        rabbit = ttk.LabelFrame(f, text="RabbitMQ 连接", padding=18)
        rabbit.grid(row=0, column=0, sticky="nsew", padx=(0, 10))
        mysql = ttk.LabelFrame(f, text="目标 MySQL · 独立业务库", padding=18)
        mysql.grid(row=0, column=1, sticky="nsew", padx=(10, 0))
        self._fields(rabbit, [("host", "主机"), ("port", "AMQP 端口"), ("username", "用户名"), ("password", "密码"), ("virtualHost", "虚拟主机"), ("tls", "AMQP TLS"), ("managementPort", "管理端口"), ("managementTls", "管理 HTTPS")], self.rabbit_vars)
        self._fields(mysql, [("host", "主机"), ("port", "端口"), ("user", "用户名"), ("password", "密码"), ("database", "数据库名")], self.mysql_vars)
        ttk.Label(mysql, text="选择已存在的业务表进行映射。\n初始化仅创建 _ingest_inbox 暂存表。\n密码仅用于本次窗口会话。", style="Sub.TLabel", justify="left").grid(row=5, column=0, columnspan=2, sticky="w", pady=(20, 12))
        buttons = ttk.Frame(f)
        buttons.grid(row=1, column=0, columnspan=2, sticky="ew", pady=(20, 10))
        ttk.Button(buttons, text="测试 MQ", command=self.test_rabbit).pack(side="left", padx=(0, 8))
        ttk.Button(buttons, text="测试 MySQL", command=self.test_mysql).pack(side="left", padx=(0, 8))
        ttk.Button(buttons, text="读取目标表", command=self.load_tables).pack(side="left", padx=(0, 8))
        ttk.Button(buttons, text="初始化暂存表", command=self.initialize_store).pack(side="left")
        ttk.Button(buttons, text="离线演示样本", command=self.load_demo).pack(side="right")
        ttk.Label(f, text="管理端口与 AMQP 端口可以不同；宝塔自定义映射请填写实际管理端口。", style="Sub.TLabel").grid(row=2, column=0, columnspan=2, sticky="w", pady=8)

    @staticmethod
    def _tree(parent, columns, labels, widths=None, height=10, selectmode="browse"):
        frame = ttk.Frame(parent)
        tree = ttk.Treeview(frame, columns=columns, show="headings", height=height, selectmode=selectmode)
        for i, (key, label) in enumerate(zip(columns, labels)):
            tree.heading(key, text=label)
            tree.column(key, width=(widths or [130] * len(columns))[i], minwidth=70, stretch=True)
        sy = ttk.Scrollbar(frame, orient="vertical", command=tree.yview)
        sx = ttk.Scrollbar(frame, orient="horizontal", command=tree.xview)
        tree.configure(yscrollcommand=sy.set, xscrollcommand=sx.set)
        tree.grid(row=0, column=0, sticky="nsew")
        sy.grid(row=0, column=1, sticky="ns")
        sx.grid(row=1, column=0, sticky="ew")
        frame.columnconfigure(0, weight=1)
        frame.rowconfigure(0, weight=1)
        return frame, tree

    def _queues(self):
        f = self.queues_tab
        metrics = ttk.Frame(f)
        metrics.pack(fill="x", pady=(0, 16))
        for i, (label, variable) in enumerate([("消息总数", self.queue_total), ("待消费", self.queue_ready), ("未确认", self.queue_unacked), ("消费者", self.queue_consumers)]):
            metrics.columnconfigure(i, weight=1)
            card = ttk.Frame(metrics, padding=14, style="Card.TFrame")
            card.grid(row=0, column=i, sticky="ew", padx=(0 if i == 0 else 6, 0 if i == 3 else 6))
            ttk.Label(card, text=label, style="Card.TLabel").pack(anchor="w")
            ttk.Label(card, textvariable=variable, style="Card.TLabel", font=("Microsoft YaHei UI", 22, "bold")).pack(anchor="w", pady=(5, 0))
        bar = ttk.Frame(f)
        bar.pack(fill="x", pady=(0, 10))
        ttk.Button(bar, text="刷新队列", command=self.refresh_queues).pack(side="left")
        ttk.Button(bar, text="取一条样本后回队", command=self.sample_queue).pack(side="left", padx=8)
        ttk.Button(bar, text="配置所选队列映射", command=self.select_queue_mapping).pack(side="left")
        frame, self.queues_tree = self._tree(f, ("name", "ready", "unacked", "consumers"), ("队列名称 · 可多选", "待消费", "未确认", "消费者"), [650, 100, 100, 90], height=9, selectmode="extended")
        frame.pack(fill="both", expand=True)
        ttk.Label(f, text="消息条数不等于笔记/评论行数。仅读取统计不会取走消息。", style="Sub.TLabel").pack(anchor="w", pady=10)
        bottom = ttk.LabelFrame(f, text="消费入库", padding=14)
        bottom.pack(fill="x", pady=(8, 0))
        ttk.Label(bottom, textvariable=self.run_status, font=("Microsoft YaHei UI", 12, "bold")).pack(side="left")
        self.stop_button = ttk.Button(bottom, text="停止消费", command=self.stop_worker, state="disabled")
        self.stop_button.pack(side="right", padx=(8, 0))
        self.start_button = ttk.Button(bottom, text="开始所选队列入库", style="Accent.TButton", command=self.start_worker)
        self.start_button.pack(side="right")
        ttk.Label(f, textvariable=self.run_stats, style="Sub.TLabel").pack(anchor="w", pady=(12, 2))
        ttk.Label(f, textvariable=self.profile_summary, style="Sub.TLabel").pack(anchor="w", pady=(4, 0))

    def _mapping(self):
        f = self.mapping_tab
        top = ttk.Frame(f)
        top.pack(fill="x")
        top.columnconfigure(1, weight=2)
        top.columnconfigure(3, weight=1)
        ttk.Label(top, text="来源队列").grid(row=0, column=0, padx=(0, 8), pady=5)
        self.queue_combo = ttk.Combobox(top, textvariable=self.map_queue)
        self.queue_combo.grid(row=0, column=1, sticky="ew", padx=(0, 16), pady=5)
        self.queue_combo.bind("<<ComboboxSelected>>", lambda _: self._restore_profile())
        ttk.Label(top, text="目标表").grid(row=0, column=2, padx=(0, 8), pady=5)
        self.table_combo = ttk.Combobox(top, textvariable=self.map_table, state="readonly")
        self.table_combo.grid(row=0, column=3, sticky="ew", pady=5)
        self.table_combo.bind("<<ComboboxSelected>>", lambda _: self.load_columns())
        ttk.Label(top, text="记录数组路径").grid(row=1, column=0, padx=(0, 8), pady=5)
        self.path_combo = ttk.Combobox(top, textvariable=self.record_path)
        self.path_combo.grid(row=1, column=1, sticky="ew", padx=(0, 16), pady=5)
        self.path_combo.bind("<<ComboboxSelected>>", lambda _: self._update_sources())
        ttk.Label(top, text="写入方式").grid(row=1, column=2, padx=(0, 8), pady=5)
        ttk.Combobox(top, textvariable=self.write_mode, values=["insert", "upsert"], state="readonly").grid(row=1, column=3, sticky="ew", pady=5)
        toolbar = ttk.Frame(f)
        toolbar.pack(fill="x", pady=10)
        for text, command in [("打开样本 JSON", self.open_sample), ("读取字段", self.load_columns), ("自动映射", self.auto_map), ("预览数据", self.preview), ("保存当前映射", self.save_mapping)]:
            ttk.Button(toolbar, text=text, command=command).pack(side="left", padx=(0, 6))
        split = ttk.Panedwindow(f, orient="horizontal")
        split.pack(fill="both", expand=True)
        left = ttk.LabelFrame(split, text="JSON 样本 · 仅作预览", padding=8)
        right = ttk.Frame(split)
        split.add(left, weight=1)
        split.add(right, weight=2)
        self.sample_text = tk.Text(left, wrap="none", width=32, height=11, relief="flat", bg="white", fg="#334155", font=("Consolas", 10))
        self.sample_text.pack(fill="both", expand=True)
        self.sample_text.configure(state="disabled")
        frame, self.mapping_tree = self._tree(right, ("column", "type", "path", "confidence"), ("目标字段", "MySQL 类型", "来源 JSON 路径", "自动匹配"), [130, 120, 210, 110], height=11)
        frame.pack(fill="both", expand=True)
        self.mapping_tree.bind("<<TreeviewSelect>>", self._select_mapping)
        edit = ttk.Frame(right)
        edit.pack(fill="x", pady=(10, 0))
        self.column_combo = ttk.Combobox(edit, textvariable=self.edit_column, state="readonly", width=17)
        self.column_combo.pack(side="left", padx=(0, 6))
        self.source_combo = ttk.Combobox(edit, textvariable=self.edit_path)
        self.source_combo.pack(side="left", fill="x", expand=True, padx=(0, 6))
        ttk.Button(edit, text="应用字段", command=self.apply_mapping).pack(side="left")
        ttk.Label(right, textvariable=self.mapping_reason, style="Sub.TLabel", wraplength=590).pack(anchor="w", pady=(8, 0))
        ttk.Label(f, text="来源路径默认相对于单条记录；$.messageId 等路径读取消息外层。留空表示不写该字段。", style="Sub.TLabel").pack(anchor="w", pady=(12, 4))
        ttk.Label(f, text="insert 保留数据库唯一键约束；upsert 按目标表已有主键/唯一索引更新。自动建议请先预览。", style="Sub.TLabel").pack(anchor="w")

    def _preview(self):
        ttk.Label(self.preview_tab, text="转换后的前 20 行", font=("Microsoft YaHei UI", 13, "bold")).pack(anchor="w")
        ttk.Label(self.preview_tab, text="预览只转换内存样本，不写 MySQL，不消费 MQ。", style="Sub.TLabel").pack(anchor="w", pady=(6, 14))
        self.preview_frame, self.preview_tree = self._tree(self.preview_tab, ("hint",), ("请先加载样本、选择目标表并配置字段映射",), [800], height=13)
        self.preview_frame.pack(fill="both", expand=True)
        ttk.Button(self.preview_tab, text="返回字段映射", command=lambda: self.tabs.select(self.mapping_tab)).pack(anchor="e", pady=(16, 0))

    def _inbox(self):
        f = self.inbox_tab
        bar = ttk.Frame(f)
        bar.pack(fill="x", pady=(0, 12))
        ttk.Combobox(bar, textvariable=self.inbox_status, values=["全部", "failed", "imported"], state="readonly", width=12).pack(side="left", padx=(0, 8))
        ttk.Entry(bar, textvariable=self.inbox_query, width=33).pack(side="left", padx=(0, 8))
        ttk.Button(bar, text="查询暂存记录", command=lambda: self.refresh_inbox(reset=True)).pack(side="left")
        ttk.Button(bar, text="载入所选原文", command=self.inspect_inbox).pack(side="right", padx=(8, 0))
        ttk.Button(bar, text="按已保存映射重试", command=self.retry_inbox).pack(side="right")
        frame, self.inbox_tree = self._tree(f, ("id", "queue", "status", "rows", "error"), ("消息 ID", "来源队列", "状态", "入库行数", "错误"), [210, 330, 90, 80, 250], height=12)
        frame.pack(fill="both", expand=True)
        page = ttk.Frame(f)
        page.pack(fill="x", pady=12)
        ttk.Button(page, text="上一页", command=lambda: self.page_inbox(-1)).pack(side="left")
        ttk.Label(page, textvariable=self.inbox_page).pack(side="left", padx=12)
        ttk.Button(page, text="下一页", command=lambda: self.page_inbox(1)).pack(side="left")
        ttk.Label(f, text="此处查看工具持久保存的记录，可分页检索；未接收的 MQ 消息仍在原队列。", style="Sub.TLabel").pack(anchor="w")
        ttk.Label(f, text="失败后停止消费。重试成功后，MQ 中同 messageId 再次投递会被去重确认。", style="Sub.TLabel").pack(anchor="w", pady=(5, 0))

    def _config(self, variables):
        result = {k: v.get() for k, v in variables.items()}
        for key in ("port", "managementPort"):
            if key in result:
                try:
                    result[key] = int(result[key])
                    if not 1 <= result[key] <= 65535:
                        raise ValueError
                except (TypeError, ValueError):
                    raise ValueError("端口必须为 1～65535 的整数") from None
        return result

    def _task(self, label: str, fn: Callable, done: Callable | None = None):
        if self.job_running or self.closing:
            self.status.set("上一项操作仍在进行，请稍候。")
            return
        self.job_running = True
        self.status.set(label + "…")
        def execute():
            try:
                self.events.put(("done", done, fn(), label))
            except Exception as error:
                self.events.put(("error", self._safe_error(error), label))
        threading.Thread(target=execute, daemon=True, name="ingestor-ui-job").start()

    def _safe_error(self, error: Exception) -> str:
        text = str(error) or type(error).__name__
        for secret in getattr(self, "_secrets", []):
            if secret:
                text = text.replace(secret, "[已隐藏]")
        return text[:500]

    def _configs(self):
        rabbit, mysql = self._config(self.rabbit_vars), self._config(self.mysql_vars)
        self._secrets = [rabbit.get("password", ""), mysql.get("password", "")]
        return rabbit, mysql

    def _drain(self):
        if self.closing and not self.winfo_exists():
            return
        for _ in range(100):
            try:
                event = self.events.get_nowait()
            except queue.Empty:
                break
            try:
                if isinstance(event, dict):
                    kind = event.get("kind")
                    if kind == "stats":
                        self.run_stats.set(f"成功 {event.get('imported', 0)} 条消息 · 重复 {event.get('duplicates', 0)} · 入库 {event.get('rows', 0)} 行 · 失败 {event.get('failed', 0)}")
                    elif kind == "stopped":
                        self._worker_stopped()
                    if event.get("message"):
                        self._log(str(event["message"]))
                elif event[0] == "done":
                    self.job_running = False
                    _, done, value, label = event
                    if done and not self.closing:
                        done(value)
                    if not self.closing:
                        self.status.set(label + "完成")
                elif event[0] == "error":
                    self.job_running = False
                    self.status.set(event[2] + "失败：" + event[1])
                    self._log(event[2] + "失败：" + event[1])
            except Exception as error:
                self.job_running = False
                self.status.set(self._safe_error(error))
        if self.winfo_exists():
            self.after(80, self._drain)

    def _log(self, text):
        self.log_text.configure(state="normal")
        self.log_text.insert("end", time.strftime("%H:%M:%S ") + text + "\n")
        lines = int(self.log_text.index("end-1c").split(".")[0])
        if lines > 1200:
            self.log_text.delete("1.0", f"{lines - 1000}.0")
        self.log_text.see("end")
        self.log_text.configure(state="disabled")

    def _guard(self, fn):
        try:
            return fn()
        except Exception as error:
            self.status.set(self._safe_error(error))
            return None

    def _store_call(self, config, method, *args, **kwargs):
        store = MySqlStore(config)
        try:
            return getattr(store, method)(*args, **kwargs)
        finally:
            store.close()

    def _rabbit_call(self, config, method, *args):
        client = RabbitClient(config)
        try:
            return getattr(client, method)(*args)
        finally:
            client.close()

    def _offline(self):
        if self.demo:
            self.status.set("离线演示模式不会连接服务。请正常启动工具后配置真实连接。")
            return True
        return False

    def test_rabbit(self):
        def run():
            if self._offline(): return
            r, _ = self._configs()
            self._task("测试 MQ", lambda: self._rabbit_call(r, "test"))
        self._guard(run)

    def test_mysql(self):
        def run():
            if self._offline(): return
            _, m = self._configs()
            self._task("测试 MySQL", lambda: self._store_call(m, "test"))
        self._guard(run)

    def load_tables(self):
        def run():
            if self._offline(): return
            _, m = self._configs()
            self._task("读取目标表", lambda: self._store_call(m, "tables"), self._tables_loaded)
        self._guard(run)

    def _tables_loaded(self, tables):
        self.schema, self.schema_table, self.schema_connection = [], "", None
        self.table_combo.configure(values=tables)
        self.tabs.select(self.mapping_tab)
        if tables and self.map_table.get() not in tables:
            self.map_table.set(tables[0])

    def load_columns(self):
        def run():
            if self.demo:
                self.schema = copy.deepcopy(DEMO_COLUMNS)
                self.schema_table = "demo_notes"
                self.schema_connection = "demo"
                self._render_mapping()
                return
            _, m = self._configs()
            table = self.map_table.get().strip()
            if not table:
                raise ValueError("请先读取并选择目标表")
            self._task("读取目标字段", lambda: (table, m, self._store_call(m, "columns", table)), self._columns_loaded)
        self._guard(run)

    def _columns_loaded(self, result):
        table, connection, columns = result
        if table != self.map_table.get().strip() or connection != self._config(self.mysql_vars):
            self.schema, self.schema_table, self.schema_connection = [], "", None
            raise ValueError("连接或目标表已改变，请重新读取字段")
        self.schema = columns
        self.schema_table, self.schema_connection = table, connection
        self.mapping = []
        profile = next((p for p in self.profiles if p.get("queue") == self.map_queue.get() and p.get("table") == table), None)
        if profile:
            self.mapping = copy.deepcopy(profile.get("columns", []))
        self._render_mapping()

    def initialize_store(self):
        def run():
            if self._offline(): return
            if self.worker and self.worker.is_alive():
                raise ValueError("请先停止消费")
            _, m = self._configs()
            if not messagebox.askyesno("初始化暂存表", "将在当前目标 MySQL 数据库创建工具专用 _ingest_inbox 表。\n不会创建或修改业务表结构。是否继续？", parent=self):
                return
            self._task("初始化暂存表", lambda: self._store_call(m, "initialize"))
        self._guard(run)

    def refresh_queues(self):
        def run():
            if self._offline(): return
            r, _ = self._configs()
            self._task("读取队列统计", lambda: self._rabbit_call(r, "queues"), self._queues_loaded)
        self._guard(run)

    def _queues_loaded(self, rows):
        self.queue_rows = rows
        self.queues_tree.delete(*self.queues_tree.get_children())
        for i, row in enumerate(rows):
            self.queues_tree.insert("", "end", iid=str(i), values=(row.get("name", ""), row.get("ready", row.get("messages_ready", "—")), row.get("unacknowledged", row.get("messages_unacknowledged", "—")), row.get("consumers", "—")))
        self.queue_combo.configure(values=[r.get("name", "") for r in rows])
        self.queue_total.set(str(sum(int(r.get("messages", 0) or 0) for r in rows)))
        self.queue_ready.set(str(sum(int(r.get("ready", r.get("messages_ready", 0)) or 0) for r in rows)))
        self.queue_unacked.set(str(sum(int(r.get("unacknowledged", r.get("messages_unacknowledged", 0)) or 0) for r in rows)))
        self.queue_consumers.set(str(sum(int(r.get("consumers", 0) or 0) for r in rows)))

    def _selected_queues(self):
        return [self.queue_rows[int(i)]["name"] for i in self.queues_tree.selection()]

    def select_queue_mapping(self):
        selected = self._selected_queues()
        if not selected:
            self.status.set("请先选择一个来源队列")
            return
        self.map_queue.set(selected[0])
        self._restore_profile()
        self.tabs.select(self.mapping_tab)

    def sample_queue(self):
        def run():
            if self._offline(): return
            if self.worker and self.worker.is_alive():
                raise ValueError("请先停止消费，再读取样本")
            selected = self._selected_queues()
            if len(selected) != 1:
                raise ValueError("请选择一个队列读取样本")
            r, _ = self._configs()
            if not messagebox.askyesno("读取样本", "会取出一条消息并立即放回原队列，不会入库或确认删除。\n该操作可能影响投递顺序。是否继续？", parent=self):
                return
            self.map_queue.set(selected[0])
            queue_name = selected[0]
            self._task("读取队列样本并回队", lambda: self._rabbit_call(r, "sample", queue_name), lambda message: self._remote_sample_loaded(message, queue_name))
        self._guard(run)

    def _remote_sample_loaded(self, message, queue_name):
        if self.map_queue.get().strip() != queue_name:
            raise ValueError("当前来源队列已改变，已忽略另一队列的样本，请重新读取")
        self._sample_loaded(message, origin=queue_name)

    def _sample_loaded(self, message, origin=None):
        if not isinstance(message, dict):
            raise ValueError("消息信封必须是 JSON 对象，或队列当前为空")
        self.sample = message
        self.sample_origin = origin
        text = json.dumps(message, ensure_ascii=False, indent=2)
        if len(text) > 100000:
            text = text[:100000] + "\n…显示已省略，映射仍使用完整样本。"
        self.sample_text.configure(state="normal")
        self.sample_text.delete("1.0", "end")
        self.sample_text.insert("1.0", text)
        self.sample_text.configure(state="disabled")
        paths = detect_record_paths(message)
        self.path_combo.configure(values=paths)
        if not self.record_path.get() or self.record_path.get() not in paths:
            self.record_path.set(paths[0] if paths else "")
        self._update_sources()
        self.tabs.select(self.mapping_tab)

    def open_sample(self):
        def run():
            path = filedialog.askopenfilename(parent=self, title="选择消息信封 JSON 样本", filetypes=[("JSON 文件", "*.json"), ("所有文件", "*.*")])
            if not path: return
            if Path(path).stat().st_size > 64 * 1024 * 1024:
                raise ValueError("样本超过 64 MiB")
            self._sample_loaded(parse_message(Path(path).read_bytes().removeprefix(b"\xef\xbb\xbf")))
        self._guard(run)

    def _update_sources(self):
        if self.sample is not None:
            try:
                self.source_combo.configure(values=source_paths(self.sample, self.record_path.get()))
            except (ValueError, KeyError, TypeError):
                self.source_combo.configure(values=[])

    def _profile(self):
        return {"queue": self.map_queue.get().strip(), "table": self.map_table.get().strip(), "record_path": self.record_path.get().strip(), "write_mode": self.write_mode.get(), "columns": [{"column": m["column"], "path": m.get("path", "")} for m in self.mapping if m.get("path")]}

    def _check_schema(self):
        if self.schema_table != self.map_table.get().strip() or not self.schema:
            raise ValueError("请先读取当前目标表的字段")
        if self.schema_connection != "demo" and self.schema_connection != self._config(self.mysql_vars):
            raise ValueError("MySQL 连接已改变，请重新读取目标表字段")
        if self.sample_origin and self.sample_origin != self.map_queue.get().strip():
            raise ValueError("样本来自另一队列，请先加载当前队列的样本")

    def auto_map(self):
        def run():
            if self.sample is None or not self.schema:
                raise ValueError("请先加载消息样本并读取目标字段")
            self._check_schema()
            self.mapping = suggest_mapping(self.sample, self.record_path.get(), self.schema)
            self._render_mapping()
            self.status.set("已生成候选映射，请检查未匹配字段并预览数据")
        self._guard(run)

    def _render_mapping(self):
        self.mapping_tree.delete(*self.mapping_tree.get_children())
        by_name = {m["column"]: m for m in self.mapping}
        self.column_combo.configure(values=[c["name"] for c in self.schema if not c.get("generated")])
        for column in self.schema:
            if column.get("generated"):
                continue
            name = column["name"]
            mapping = by_name.get(name, {})
            confidence = mapping.get("confidence", "")
            if isinstance(confidence, (int, float)):
                confidence = f"{confidence:.0%}" if confidence <= 1 else str(confidence)
            label = name + (" *" if not column.get("nullable", True) and column.get("default") is None else "")
            self.mapping_tree.insert("", "end", iid=name, values=(label, column.get("type", ""), mapping.get("path", ""), confidence or "待指定"), tags=("missing",) if not mapping.get("path") else ())
        self.mapping_tree.tag_configure("missing", foreground="#A46519")

    def _select_mapping(self, _=None):
        selected = self.mapping_tree.selection()
        if not selected: return
        name = selected[0]
        self.edit_column.set(name)
        self.edit_path.set(next((m.get("path", "") for m in self.mapping if m["column"] == name), ""))
        self.mapping_reason.set(next((m.get("reason", "手动指定或已保存的映射") for m in self.mapping if m["column"] == name), "未找到候选来源，请手动指定。"))

    def apply_mapping(self):
        name = self.edit_column.get()
        if not name:
            self.status.set("请先选择一个目标字段")
            return
        self.mapping = [m for m in self.mapping if m["column"] != name]
        self.mapping.append({"column": name, "path": self.edit_path.get().strip(), "confidence": "手动"})
        self._render_mapping()

    def preview(self):
        def run():
            if self.sample is None:
                raise ValueError("请先加载样本")
            self._check_schema()
            rows = preview_rows(self.sample, self._profile(), self.schema, limit=20)
            columns = list(rows[0]) if rows else []
            if not columns:
                raise ValueError("当前映射未生成数据行，请检查记录数组路径")
            self.preview_tree.configure(columns=columns)
            self.preview_tree.delete(*self.preview_tree.get_children())
            for column in columns:
                self.preview_tree.heading(column, text=column)
                self.preview_tree.column(column, width=max(140, 850 // max(1, len(columns))), minwidth=90)
            for row in rows:
                self.preview_tree.insert("", "end", values=[str(row.get(c, ""))[:500] for c in columns])
            self.tabs.select(self.preview_tab)
            self.status.set(f"预览 {len(rows)} 行；未写数据库")
            return rows
        return self._guard(run)

    def save_mapping(self):
        def run():
            profile = self._profile()
            if not profile["queue"] or not profile["table"]:
                raise ValueError("请指定来源队列及目标表")
            if self.sample is None or not self.schema:
                raise ValueError("保存前请加载样本和目标表结构")
            self._check_schema()
            preview_rows(self.sample, profile, self.schema, limit=20)
            self.profiles = [p for p in self.profiles if p.get("queue") != profile["queue"]] + [profile]
            self.profile_summary.set("已保存映射：" + "；".join(p["queue"] + " → " + p["table"] for p in self.profiles))
            self.status.set("映射已保存在当前会话，点击顶部“保存设置”可写入无密码模板")
        self._guard(run)

    def _restore_profile(self):
        profile = next((p for p in self.profiles if p.get("queue") == self.map_queue.get()), None)
        if not profile: return
        self.map_table.set(profile.get("table", ""))
        if self.schema_table != self.map_table.get():
            self.schema, self.schema_table, self.schema_connection = [], "", None
        self.record_path.set(profile.get("record_path", ""))
        self.write_mode.set(profile.get("write_mode", "insert"))
        self.mapping = copy.deepcopy(profile.get("columns", []))
        self._update_sources()
        self._render_mapping()

    def save_settings(self):
        def run():
            r, m = self._configs()
            path = filedialog.asksaveasfilename(parent=self, title="保存连接设置与映射（不含密码）", initialdir=str(settings_path().parent), initialfile="settings.json", defaultextension=".json", filetypes=[("JSON 文件", "*.json")])
            if not path: return
            Path(path).parent.mkdir(parents=True, exist_ok=True)
            with open(path, "w", encoding="utf-8") as stream:
                json.dump(public_settings(r, m, self.profiles), stream, ensure_ascii=False, indent=2)
            self.status.set("设置已保存，未保存密码")
        self._guard(run)

    def load_settings(self):
        def run():
            if self.worker and self.worker.is_alive():
                raise ValueError("请先停止消费")
            path = filedialog.askopenfilename(parent=self, title="载入连接设置与映射", filetypes=[("JSON 文件", "*.json")])
            if not path: return
            if Path(path).stat().st_size > 2 * 1024 * 1024:
                raise ValueError("设置文件过大")
            with open(path, encoding="utf-8-sig") as stream:
                data = json.load(stream)
            if not isinstance(data, dict) or not isinstance(data.get("profiles", []), list):
                raise ValueError("设置格式不正确")
            for key, variables in [("rabbit", self.rabbit_vars), ("mysql", self.mysql_vars)]:
                for k, v in data.get(key, {}).items():
                    if k in variables and k != "password":
                        variables[k].set(v)
                variables["password"].set("")
            self.profiles = data.get("profiles", [])
            self.schema, self.mapping, self.sample = [], [], None
            self.sample_origin = None
            self.schema_table, self.schema_connection = "", None
            self.table_combo.configure(values=[])
            self.profile_summary.set(f"已载入 {len(self.profiles)} 个映射；请重新填写两个连接密码")
            self.status.set("设置已载入，请输入密码后测试连接")
        self._guard(run)

    def start_worker(self):
        def run():
            if self._offline(): return
            if self.job_running:
                raise ValueError("请等待当前操作完成")
            if self.worker and self.worker.is_alive():
                raise ValueError("消费已在运行")
            selected = self._selected_queues()
            if not selected:
                raise ValueError("请先刷新并选择要消费的队列")
            profiles = [copy.deepcopy(p) for p in self.profiles if p.get("queue") in selected]
            missing = set(selected) - {p["queue"] for p in profiles}
            if missing:
                raise ValueError("所选队列尚未保存字段映射：" + "、".join(sorted(missing)))
            r, m = self._configs()
            self.worker = IngestWorker(r, m, profiles, self.events.put)
            self.worker.start()
            self.run_status.set("正在消费入库")
            self.start_button.configure(state="disabled")
            self.stop_button.configure(state="normal")
            self._log(f"手动开始消费 {len(profiles)} 个队列")
        self._guard(run)

    def stop_worker(self):
        if self.worker:
            self.worker.stop()
            self.run_status.set("停止中 · 等待当前消息事务结束")
            self.stop_button.configure(state="disabled")

    def _worker_stopped(self):
        self.run_status.set("已停止")
        self.start_button.configure(state="normal")
        self.stop_button.configure(state="disabled")

    def refresh_inbox(self, reset=False):
        def run():
            if self._offline(): return
            if reset: self.inbox_offset = 0
            _, m = self._configs()
            status = "" if self.inbox_status.get() == "全部" else self.inbox_status.get()
            query_text, offset = self.inbox_query.get().strip(), self.inbox_offset
            self._task("查询暂存记录", lambda: self._store_call(m, "list_messages", status=status, q=query_text, limit=50, offset=offset), self._inbox_loaded)
        self._guard(run)

    def _inbox_loaded(self, rows):
        self.inbox_rows = rows
        self.inbox_tree.delete(*self.inbox_tree.get_children())
        for i, row in enumerate(rows):
            self.inbox_tree.insert("", "end", iid=str(i), values=(row.get("message_id", ""), row.get("queue_name", ""), row.get("status", ""), row.get("row_count", 0), row.get("error", "")))
        self.inbox_page.set(f"第 {self.inbox_offset // 50 + 1} 页 · {len(rows)} 条")

    def page_inbox(self, direction):
        if direction > 0 and len(self.inbox_rows) < 50:
            self.status.set("已到最后一页")
            return
        self.inbox_offset = max(0, self.inbox_offset + direction * 50)
        self.refresh_inbox()

    def _selected_inbox(self):
        selected = self.inbox_tree.selection()
        if not selected:
            raise ValueError("请先选择一条暂存记录")
        return self.inbox_rows[int(selected[0])]

    def inspect_inbox(self):
        def run():
            if self._offline(): return
            row = self._selected_inbox()
            _, m = self._configs()
            self.map_queue.set(row["queue_name"])
            self._restore_profile()
            queue_name = row["queue_name"]
            self._task("读取暂存原文", lambda: self._store_call(m, "get_message", row["message_id"]), lambda message: self._remote_sample_loaded(message, queue_name))
        self._guard(run)

    def retry_inbox(self):
        def run():
            if self._offline(): return
            if self.worker and self.worker.is_alive():
                raise ValueError("请先停止消费后再重试")
            row = self._selected_inbox()
            if row.get("status") != "failed":
                raise ValueError("仅失败记录需要手动重试")
            profile = next((copy.deepcopy(p) for p in self.profiles if p.get("queue") == row["queue_name"]), None)
            if not profile:
                raise ValueError("该队列尚无保存的字段映射")
            _, m = self._configs()
            self._task("重试入库", lambda: self._store_call(m, "retry", row["message_id"], profile), lambda result: self._log(f"重试完成：{result.get('status')}，{result.get('rows', 0)} 行"))
        self._guard(run)

    def load_demo(self):
        if self.worker and self.worker.is_alive():
            self.status.set("请先停止消费")
            return
        self.map_queue.set("demo_notes_queue")
        self.map_table.set("demo_notes")
        self.table_combo.configure(values=["demo_notes"])
        self.schema = copy.deepcopy(DEMO_COLUMNS)
        self.schema_table, self.schema_connection = "demo_notes", "demo"
        self._sample_loaded(copy.deepcopy(DEMO_MESSAGE), origin="demo_notes_queue")
        self.record_path.set("data.data.items[]")
        self.auto_map()
        self._update_sources()
        self.status.set("已加载合成样本，未连接任何服务。可以预览自动映射。")

    def _close(self):
        if self.closing: return
        self.closing = True
        if self.job_running or (self.worker and self.worker.is_alive()):
            self.stop_worker()
            self.status.set("正在等待当前操作及消息事务结束，随后关闭窗口…")
            def wait():
                if self.job_running or (self.worker and self.worker.is_alive()):
                    self.after(100, wait)
                else:
                    self.destroy()
            self.after(100, wait)
        else:
            self.destroy()
