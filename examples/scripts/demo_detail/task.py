"""演示 HOOK 能力：等伴生模块镜像过来的目标 App OkHttp 流量。

capabilities=[hook]（在 /ui/ 编辑脚本包时勾选）。设备要求：
root + LSPosed 装伴生模块（client-android/xposed/ 产出的 xposed-debug.apk）
并勾选目标应用；目标 App 发起 OkHttp 请求时，请求/响应会被镜像到执行器。

参数（业务默认参数里配）：
    host   URL 包含匹配，空=不限（默认 ""）
    path   URL 包含匹配，空=不限（默认 ""）
    timeout 等待秒数（默认 30）

提示：微信等大厂 App 的 OkHttp 类名已混淆，类名 hook 对它们无效；
选未混淆的目标 App（自研/中小厂 App 通常直接用 okhttp3）。
"""

import json

from base_task import BaseTask


class DemoDetailTask(BaseTask):
    name = "HOOK 能力验证"

    def run(self):
        hook = self.hook
        hook.clear()  # 丢弃缓冲里的旧流量，只等本任务触发的
        host = str(self.params.get("host", ""))
        path = str(self.params.get("path", ""))
        timeout = int(self.params.get("timeout", 30))
        self.log(f"开始等待目标 App 流量镜像（host={host!r} path={path!r}，至多 {timeout}s）…")
        data = json.loads(hook.wait(host, path, timeout))
        req, resp = data["request"], data["response"]
        self.log(f"截获 {req['method']} {req['url']} -> HTTP {resp['status']}")
        try:
            body = json.loads(resp.get("body") or "{}")
        except ValueError:
            body = {}
        return {
            "app": data.get("app"),
            "url": req["url"],
            "status": resp["status"],
            "reqBodyHead": str(req.get("body", ""))[:200],
            "respBodyHead": str(resp.get("body", ""))[:400],
        }
