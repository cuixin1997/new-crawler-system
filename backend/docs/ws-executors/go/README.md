# Go 爬虫接入 WebSocket 派单

这个客户端适合常驻的 Go 爬虫、命令行程序或服务器服务。它用标准库 `net/http` 登录，使用 Gorilla WebSocket 收发 JSON 文本帧。业务入口在 [main.go](main.go) 的 `runBusiness`。依赖由本目录的 Go 模块管理。[Gorilla WebSocket 官方文档](https://pkg.go.dev/github.com/gorilla/websocket)

## 安装与启动

安装 Go 1.22 或更高版本，在本目录执行 `go version`。首次运行需要能获取 `go.mod` 声明的模块。

在本目录的 PowerShell 中设置连接信息。用服务端的实际地址替换两个回环地址。若服务已配置 TLS，同时填写对应的 HTTPS 和 WSS 地址。每个独立进程使用自己的账号和稳定设备名，重复登录同一账号会替换旧会话。

```powershell
$credential = Get-Credential -Message '请输入平台执行器专用账号'
$env:CRAWLER_USER = $credential.UserName
$env:CRAWLER_PASSWORD = $credential.GetNetworkCredential().Password
$env:CRAWLER_DEVICE = 'go-ws-01'
$env:CRAWLER_API = 'http://127.0.0.1:8080'
$env:CRAWLER_WS = 'ws://127.0.0.1:8081'
```

账号和密码必填，其余三项可省略，默认值见上。Linux/macOS 可按相同名称导出环境变量或从服务管理器注入。

```powershell
go mod download
go run .
```

需要独立 Windows 可执行文件时，执行 `go build -o worker.exe .`，然后运行 `.\worker.exe`。Linux 可执行 `go build -o worker .` 并运行 `./worker`。

## 首次派单

1. 在管理后台准备一个执行器账号，创建并启用编码为 `ws_demo` 的业务。
2. 启动程序，终端显示设备已登记后，在「业务管理 → 绑定设备」中把 `go-ws-01` 绑定给 `ws_demo`。
3. 在「任务管理」创建该业务的一次性 0 级任务，间隔填 0，超时例如 120 秒，参数填 `{"keyword":"沙发"}`。首次验收只绑定当前示例设备，便于确认由它执行。
4. 打开任务的运行日志，核对设备名、轮次、`success` 和摘要 `已读取关键词「沙发」`。第二个任务填 `{"keyword":""}`，应看到 `fail` 及原因「keyword 必须是非空字符串」。

## 替换为实际业务

`work` 拿到登录令牌后立即发 `hello`，`types` 声明 `ws_demo`。收到 `run` 时，`TaskID` 使用 `int64`，`Params` 保留为 `json.RawMessage`。在 `runBusiness` 中将参数解码到你的业务结构，调用已有爬虫并返回 `(摘要, error)`。错误会被转成该轮的 `fail`。成功会先写日志再发送 `success`。业务代码改用新编码时要同步调整常量和后台绑定。

Gorilla 在读取中处理协议 Ping 并回复 Pong。这个串行示例适合短任务。耗时爬虫可将工作交给受任务超时控制的 goroutine，保留一个读循环，并把业务消息经同一写入端发送。中途断线后平台会结算正在运行的轮次。查清该轮状态后重新启动，重新登录与注册。服务端发 `bye` 时会打印原因并退出。停用设备需管理员启用后再启动，同名设备要先停止旧实例。[执行器消息、心跳与重连](../../WebSocket主动派单接入指南.md)
