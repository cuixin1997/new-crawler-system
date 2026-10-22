# 编写脚本与包契约

远端 MCP 资源：`crawler://skills/crawler-script/authoring`。按需查询 `script_commands_list/script_command_get`，完整方法参考为 `crawler://sdk/commands` 或本地 [sdk-commands.md](sdk-commands.md)。本文说明方法目录以外的组包约束。

## 从业务规则确定流程

先从用户说明、现有业务和脚本确认入口参数、目标 App、实际页面流程、有效数据的来源、结束条件、上传粒度及去重要求。只询问会改变业务结果且无法从现有材料确认的信息。不要把某一业务的滑动次数、页面文字、层级映射或冷却规则推广到其他业务。

任务层级只表达相邻父子关系 0→1→2，业务可只抓一层、只上传数据或按需派生子任务。通用 `spawn_child` 与 `tasks.create_detail` 的来源成功依赖、资源去重语义不同，选用前查当前命令详情。不要仅因出现“详情”就自动拆任务。

## 当前运行环境

安卓执行器当前嵌入 **Python 3.12**；APK 的 Chaquopy 配置显式包含第三方库 `requests`。Python 标准库和执行器提供的 `base_task/native_*` 可按其契约使用，不能假定任意 pip 包已安装，也不能在业务脚本中在线安装依赖。新依赖需要独立确认执行器构建与分发，不属于普通改脚本。

`requests` 并非执行器自带的任务 HTTP 门面。使用它时提供有限的网络超时和显式业务重试条件，并在循环检查任务有效期；阻塞请求不能靠 Python 标志即时强杀。不要编造 `self.http`、提取执行器 Token 或用裸请求绕过平台任务接口。运行库版本以实际设备为准，离线目录通过不证明 APK 已更新。

## 入口与文件组织

新包入口通常是根目录 `app.py`，明确设置元信息 `entry="app.py"`：

```python
from base_task import BaseTask


class TaskClass(BaseTask):
    def run(self):
        raise NotImplementedError("请先实现本次授权的业务流程")
```

也可定义业务类后导出 `TaskClass = MyTask`。执行器以 `TaskClass(ctx)` 构造实例，在每次任务依次调用 `setup()`、`run()`，并在 `finally` 调用 `teardown()`；不会自动把异常传给 `teardown(error)`。返回值只作有界结果摘要，完整采集数据按上传契约提交。

多文件项目沿用既有 `pages/` 和 `services/` 组织；页面对象持有任务时使用 `self.task.ui` 等。可加入包内 `__init__.py`，导入路径与实际文件一致。保留用户已有结构，无需为小修改重搭整个包。

不要打入或创建同名目录覆盖执行器模块：`base_task.py`、`native_app.py`、`native_ui.py`、`native_hook.py`、`native_vision.py`、`native_tasks.py`、`pyrunner.py`。`script_read_file` 读取的是已发布业务包，不能据此读取 APK 内这些运行库。

本地可从技能的 `assets/package-template/` 复制候选模板。默认入口会明确拒绝未实现业务；`services/runtime_patterns.py` 提供 `wait_and_click`、`poll_json_capture`、`upload_batch` 等辅助模式。只取本次需要的代码并读其前置条件，不把整套模板原样发布。仅有 MCP 文档而无法取得本地资产时，使用本文最小结构自行实现，不声称已运行模板或校验器。

## 能力声明

MCP 草稿参数 `capabilities` 是**逗号分隔字符串**，例如 `"accessibility,hook"`，无能力用 `"none"`；读取元信息可能返回数组，保存时按实际工具 Schema 转换。

