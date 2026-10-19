# 小红书任务脚本包

这个脚本包把旧 AScript 的三类任务迁移到当前执行器：关键词搜索、笔记详情、用户主页。
启动配置为 `init.py`（目标包与六条精确 URL 规则），任务入口为 `app.py`，页面操作分别位于 `pages/search.py`、`pages/note.py`、`pages/user.py`；
HOOK 镜像筛选、字段解析和 JSONL 落盘位于 `services/`。建议业务码为 `xhs_sofa`。

## 发布与设备准备

1. 在 `/ui/` 建立业务与脚本项目。把本目录的 `init.py`、`app.py`、`pages/`、`services/` 放在 ZIP 根目录导入草稿，入口设为 `app.py`，能力勾选 `accessibility`、`hook`，保存并发布。`README.md` 和 `tests/` 只用于本地说明、测试，不必上传。
2. 在目标安卓设备（真机或 MuMu）上运行执行器并开启其无障碍服务；在 Vector 中给 HOOK 伴生模块勾选小红书 `com.xingin.xhs` 作用域，然后重启小红书。
3. 配置执行器连接当前后端并关注相应任务编号。新版本执行器会启动小红书；首次联调时先在目标设备上确认小红书可以正常打开和登录。

执行器负责登录、`Task.Pull` 认领、`Script.Pull` 热更新、`Task.Report` 回报及任务日志。
脚本自身不再读取旧框架的 `content://` 配置、`shared_prefs`、`api_token`，也不调用旧 `/api/spider/pull`、`/api/spider/finish` 或钉钉机器人。
草稿不会下发。首次联网启动先通过只读 `Task.Bootstrap` 获取关注任务的业务码并拉取已发布
包，加载 `init.py`；以后重启优先恢复缓存，有网每 60 秒刷新，任务执行前也会比对版本。
初始化不认领任务，已完成且启用的任务也会恢复监听；停用节点及其分支不参与初始化。
`initialize(ctx)` 每执行器进程、包版本运行一次，只有 `getBizCode/log`，任务操作仍放在 `app.py`。

## 2026-10-19 发布记录

平台包 id=12 已由 v8 更新为 v9，共 10 个 Python 文件；本次仅新增 `init.py`，原 9 个业务文件、入口与能力声明保持一致，v8 仍可回滚。手机已自动下载 v9，包指纹与云端一致，日志确认初始化及 URL 规则恢复。

在无运行中采集任务时冷启动小红书后，目标进程确认模块加载与 OkHttp3 镜像挂载；模块私有缓存中的六条 URL 路径及 2 MiB 正文上限与脚本一致。本次验证的是发布、热更新和规则同步链路，未主动运行新的业务采集任务，不能沿用此前 v8 的成功结果作为 v9 采集验证。

## 任务参数

在当前系统创建 `xhs_sofa` 任务，把下列 JSON 放进任务参数。搜索词与详情 ID 均须显式提供。
搜索的业务默认参数可设为 `{"action":"search","keyword":"沙发"}`。

| 业务动作 `action` | 参数示例 | 旧任务类型 `platform_code` | 执行内容 |
|---|---|---|---|
| `search` | `{"action":"search","keyword":"沙发","mode":"auto"}` | `xhs` | 搜索关键词，并在自动模式滚动结果页直到底部 |
| `note` | `{"action":"note","note_id":"笔记ID"}` | `xhs_note_detail` | 按 ID 打开笔记，滚动评论到明确的结束状态 |
| `user` | `{"action":"user","user_id":"用户ID"}` | `xhs_user_detail` | 按 ID 打开用户主页，滚动其笔记列表到结束状态 |

兼容旧任务参数：未传 `action` 时，可由 `platform_code` 的三个旧值选择对应动作；
`note` 可用 `keyword` 代替 `note_id`，`user` 可用 `keyword` 代替 `user_id`。
显式 `action` 优先，两个字段都未提供时默认 `search`。新任务请直接使用 `action` 与专用 ID 字段。

搜索动作保留 `mode`：

- `auto`（默认）：脚本输入关键词并滚动搜索结果，只有确认到达底部才算完成。
- `guided`：脚本输入关键词，然后留出人工浏览时间，同时消费 HOOK 镜像；不承诺滚到底部。
- `manual`：搜索与浏览由人完成，脚本在限定时间内消费 HOOK 镜像；不承诺滚到底部。

详情和用户动作独立运行。搜索的 `auto` 不再顺手打开第一条笔记或作者主页；若需要两类详情，请单独创建任务或由上级任务按业务需要派生。
超时要覆盖页面加载、滚动与镜像收集；初始联调可从系统默认的 600 秒开始，长列表应根据实际页数提高。

## 结束判定与异常

