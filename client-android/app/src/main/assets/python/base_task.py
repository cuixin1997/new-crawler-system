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
"""

import json
import time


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
        self._deadline = time.time() + self.timeout_seconds

    # ---- 日志（批量上报云端任务日志） ----

    def log(self, msg):
        self.ctx.log(str(msg))

    # ---- 超时自查（长循环里主动检查并让出，执行器无法强杀脚本线程） ----

    def timeout_reached(self):
        return time.time() >= self._deadline

    def remaining_seconds(self):
        return max(0, int(self._deadline - time.time()))

    # ---- 能力对象 ----

    @property
    def ui(self):
        cap = self.ctx.getUi()
        if cap is None:
            raise RuntimeError(
                "无障碍能力不可用：脚本包需声明 capabilities 含 accessibility，且 APP 已开启无障碍服务")
        return cap

    @property
    def hook(self):
        cap = self.ctx.getHook()
        if cap is None:
            raise RuntimeError(
                "HOOK 能力不可用：脚本包需声明 capabilities 含 hook，且伴生模块已连接")
        return cap

    # ---- 生命周期 ----

    def setup(self):
        """可选：登录、初始化，在 run() 之前调用。"""

    def teardown(self, error=None):
        """可选：清理，在 run() 之后调用（无论成败）。"""

    def run(self):
        """必须实现：任务主体，返回 dict（会作为执行结果记入任务 last_message）。"""
        raise NotImplementedError("脚本必须实现 run()")