| 脚本能力 | 声明与实际前置条件 |
|---|---|
| `self.ui` 的控件、触屏、自动截图 | `accessibility`，设备无障碍实际连接；截图还受系统版本和窗口限制 |
| `self.hook` 与 HOOK 规则 | `hook`，目标 App 已注入且规则确认；通道存在不证明已捕获流量 |
| `self.vision` | 自动截图、点击需要无障碍；识别已有图片不需额外能力名 |
| `self.app`、基础任务、`self.tasks` | 不新增能力名，仍受任务生命周期、账号和设备条件约束；强停/重启需要 ROOT |

只声明本次实际需要的能力，不能通过多写声明使设备具备服务。**设备 MCP 与脚本 SDK 是两套接口**：`device_ui_action` 的租约、camelCase 字段及毫秒超时不能直接写成 `self.ui` 的 Python 参数；SDK 常用 snake_case 和秒，逐项查签名。

## 可选 init.py 与 HOOK

`init.py` 按业务和包版本初始化，独立于每轮任务。`initialize(ctx)` 仅可用 `getBizCode/log`，没有任务、界面或上传能力，不能执行采集循环。初始化预算为 15 秒，超时会阻止继续任务并等待实际线程退出。

需要按接口监听时，加入下列结构并声明 `hook`；示例包名、主机和路径先替换为实际目标。无 HOOK 需求时不添加示例规则：

```python
HOOK = {
    "package": "com.example.app",
    "rules": [
        {
            "host": "api.example.com",
            "path": "/api/items",
            "maxBodyBytes": 20971520,
        }
    ],
}


def initialize(ctx):
    ctx.log("初始化业务：" + ctx.getBizCode())
```

- `host` 不含协议或路径；非空时忽略大小写精确匹配主机，空字符串不限主机。
- `path` 以 `/` 开头，不含查询串、片段或空白，区分大小写精确匹配。
- `maxBodyBytes` 为 1~20971520 的整数，省略默认 2097152。每包最多 256 条，同一目标所有启用业务合并最多 256 条；同 host/path 保留较大正文上限。
- `rules=[]` 表示本包不贡献规则，其他包的规则仍可生效；同目标合并后为空才停止其规则镜像。`HOOK=None` 或无初始化文件走 legacy 兼容，若同目标已由其他包配置则仍按合并规则，不能把它视为关闭采集。
- 打开 App、模块挂载或规则就绪都不证明已获得有效响应；结合真实镜像、正文省略/截断标记和解析结果验证。

## 循环、上传与结束

长循环主动检查 `timeout_reached/remaining_seconds`，等待使用可取消的 `self.sleep`；缓存能力对象不会延长原生权限。只按真正完成的动作与记录报告 `progress`，睡眠、阶段变化、相同计数、日志或普通心跳不算业务进展。

结束条件依据本次业务和有效数据，不把单次 UI 返回值、页面不变或滚动次数默认解释为到底。UI 输入/点击成功仍需检查目标业务状态；自绘文字可能不在控件树中，必要时结合 OCR。

上传前查 `tasks.upload/upload_capture`：`record_key` 是必填关键字参数，稳定表示当前轮次同一份数据；一次调用提交一个 JSON 对象或数组。重试保持原键与原数据，不擅自逐元素拆分、改变资源去重策略或上传请求凭据。`upload_capture` 处理同一次 HOOK 事件的完整 JSON 响应正文，拒绝省略、截断或非 JSON 数据；以当前详情核对来源 URL。

按实际回执解释上传计数：`confirmed=true` 表示队列已确认这份投递，也可能是历史确认的幂等重放；`confirmed=true, duplicate=true` 不表示本次又发了新消息。`duplicate=true, skipped=true, reason="already_collected"` 表示资源已采、仅补来源而跳过新投递，不能计为新上传。相同轮次同一页使用同一 `record_key` 的重试或成功重放只计一次，按 `messageId` 或稳定键去重；若返回 `published`，它区分本次是否新发布。具体业务的记录数、批次数及跳过数仍按其定义报告，不统一替业务规定指标。原生门面对未确认且非已采跳过的结果会抛错，不能吞掉异常后仍汇报上传或采集完成。
