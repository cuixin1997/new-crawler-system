# PowerShell 7 执行器接入

[PushWorker.ps1](PushWorker.ps1) 适合已有 PowerShell 采集、运维或数据处理脚本。它通过内置 `Invoke-RestMethod` 登录，随后用 .NET 的 `ClientWebSocket` 维持派单连接。脚本只需 PowerShell 7，无需安装模块。

## 启动

在仓库根目录打开 PowerShell，填写管理员分配的执行器账号。下面两个地址适用平台与脚本在同一台机器的情况，远端部署请分别改成访问平台的 HTTP 和 WebSocket 地址。

```powershell
$env:CRAWLER_API = 'http://127.0.0.1:8080'
$env:CRAWLER_WS = 'ws://127.0.0.1:8081'
$env:CRAWLER_USER = 'worker_ps'
$env:CRAWLER_DEVICE = 'powershell-ws-01'
pwsh -NoProfile -File ./backend/docs/ws-executors/powershell/PushWorker.ps1
```

按提示输入密码。无人值守时由调度器或服务管理器向进程提供 `CRAWLER_PASSWORD`。默认设备名为 `powershell-ws-01`，在多台机器或多个进程上使用时为每个实例设置独立账号和设备名。

## 用后台任务验收

1. 看到“已登记 powershell-ws-01”后保持窗口打开，在平台「业务管理」创建或启用 `ws_demo`，通过「绑定设备」选中该实例。
2. 在「任务管理」新建 `ws_demo` 的一次性跟任务，间隔设为 0，参数为 `{"keyword":"沙发"}`。同一业务若绑定了多台设备，平台可选择其中任意一台空闲且匹配的实例。单独验收时只绑定本机。
3. 设备收到 `run` 后发日志“开始处理任务”，随后回报 `success`。在平台任务详情核对执行设备、轮次、日志和“已读取关键词：沙发”。
4. 另建一次性任务，参数改成 `{"keyword":""}`。同一个执行器应回报 `fail` 和“需要非空字符串 keyword”，随后继续等待派单。

## 调用已有脚本

将 `Invoke-Crawler` 的函数体换成现有的业务逻辑。使用 `$Params.keyword` 等字段接收任务参数，完成后只向 PowerShell 成功输出流返回一个摘要字符串。调试信息可写到 `Write-Verbose`。外部命令应检查 `$LASTEXITCODE`，非零时用 `throw` 报告业务失败。

例如已有函数 `Save-ProductList -Keyword $keyword` 会在成功输出流返回处理条数，可在 `Invoke-Crawler` 里写入以下两行。保留上方的关键词校验。

```powershell
$count = Save-ProductList -Keyword $keyword
return "已保存 $count 条记录"
```

示例把 `$frame.taskId` 和 `$frame.runCount` 原样放入本轮的 `log` 和 `status`。扩展到多个业务时，按 `$frame.bizCode` 调用对应函数，在 `hello.types` 声明这些编码，并在后台分别绑定设备。

## 通信和断线

- `Send-Frame` 将完整消息编码为 UTF-8 的 JSON 文本。`Receive-Frame` 按字节累积分片，等 `EndOfMessage` 为真再整体解码，所以中文字符即使跨分片也能正确读取。[EndOfMessage](https://learn.microsoft.com/en-us/dotnet/api/system.net.websockets.websocketreceiveresult.endofmessage) · [PowerShell HTTP 调用](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.utility/invoke-restmethod)
- 脚本在短任务结束后立即回到接收循环，由 WebSocket 库处理协议级 Ping/Pong。长时间阻塞的采集应把业务执行移到独立作业或 runspace，保留一个接收循环、一个串行发送路径，并在连接丢失时取消旧轮业务。本示例适用于快速返回的同步脚本。
- `bye` 会显示平台原因并终止进程。普通连接关闭也会离开接收循环。恢复连接前核对旧轮在后台的最终状态，修正账号、设备停用或网络问题后，以相同设备名重新运行。需要长期自动恢复时，给网络错误增加退避，遇到停用或凭据错误时停止自动重试。

[返回主动派单总指南](../../WebSocket主动派单接入指南.md)
