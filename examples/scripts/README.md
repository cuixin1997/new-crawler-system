# 示例脚本包

执行器（安卓 APP / 任意拉模式执行器）从云端脚本仓库下载的业务脚本。目录即包结构：

- `main.py` — 入口，只做一件事：`TaskClass = 你的任务类`
- `task.py` — 业务类，继承执行器内置 `base_task.BaseTask`（SDK 随 APP 内置，包里不要带）
- 其他模块自由拆分（如 `parsers.py`、`utils/`），包内绝对导入

## 发布

把包目录打成 zip（保持目录结构、包内路径只用字母/数字/_-./）：

```bat
:: PowerShell（在 examples\scripts 下）
Compress-Archive -Path demo_list\* -DestinationPath demo_list.zip -Force
```

然后管理后台 /ui/ → 脚本管理 → 对应业务包「发新版」上传 zip。
脚本包限：单文件 ≤512KB、≤100 个文件、总量 ≤4MB、文本类型白名单（py/json/txt/md/cfg/ini/yaml/yml/csv/xml/html/conf）。

## 能力声明（capabilities）

- 不声明 = 纯 HTTP 脚本（任何设备可跑）
- `accessibility` = 需要无障碍 UI 自动化（设备 APP 须开启无障碍服务）
- `hook` = 需要 OkHttp HOOK 数据通道（设备须 root + LSPosed 装伴生模块）

在 /ui/ 编辑包时勾选；执行器领到任务先检查就绪，未就绪任务判失败并写明原因。

## 脚本契约速查

```python
from base_task import BaseTask

class MyTask(BaseTask):
    def setup(self): ...            # 可选：登录/初始化
    def run(self):
        self.log("...")             # 日志上报云端任务日志
        p = self.params             # 任务参数 dict
        if self.timeout_reached():  # 长循环自查超时并让出
            return
        return {"count": 1}         # 返回 dict → 任务 last_message
```
