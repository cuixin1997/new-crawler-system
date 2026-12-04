# TypeScript 主动派单执行器

[worker.mts](worker.mts) 是一个运行在 Node.js 上的 TypeScript 客户端。它在收到平台的 `run` 后读取 `params.keyword`，写一条日志，再用这次派单的任务编号和轮次报告成败。

## 运行条件

使用 Node.js 22.18 或更高版本。此示例只用可擦除的类型语法，Node 可以直接执行 `.mts`，运行时使用内置的 `fetch` 和 `WebSocket`。后端继续按原项目方式运行。[Node.js 的 TypeScript 支持](https://nodejs.org/api/typescript.html) · [Node.js WebSocket](https://nodejs.org/api/globals.html#class-websocket)

## 第一次运行

1. 在「设备管理 → 接入新设备」建专用账号，在「业务管理」创建并启用 `ws_demo`。
2. 进入本文件所在目录，在 PowerShell 7 设置下面五个变量。两个地址可以指向同一主机的不同端口。跨机器运行时将回环地址换为平台地址。
3. 运行后看到“已登记”，在「业务管理 → 绑定设备」选中 `typescript-ws-01`。让终端保持打开，创建一次性 `ws_demo` 任务，参数为 `{"keyword":"沙发"}`。服务器会自行派给空闲且匹配的设备。如要验证这一个示例，请仅绑定当前测试设备。

```powershell
$env:CRAWLER_API = 'http://127.0.0.1:8080'
$env:CRAWLER_WS = 'ws://127.0.0.1:8081/'
$env:CRAWLER_USER = '你的执行器账号'
$env:CRAWLER_PASSWORD = Read-Host '执行器密码' -MaskInput
$env:CRAWLER_DEVICE = 'typescript-ws-01'
node worker.mts
```

Linux 或 macOS 可使用相同的环境变量名称并通过 `export` 设置。程序结束后可从当前 shell 移除密码变量。

## 接入自己的 TypeScript 业务

- `login()` 发送 URL 编码表单，检查 HTTP 状态和响应里的 `ret`，拿到 token 后只放入 WS 的首个 `hello` 消息。
- `readRun()` 在运行时检查来自网络的 JSON，并将其转换为有类型的 `Run`。服务器返回的 `taskId/runCount` 会原样写入日志和结算消息。
- `collect(task)` 是业务入口。短任务可直接替换函数体。如果业务返回 Promise，把消息处理回调改为 `async`，并在原来的业务 `try` 内 `await collect(task)`，等数据写入完成再发送成功。对长任务设置截止时间，并在连接关闭时取消未完成的工作。
- 若增加业务编码，同时更新 `hello.types`、`collect` 的分派和后台设备绑定。希望发布采集正文时，使用相同设备和轮次调用 HTTP 的 `Task.UploadData`。

## 验收与恢复

成功用例在任务页应有日志“开始处理 ws_demo”和摘要“已读取关键词「沙发」”。另建参数为 `{"keyword":""}` 的任务验证失败分支，后台应显示 `fail` 和“缺少有效关键词”。终端的“已发送回报”表示发送了消息，平台任务记录给出最终状态。

示例在 WS 断开后结束。网络恢复后重新运行程序。遇到设备停用、重名或账号在别处登录，先按 `bye.reason` 或关闭原因修正配置。重连后只处理新派发的轮次。

需要静态类型检查时，可在独立的示例目录安装开发工具执行下列命令。直接运行示例无需安装这些工具。

```sh
npm install --no-save typescript@5.9 @types/node@24
npx tsc --noEmit --strict --module nodenext --target es2022 --types node worker.mts
```

[返回主动派单总指南](../../WebSocket主动派单接入指南.md)
