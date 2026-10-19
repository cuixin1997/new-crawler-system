"""任务内置的应用命令：Python 参数转发到 Java，不执行 shell 命令。"""

import json


class NativeApp:
    """BaseTask.app 的缓存包装器；生命周期与权限检查由原生桥执行。"""

    def __init__(self, bridge):
        if bridge is None:
            raise RuntimeError("应用命令不可用：当前任务没有原生应用桥")
        self._bridge = bridge

    @staticmethod
    def _result(raw, operation):
        try:
            result = json.loads(str(raw))
        except (ValueError, TypeError) as error:
            raise RuntimeError("应用命令 %s 返回了无效 JSON" % operation) from error
        if not isinstance(result, dict) or not isinstance(result.get("ok"), bool):
            raise RuntimeError("应用命令 %s 返回了无效结果" % operation)
        if not result["ok"]:
            code = result.get("code") or "FAILED"
            message = result.get("message") or "原生应用命令执行失败"
            raise RuntimeError("应用命令 %s 失败 [%s]：%s" % (operation, code, message))
        return result

    def open(self, package_name, timeout=15):
        """请求打开应用，返回状态字典；用 foregroundConfirmed 判断已确认前台。"""
        raw = self._bridge.openApp(str(package_name), int(timeout))
        return self._result(raw, "open")

    def stop(self, package_name, timeout=10):
        """通过 ROOT 强停应用，返回系统强停标志的确认结果；不清除应用数据。"""
        raw = self._bridge.stopApp(str(package_name), int(timeout))
        return self._result(raw, "stop")

    def open_url(self, package_name, url, timeout=15):
        """用指定应用打开链接；前台确认不代表已经进入目标业务页面。"""
        raw = self._bridge.openUrl(str(package_name), str(url), int(timeout))
        return self._result(raw, "open_url")

    def restart(self, package_name, timeout=20):
        """在同一次总超时内强停再打开应用，返回前台/HOOK 确认状态。"""
        raw = self._bridge.restartApp(str(package_name), int(timeout))
        return self._result(raw, "restart")

    def is_installed(self, package_name):
        """当前 Android 用户是否安装此应用。"""
        return self._bridge.isInstalled(str(package_name))

    def foreground_package(self):
        """无障碍活动窗口的包名；无可确认窗口或无障碍未连接时返回空字符串。"""
        return self._bridge.foregroundPackage()

    def wait_foreground(self, package_name, timeout=15):
        """等待无障碍活动窗口属于指定应用，超时返回 False。"""
        return self._bridge.waitForeground(str(package_name), int(timeout))

    def info(self, package_name):
        """查询应用信息；未安装时正常返回 installed=False。"""
        return self._result(self._bridge.appInfo(str(package_name)), "info")
