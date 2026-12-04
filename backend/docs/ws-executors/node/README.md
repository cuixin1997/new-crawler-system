# Node.js 爬虫接入 WebSocket 派单

[worker.mjs](worker.mjs) 使用 Node.js 自带的 `fetch`、`URLSearchParams` 和 `WebSocket`，无须安装 npm 包。请使用 Node.js 22.4 或以上版本，`node --version` 可查看当前版本。[Node.js WebSocket API](https://nodejs.org/api/globals.html#class-websocket)

## 1. 启动

在本目录打开 PowerShell。以下命令通过凭据窗口输入专用执行器账号和密码，传给本次进程。远程执行时将地址改为服务器对外提供的 HTTP(S) 与 WS(S) 入口。

```powershell
$env:CRAWLER_API = 'http://127.0.0.1:8080'
$env:CRAWLER_WS = 'ws://127.0.0.1:8081/'
$env:CRAWLER_DEVICE = 'ws-node-01'
$workerCredential = Get-Credential -Message '输入执行器账号与密码'
$env:CRAWLER_USER = $workerCredential.UserName
$env:CRAWLER_PASSWORD = $workerCredential.GetNetworkCredential().Password
try { node worker.mjs } finally { Remove-Item Env:CRAWLER_PASSWORD }
```

在 Linux 的 Bash 中可用以下方式启动。回车输完密码后，它仅通过子进程环境传给示例。API、WS 和设备名不填时使用上面的默认值。

```bash
read -r -p '执行器账号: ' worker_user
read -rs -p '执行器密码: ' worker_pass
echo
CRAWLER_USER="$worker_user" CRAWLER_PASSWORD="$worker_pass" node worker.mjs
unset worker_pass
```

## 2. 后台绑定与验收

1. 在「设备管理 → 接入新设备」为 Node.js 执行器准备独立账号，启动程序。服务端收到 `hello` 后登记设备，收到 `welcome` 时终端显示“设备 ws-node-01 已上线，等待派单”。
2. 在「业务管理」选择已启用的 `ws_demo`（首次可新建），绑定 `ws-node-01`。同一业务绑定多台设备时，由调度器选择其中一台空闲设备。要验收指定设备，可让它独占这次测试业务。
3. 在「任务管理」创建该业务的 0 级跟任务，间隔 0、超时 120 秒。先用 `{"keyword":"沙发"}`，应在任务日志看到“已读取关键词「沙发」”，最终状态为 `success`。再用 `{"keyword":""}` 单独创建任务，预期为 `fail`，说明“keyword 必须是非空字符串”。

## 3. 调用现有 Node.js 爬虫

`login()` 仅通过 HTTP 取得 token。WebSocket 打开时发送 `{action:"hello", token, name, types:["ws_demo"]}`。之后服务端发来的 `run` 已包含本轮所有任务字段。将 `runTask(task)` 函数替换为你的业务入口，按 `task.bizCode` 选择函数，使用 `task.params` 里的参数。

示例处理函数同步返回摘要。已有爬虫返回 Promise 时，将 `socket.onmessage` 声明为 `async`，同时将调用修改为 `message = await runTask(task)`，这样爬虫拒绝的 Promise 会进入现有失败分支。在爬虫内部完成数据保存，向平台仅回报结果摘要。每个 `log` 和最终 `status` 都携带收到的 `taskId` 和 `runCount`。若长任务在等待 I/O 时断开，停止该轮处理并核对外部写入，收到新轮次后再执行。

## 4. 关闭和恢复

Ctrl+C 会关闭连接。服务端发 `bye` 时终端显示原因。401 登录错误时检查凭据，设备停用时由管理员处理。在原设备名下重新运行启动命令即可重新登录并等待派单。同一账号再次登录会使旧会话失效。

断线时未结算的 WS 任务可能在平台被判失败。平台没有为普通 `status` 定义成功确认帧，“已发送”后以任务管理中的轮次和最终状态为准。原生 WebSocket 自动处理协议级 Ping/Pong。[完整派单协议](../../WebSocket主动派单接入指南.md)
