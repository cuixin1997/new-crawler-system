"""演示 HOOK 能力：等伴生模块镜像过来的目标 App OkHttp 流量。

capabilities=[hook]（在 /ui/ 编辑脚本包时勾选）。设备要求：
root + LSPosed 装伴生模块（client-android/xposed/ 产出的 xposed-debug.apk）
并勾选目标应用；目标 App 发起 OkHttp 请求时，请求/响应会被镜像到执行器。

本演示等一条 URL 含 api.example.com/v1/login 的镜像流量，取出其中的字段。
没有真机 HOOK 环境时，可用反向端口模拟模块推一条同 URL 的流量（见 README）。
"""

import json

from base_task import BaseTask


class DemoDetailTask(BaseTask):
    name = "HOOK 能力验证"

    def run(self):
        hook = self.hook
        hook.clear()  # 丢弃缓冲里的旧流量，只等本任务触发的
        self.log("开始等待目标 App 的登录请求镜像…")
        data = json.loads(hook.wait("api.example.com", "/v1/login", 30))
        req = data["request"]
        resp = data["response"]
        self.log(f"截获 {req['method']} {req['url']} -> HTTP {resp['status']}")
        body = json.loads(resp["body"] or "{}")
        return {
            "app": data.get("app"),
            "url": req["url"],
            "status": resp["status"],
            "token": body.get("token", ""),
        }
