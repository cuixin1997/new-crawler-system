# WebSocket 主动派单接入指南

一个常驻的 PC 程序、Linux 服务或浏览器扩展可以作为执行器。它先通过 HTTP 登录，再主动连到平台的 WebSocket 端口。**平台会沿这条连接把任务推过来。** 执行器收到 `run` 时已经获得该轮任务，直接调用本地爬虫即可。整个流程不需要填写任务编号、扫描候选、翻页或调用 `Task.Pull`。

## 选择语言

每一行都有独立的安装、启动、业务替换和验收说明。九套示例都接受 `ws_demo` 业务的 `{"keyword":"沙发"}`，可以用同一套后台配置对照测试。

| 语言或运行环境 | 详细说明 | 示例入口 |
|---|---|---|
| Python | [安装 websockets 并运行](ws-executors/python/README.md) | [worker.py](ws-executors/python/worker.py) |
| JavaScript / Node.js | [使用内置 fetch 和 WebSocket](ws-executors/node/README.md) | [worker.mjs](ws-executors/node/worker.mjs) |
| TypeScript / Node.js | [直接运行 .mts、检查类型、接入异步业务](ws-executors/typescript/README.md) | [worker.mts](ws-executors/typescript/worker.mts) |
| Java 17 | [用 JDK 编译并启动](ws-executors/java/README.md) | [PushWorker.java](ws-executors/java/PushWorker.java) |
| Go | [安装客户端模块并编译](ws-executors/go/README.md) | [main.go](ws-executors/go/main.go) |
| PHP CLI | [安装 Composer 依赖并启动](ws-executors/php/README.md) | [worker.php](ws-executors/php/worker.php) |
| C# / .NET | [构建控制台执行器](ws-executors/csharp/README.md) | [Program.cs](ws-executors/csharp/Program.cs) |
| PowerShell 7 | [直接运行 .ps1 脚本](ws-executors/powershell/README.md) | [PushWorker.ps1](ws-executors/powershell/PushWorker.ps1) |
| Chrome 扩展 / JavaScript | [加载扩展、授权主机并连接](ws-executors/chrome/README.md) | [manifest.json](ws-executors/chrome/manifest.json) · [executor.js](ws-executors/chrome/executor.js) |

## 第一次接通平台

