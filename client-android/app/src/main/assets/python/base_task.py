"""脚本包基类：所有业务脚本的 TaskClass 继承它。

执行器把 RunContext 注入进来，脚本通过 BaseTask 的属性与方法工作：

    class MyTask(BaseTask):
        def run(self):
            self.log("开始")
            if self.timeout_reached():
                return
            return {"count": 42}

能力对象（按脚本包声明的 capabilities 提供，未声明/未就绪时访问会抛可读错误）：
    self.ui    无障碍操作（M3）
    self.hook  OkHttp HOOK 数据通道（M4）

任务内置命令（无需额外 capabilities，由执行器的 Java 实现）：
    self.app   打开/停止/重启应用与应用信息查询，仅在当前任务有效期内可用
    self.tasks 授权任务查询、下一级详情任务创建、JSON 上传到后端消息队列
"""

import json


class BaseTask:
    """一个业务任务的一次执行实例（串行执行，实例不复用）。"""

    name = "未命名任务"

    def __init__(self, ctx):
        self.ctx = ctx
        self.task_id = ctx.getTaskId()
        self.biz_code = ctx.getBizCode()
        try:
            self.params = json.loads(ctx.getParamsJson() or "{}")
        except ValueError:
            self.params = {}
        self.timeout_seconds = ctx.getTimeoutSeconds()
        self.run_count = int(ctx.getRunCount()) if hasattr(ctx, "getRunCount") else 0
        self.level = int(ctx.getLevel()) if hasattr(ctx, "getLevel") else -1
        self.parent_task_id = int(ctx.getParentTaskId()) if hasattr(ctx, "getParentTaskId") else 0
        self._native_app = None
        self._native_ui = None
        self._native_hook = None
        self._native_vision = None
        self._native_tasks = None

    # ---- 日志（批量上报云端任务日志） ----

    def log(self, msg):
        self.ctx.log(str(msg))

    # ---- 超时自查（长循环里主动检查并让出，执行器无法强杀脚本线程） ----

    def timeout_reached(self):
        return self.ctx.timeoutReached()

    def remaining_seconds(self):
        return self.ctx.remainingSeconds()

    def progress(self, stage, scrolls=0, records=0):
        """上报真实业务进度；相同计数、日志或心跳不会延长租期。"""
        if hasattr(self.ctx, "reportProgress"):
            self.ctx.reportProgress(str(stage), int(scrolls), int(records))

    def sleep(self, seconds):
        """原生分段等待；任务取消/超时即抛错，不继续后面的操作。"""
        self.ctx.sleepSeconds(float(seconds))

    # ---- 下级任务 ----

    def spawn_child(self, name="", params=None, biz_code="", interval_seconds=0):
        """申报下一级任务，返回云端 taskId。跟任务可派生一级，一级可派生二级。"""
        if params is None:
            params = {}
        if not isinstance(params, dict):
            raise TypeError("子任务 params 必须是 dict")
        return self.ctx.spawnChild(
            str(name), str(biz_code), json.dumps(params, ensure_ascii=False),
            int(interval_seconds),
        )

    # ---- 能力对象 ----

    @property
    def tasks(self):
        """当前任务的云端门面；设备、账号与执行轮次由原生回调固定，不向脚本暴露 token。"""
        if self._native_tasks is None:
            from native_tasks import NativeTasks
            self._native_tasks = NativeTasks(self.ctx)
        return self._native_tasks

    @property
    def app(self):
        """应用命令包装器；懒加载并缓存，原生桥每次调用仍检查任务生命周期。"""
        if self._native_app is None:
            from native_app import NativeApp
            self._native_app = NativeApp(self.ctx.getApp())
        return self._native_app

    @property
    def ui(self):
        if self._native_ui is None:
            cap = self.ctx.getUi()
            if cap is None:
                raise RuntimeError(
                    "无障碍能力不可用：脚本包需声明 capabilities 含 accessibility，且 APP 已开启无障碍服务")
            from native_ui import NativeUi
            self._native_ui = NativeUi(cap)
        return self._native_ui

    @property
    def hook(self):
        if self._native_hook is None:
            cap = self.ctx.getHook()
            if cap is None:
                raise RuntimeError(
                    "HOOK 能力不可用：脚本包需声明 capabilities 含 hook，且执行器接收通道已启动")
            from native_hook import NativeHook
            self._native_hook = NativeHook(cap)
        return self._native_hook

    @property
    def vision(self):
        """本地图像匹配/OCR；自动截屏和点击需 accessibility，已有图片识别不需。"""
        if self._native_vision is None:
            from native_vision import NativeVision
            self._native_vision = NativeVision(self.ctx.getVision(), self)
        return self._native_vision

    # ---- 生命周期 ----

    def setup(self):
        """可选：单次任务准备，在 run() 之前调用。进程启动初始化放在 init.py。"""

    def teardown(self, error=None):
        """可选：清理，在 run() 之后调用（无论成败）。"""

    def run(self):
        """必须实现：任务主体，返回 dict（会作为执行结果记入任务 last_message）。"""
        raise NotImplementedError("脚本必须实现 run()")