搜索页只接受“无更多内容”等明确结束提示；笔记详情以“评论 0”、无评论提示或“ - 到底了 - ”等评论区结束信号为准；
用户主页接受明确的笔记列表结束提示，或 `posted` 接口中明确的 `has_more=false` 分页信号；搜索和评论分页也可使用各自接口的同类信号。手势成功或页面内容暂时不变都不能证明到底。页面操作有最大滚动次数作为防死循环上限；**撞到上限或任务超时不等于已到底**。
自动动作未确认到底会以失败回报，并在日志中说明进度。脚本长循环会检查 `timeout_reached()`，便于超时后退出。

旧脚本使用的 root shell、固定分辨率坐标和外部 OpenCV 模板没有直接照搬；当前执行器提供 `self.ui` 无障碍桥和 `self.hook` 流量镜像桥。
小红书界面与控件可能变化，遇到找不到入口、账号限制、需要登录或没有结束信号时应查看任务日志，并按当前设备界面适配页面文件。
不要把限制弹窗的单次出现当成采集完成。
遇到“安全验证”滑块会立即停止任务，已解析的数据仍会保存；须由人在目标设备上完成验证后再决定是否重跑。
旧脚本的每日 350 次成功上限、限流后 65 分钟冷却和连续限流停机规则尚未迁到当前调度层；配置重复任务前应先补齐这些调度保护，出现限流时先暂停该业务的自动派发。

## HOOK 与解析结果

脚本只处理包名为 `com.xingin.xhs` 的镜像，目标接口为：

| 接口 | 提取内容 |
|---|---|
| `api/sns/v10/search/notes` | 搜索笔记 |
| `api/sns/v1/note/imagefeed` | 图文详情与评论预览 |
| `api/sns/v1/note/detailfeed` | 笔记详情 |
| `api/sns/v5/note/comment/list` | 评论及一级回复 |
| `api/sns/v3/user/info` | 用户公开资料 |
| `api/sns/v4/note/user/posted` | 用户已发布笔记 |

任务结果摘要包含 `action`、`target`、`bottom_reached`、`scrolls`、`file`、
`seen`（收到镜像）、`parsed`（结构识别成功）、`body_omitted` 和记录数。
`missing`、`parse_errors` 记在任务日志中，确保结果不超过后端的短消息长度上限。
收到镜像并不代表响应体可解析；`response.bodyOmitted=true`、非 200、非 JSON 和未知结构都要在日志中区分。
一次搜索通常不会触发全部六条接口。

完整记录保存在执行器私有目录 `files/scripts/xhs_sofa/captures/task_<任务号>_<时间>.jsonl`，
任务结果的 `file` 是设备内绝对路径。每行仅保存解析出的笔记、评论或用户公开字段及来源接口；
请求/响应 headers、Cookie、token 和完整原始 JSON 不落盘，也不写任务日志。
当前后端只存任务状态、日志及短结果摘要，没有抓取数据表或文件下载接口。

HOOK 只覆盖目标 App 中未混淆的 OkHttp3/4 客户端；Cronet、裸 socket 或改名后的网络库不在覆盖范围。
普通正文镜像上限为 64 KiB，六条目标 JSON 接口的完整正文上限为 2 MiB。
超过上限或读取失败会标记 `body_omitted`；应依据合法样本调整 `services/parser.py`，不能把省略正文当作完整 JSON。
六条路径由已发布包的 `init.py` 下发，HOOK 模块不再写死小红书路径。执行器接收端启动、
目标 APP 已注入和进程确认当前规则会分别显示；作用域变更仍需重启目标 APP。最终仍应以
本轮 `seen`、`parsed` 和 `body_omitted` 判断是否实际采到完整且可解析的数据。

## 本地检查

在仓库根目录运行：

```powershell
python -m unittest discover -s backend/examples/scripts/xhs_sofa/tests -v
```

本地测试使用模拟任务上下文与合成的公开字段镜像，不能代替目标设备上的实际采集验证。

## 真机验证记录

2026-10-16，小米 13（2211133C）/ Android 16 / KernelSU / Vector 2.2 / 小红书 9.50.0，脚本 v8：

| 动作 | 验证结果 | 本轮成功解析接口 |
|---|---|---|
| 搜索 `沙发`（guided） | 13 条笔记；未执行结果页滚动，不代表已搜索到底 | `search` |
| 笔记详情（auto） | 1 条笔记、6 条评论；确认评论末尾 | `imagefeed`、`comments` |
| 用户主页（auto） | 滚动 17 次，88 篇笔记、1 条用户资料；确认分页结束 | `user_info`、`posted` |

本轮实际验证了 5 条目标接口；`detailfeed` 未触发，仍不能据此认定其真实响应已验证。
真机曾加载系统共享包 `com.miui.contentcatcher`，旧 HOOK 会因此改写镜像来源；伴生模块现已固定首个应用包身份，并通过上述任务复测。