1. **建账号和业务。** 管理员在「设备管理 → 接入新设备」创建专用账号，记下登录信息。在「业务管理」新增并启用编码为 `ws_demo` 的业务。这个验收只读取关键词、写日志、回报结果，保留默认“不按资源去重”即可。示例的业务代码在客户端，首次验收无需发布安卓脚本或配置消息队列。
2. **启动一台执行器。** 选上表的一份说明，配置下面的地址、账号和设备名。执行器先登录，再发 `hello`。第一次收到 `welcome` 后，后台会出现该设备。
3. **绑定设备。** 在「业务管理 → ws_demo → 绑定设备」勾选刚出现的设备并保存。回到「设备管理」，可在该行的「已绑定业务」列核对业务名称。设备首次上线会显示「未绑定」，完成绑定后可在后续调度中接单。
4. **派一张测试单。** 在「任务管理」创建该业务的 0 级跟任务，执行间隔填 0（一次性），超时可填 120 秒，参数填 `{"keyword":"沙发"}`。如果业务已配置中文参数表单，直接在 `keyword` 对应的输入框填写“沙发”。这两种方式下，客户端收到的 `run.params.keyword` 均为“沙发”。通常下一次调度就会有 `run`。多台示例都绑定时，每轮只派给其中一台。逐语言验收时可以每次只绑定当前要测的那台。[业务字段配置示例](../README.md#业务任务参数表单)
5. **分别验收成功和失败。** 打开任务详情，核对设备、轮次、日志和最终状态。成功任务摘要应含“沙发”。使用原有参数输入方式时，可另建 `{"keyword":""}` 的一次性任务，检查执行器是否回报 `fail` 并说明原因。若业务已将关键词配置为必填，输入空值应由平台在创建时拦截，这一条不会派发。

### 连接配置

| 项 | 用途 |
|---|---|
| `CRAWLER_API` | HTTP 基地址，例如 `http://127.0.0.1:8080`。用来登录，按需上传采集数据。 |
| `CRAWLER_WS` | 完整的派单地址，例如 `ws://127.0.0.1:8081/`。客户端从自己的机器主动发起连接，无需在执行器上开放入站端口。 |
| `CRAWLER_USER`、`CRAWLER_PASSWORD` | 执行器的专用平台账号和密码。平台同一账号同时只保留一个登录会话。多台独立执行器各建一个账号。 |
| `CRAWLER_DEVICE` | 固定且全局唯一的设备名，最多 64 字符。以同一账号和名称重连可沿用原绑定。 |

命令行示例从环境或交互终端读取配置，Chrome 扩展从自己的配置页面读取。从另一台机器接入时，将两个地址都改成执行器可访问的主机。部署已提供 TLS 时填写对应的 `https://`、`wss://` 端点。默认 Java 服务直接监听 HTTP 和 WS，变更 URL 前缀本身不会启用 TLS。明文端点适用于受控网络。

Linux 上可以先在 Bash 中配置连接，再执行所选语言指南中的启动命令。下面以本机上的测试平台为例，用户名和设备名换成自己的值。

```bash
export CRAWLER_API='http://127.0.0.1:8080'
export CRAWLER_WS='ws://127.0.0.1:8081/'
export CRAWLER_USER='worker_pc'
export CRAWLER_DEVICE='linux-ws-01'
read -rsp '执行器密码: ' CRAWLER_PASSWORD
echo
export CRAWLER_PASSWORD
```

## 一张任务在网络上怎样走完

| 时机 | 方向 | 操作 |
|---|---|---|
| 启动 | 执行器 → HTTP | `POST /?s=Auth.Login`，UTF-8 表单字段为 `username` 和 `password`。检查 JSON 中的 `ret=200`，取 `data.token`。 |
| WS 打开后 10 秒内 | 执行器 → 平台 | 发送一次 `hello`，带登录 token、设备名、支持的业务编码。 |
| 注册成功 | 平台 → 执行器 | `welcome` 给出 `deviceId` 和设备名，执行器保持连接等单。 |
| 任务到期 | 平台 → 执行器 | `run` 已含完整业务参数和本轮标识，调用对应的本地函数。 |
| 执行中 | 执行器 → 平台 | 按需要发 `log`。有子任务时先发 `spawn` 并处理 `spawned`。 |
| 结束 | 执行器 → 平台 | 用 `status` 发 `success` 或 `fail` 及摘要。连接保持打开，继续等下一单。 |

以下每一行都是一条独立的 UTF-8 JSON **文本消息**。把消息序列化后单独发送，不要把整段拼成一个帧。

**注册与派单（依次为客户端发出、平台返回、平台派发）**

```jsonl
{"action":"hello","token":"<Auth.Login 返回的 token>","name":"pc-ws-01","types":["ws_demo"]}
{"action":"welcome","deviceId":21,"name":"pc-ws-01"}
{"action":"run","taskId":123,"runCount":2,"name":"测试关键词","bizCode":"ws_demo","level":0,"parentTaskId":0,"timeoutSeconds":120,"params":{"keyword":"沙发"}}
```

**该轮成功时，执行器发这两条消息**

```jsonl
{"action":"log","taskId":123,"runCount":2,"lines":["正在处理关键词"]}
{"action":"status","taskId":123,"runCount":2,"status":"success","message":"已读取关键词「沙发」"}
```

如果下一轮派发的 `runCount` 为 3 且业务处理失败，就用新轮次报告失败。

```json
{"action":"status","taskId":123,"runCount":3,"status":"fail","message":"缺少有效关键词"}
```

### 字段和限制

- **业务编码。** 设备的业务授权统一在「业务管理 → 绑定设备」设置。专用执行器可在代码里用 `hello.types` 声明自己实现了哪些业务，最多 50 项，每项最多 64 字符。服务端在已绑定业务中按此声明筛选。省略或传空数组表示接受全部已绑定且符合条件的业务。
- **轮次。** `taskId` 指任务，`runCount` 指这个任务的第几次执行。每次使用收到的值，尤其是周期任务和重跑。日志、结算和派生都校验轮次和归属。设备名通过当前 WS 连接确定。
- **参数和时间。** `params` 是 JSON 对象，由本地业务解释。`level` 是 0、1 或 2。`parentTaskId=0` 表示跟任务。`timeoutSeconds` 给出运行期限。普通派单连接下，发日志和回复 Ping 都不会给业务续期。
- **日志和载荷。** `log.lines` 是非空字符串数组，每次最多写 100 行，每行最多 2000 字符，每任务保留最近 5000 行。`status.message` 最多 1000 字符。服务端接收的一条 WS 消息最多 64 KiB（含分片聚合），按 UTF-8 编码后的大小拆批。大块采集正文走业务存储或 HTTP 上传。
- **发送确认。** `status` 没有应用层确认消息。本地发送成功后，可到任务详情看该轮实际结算状态。收到 `bye` 或 Close 时记录原因，避免把 token、密码或带凭据的 URL 写进日志。

## 换成自己的爬虫

先在「业务管理」创建自己的业务编码，把设备绑定上去。在客户端 `hello.types` 填入这个编码，重启连接使新声明生效。收到 `run` 后，根据 `bizCode` 找到自己的函数，把 `params` 传进去。网络、文件或入库操作完成后再发送成功。异步语言要等待业务完成。使用同步库执行长任务时，确保接收循环仍能处理控制帧，并设置业务超时。

**保存采集结果。** 使用自有数据库时，在写入完成后通过 WS 回报条数等摘要。使用平台 RabbitMQ 时，通过同一个登录会话调用 HTTP `Task.UploadData`，在表单中传 `device/taskId/runCount/recordKey/data`，`data` 是序列化后的 JSON 对象或数组。资源永久去重业务还须提供 `resourceId`，按 URL 分队列时须传 `sourceUrl` 并配置业务的 `targetApp`。先核对上传的 `confirmed/duplicate/skipped` 再结算。上传结果不明时，使用同一个记录键、来源和内容重试。

**把详情交给另一台设备。** 例如当前任务是列表采集，详情解析由绑定了 `detail_demo` 的另一台 PC 执行。在父任务仍运行时发送下列第一条消息。收到第二条回执后，再根据派生结果决定父任务是否成功。

```jsonl
{"action":"spawn","parentTaskId":123,"runCount":2,"name":"详情 42","bizCode":"detail_demo","params":{"itemId":"42"},"intervalSeconds":0}
{"action":"spawned","parentTaskId":123,"taskId":456,"message":""}
```

`taskId>0` 表示子任务已创建，`taskId=0` 时查看 `message`。派生必须逐级进行（0 → 1 → 2）。普通 `spawn` 每次成功请求都可新建子任务。中途断线导致回执丢失时，应先核对父任务下已有的子任务，直接重发可能重复创建。若需要“父轮次成功以后才释放详情”和资源去重，可用平台已有的 `Task.CreateDetail`。

## 常驻、断线与排查

平台默认每 3 秒调度一轮，每轮最多派 20 单。单个设备同一时刻只能执行一单，HTTP 拉取与 WS 派单共用这项限制。任务须启用、到期，并满足依赖条件。已被超时或离线结算的轮次，重连后不能依靠旧的成功回报重新完成。

| 现象 | 从哪里查 |
|---|---|
| 登录返回 HTTP 200，客户端仍报错 | 看响应体的 `ret` 和 `msg`。密码必须放在 POST 表单中。登录成功才有 `data.token`。 |
| 握手失败或没有 `welcome` | 核对 WS 主机、端口、TLS 配置和网络可达性。第一个应用消息应是 `hello`，凭据放在消息内。 |
| 收到 `welcome`，始终没有 `run` | 对照任务的 `bizCode`、后台业务绑定、`hello.types` 三处。再看设备和业务是否启用，任务是否到期、等待上级、已经完成或由别的设备领取。 |
| 空闲一段时间后掉线 | 服务端在入站空闲约 30 秒后发送协议级 Ping，超过约 75 秒仍无入站帧时清理。确认客户端库能处理 Ping/Pong，业务没有堵塞网络循环。自定义 JSON 心跳不是本协议的消息类型。 |
| 刚上线又被踢，或收到 `bye` | 看 `reason` 和 WS 关闭原因。同名新连接可能替换原连接。账号重新登录会使旧 token 失效。不同实例给不同名称和账号，停用设备先由管理员启用。 |
| 状态已发，后台还是失败 | 对照本轮的 `taskId/runCount`、超时以及是否断线。业务写入和 WS 结算是两个动作，外部写入建议使用稳定的业务键去重。 |
| 还想自动重连 | 临时网络故障可做有上限的退避，复用仍有效的 token，每条新连接重新发一次 `hello`。账号失效重新登录，停用或归属冲突先修配置。断开后取消本地在途处理，等新的 `run` 再开始。各语言示例的退出或重连行为见各自说明。 |

**验证范围。** 九套示例均已连接隔离的本机 HTTP/WS 测试服务，完成登录、注册、协议级 Pong、日志及成功和失败两轮回报。两轮复用同一任务编号，分别校验原始轮次 7 和 8。Chrome 扩展已在独立 Chromium 配置中加载，TypeScript 通过严格类型检查。目标平台的账号、绑定、网络和最终入库仍需按「第一次接通平台」在部署环境验收。
