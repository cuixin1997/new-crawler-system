# 小红书“沙发”搜索采集脚本包

入口 `app.py`，业务码建议 `xhs_sofa`。在 `/ui/` 创建业务和脚本项目后，把**本目录内**的
`app.py`、`pages/`、`services/` 放到 ZIP 根目录导入草稿；入口设 `app.py`，能力同时勾选
`accessibility` 与 `hook`，然后发布版本。`README.md` 可留在本地，不必导入。

## 使用前

1. MuMu 上已安装并运行执行器，开启其无障碍服务；Vector 中启用 HOOK 伴生模块，作用域勾选
   小红书 `com.xingin.xhs`，重启小红书。
2. 让小红书停留在首页或搜索页。当前执行器没有启动指定 App 的脚本 API，脚本从**前台页面**
   开始操作。
3. 创建 `xhs_sofa` 任务，参数可用 `{"keyword":"沙发","mode":"auto"}`，超时建议
   至少 180 秒。`auto` 会输入搜索词，尝试打开图文笔记、评论及作者主页；若 UI 版本变化，
   可改 `mode=guided`：脚本搜索后留出 45 秒由人浏览笔记、评论和作者主页；
   `mode=manual` 则从搜索开始全部手动操作，脚本在 45 秒内消费镜像。

若重复搜索命中了小红书的页面缓存，或首个搜索响应没有完整正文，自动模式会在结果页有限
切换排序来触发新请求：先试“综合”，未解析成功再试“最新”。最多点击两个排序标签；即使
某次收到了镜像但 `bodyOmitted=true`，仍需实际解析成功才会停止。两次后仍无正文会报失败。

目标接口限定为这六条：

| 接口 | 提取内容 |
|---|---|
| `api/sns/v10/search/notes` | 搜索笔记 |
| `api/sns/v1/note/imagefeed` | 详情页笔记及随附的评论预览 |
| `api/sns/v1/note/detailfeed` | 笔记详情 |
| `api/sns/v5/note/comment/list` | 评论与一级回复 |
| `api/sns/v3/user/info` | 作者公开资料 |
| `api/sns/v4/note/user/posted` | 作者已发布笔记 |

一次搜索通常不会自动请求全部六条；详情、评论、作者主页要分别进入相应页面。脚本结果
分别给出 `seen`（收到镜像）、`parsed`（响应结构识别成功）、`missing`（未触发）、
`body_omitted`（HOOK 未能完整镜像正文）、`omitted_bytes`（可知的响应大小，否则为
`unknown`）、`parse_errors`、各类型记录数。
只有 `seen` 不能当作解析成功。若未收到或未能解析搜索接口，任务判失败；已经解析的
其他公开记录仍会落地 JSONL，方便排查。

MuMu Android 15 + 小红书 9.31.2 + Vector 2.2 的 2026-10-16 实测中，`auto` 解析了
搜索、`imagefeed` 和评论（116 条记录）；`guided` 进入图文笔记及作者主页后解析了 5 条
目标接口（60 条记录）。`detailfeed` 在这版 App 的操作中没有触发，因此只完成了解析器的
结构适配，尚无该接口的真机正文验证。自动打开详情和作者页仍依赖小红书当前的界面结构，
以每轮任务返回的 `seen`、`parsed`、`missing` 为准。
结果摘要用 `search`、`imagefeed`、`detailfeed`、`comments`、`user_info`、`posted` 六个
短名称，对应上表接口，避免超过后端的短结果长度上限。

## 数据落地

完整的解析结果保存在执行器私有目录
`files/scripts/xhs_sofa/captures/task_<任务号>_<时间>.jsonl`，任务返回 `file` 绝对路径。
每行只有笔记、评论或用户的公开字段；相同记录合并并标记来源接口。**不保存**请求或响应
headers、Cookie、token、完整原始 JSON；任务日志也不输出这些内容。当前后端只保存任务状态、
日志和短结果摘要，没有抓取数据表或文件下载接口。要把 JSONL 从 MuMu 导出，可按任务返回的
路径用 ADB/设备文件管理工具读取；切勿把执行器私有目录整体公开。

当前 HOOK 只覆盖目标 App 中未经混淆的 OkHttp3/4 客户端；Cronet、裸 socket、混淆后的
网络库不在覆盖范围。普通响应正文镜像上限为 64 KiB；这六条小红书接口的 JSON 正文可在
长度未知时受限读取，完整正文上限为 2 MiB，超过上限或读取失败仍会标为
`body_omitted`。小红书接口结构会变化，应根据 `parse_errors` 与合法样本调整
`services/parser.py` 的字段映射。
