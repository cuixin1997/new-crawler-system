# C# 爬虫接入 WebSocket 派单

示例面向 .NET 10 控制台应用，Windows 和 Linux 均可运行。HTTP 登录由 `HttpClient` 完成，`ClientWebSocket` 负责握手及协议控制帧，`System.Text.Json` 编解码消息。项目只用 .NET 自带组件。[ClientWebSocket 文档](https://learn.microsoft.com/dotnet/api/system.net.websockets.clientwebsocket?view=net-10.0)

## 安装与启动

安装 .NET 10 SDK，在本目录执行 `dotnet --list-sdks` 确认。把 [Worker.csproj](Worker.csproj) 和 [Program.cs](Program.cs) 放在同一目录。

在本目录的 PowerShell 中设置连接信息。用服务端的实际地址替换两个回环地址。若服务已配置 TLS，同时填写对应的 HTTPS 和 WSS 地址。每个独立进程使用自己的账号和稳定设备名，重复登录同一账号会替换旧会话。

```powershell
$credential = Get-Credential -Message '请输入平台执行器专用账号'
$env:CRAWLER_USER = $credential.UserName
$env:CRAWLER_PASSWORD = $credential.GetNetworkCredential().Password
$env:CRAWLER_DEVICE = 'csharp-ws-01'
$env:CRAWLER_API = 'http://127.0.0.1:8080'
$env:CRAWLER_WS = 'ws://127.0.0.1:8081'
```

账号和密码必填，其余三项可省略，默认值见上。Linux/macOS 可按相同名称导出环境变量或从服务管理器注入。

```powershell
dotnet build Worker.csproj -c Release
dotnet run --project Worker.csproj -c Release --no-build
```

## 首次派单

1. 在管理后台准备一个执行器账号，创建并启用编码为 `ws_demo` 的业务。
2. 启动程序，终端显示设备已登记后，在「业务管理 → 绑定设备」中把 `csharp-ws-01` 绑定给 `ws_demo`。
3. 在「任务管理」创建该业务的一次性 0 级任务，间隔填 0，超时例如 120 秒，参数填 `{"keyword":"沙发"}`。首次验收只绑定当前示例设备，便于确认由它执行。
4. 打开任务的运行日志，核对设备名、轮次、`success` 和摘要 `已读取关键词「沙发」`。第二个任务填 `{"keyword":""}`，应看到 `fail` 及原因「keyword 必须是非空字符串」。

## 接入已有 C# 爬虫

`Run` 先登录、发送 `hello` 并等待 `run`。`Receive` 合并分段消息，直到 `EndOfMessage` 再解析。用 `RunBusiness(JsonElement task)` 读取 `params`，返回摘要或抛出业务异常。外层将成功或异常转换为 `log` 和 `status`，两条消息复用收到的 `taskId` 和 `runCount`。

要调用异步采集服务，可把业务函数改为 `async Task<string>` 并等待实际采集与存储完成。长任务需保持接收循环处理控制帧、在断线或超时后取消业务操作，发送端仍应逐条等待发送。更换业务时，在代码常量与管理后台使用同一业务编码。

关闭终端或按 Ctrl+C 可停止进程。示例收到 `bye`、关闭帧或传输异常时退出，显示原因。临时网络故障恢复后可重新启动。管理员停用设备后，先在设备管理中重新启用。中断前最后一次发送是否生效，请在任务页核对原轮次。[执行器消息、心跳与重连](../../WebSocket主动派单接入指南.md)
