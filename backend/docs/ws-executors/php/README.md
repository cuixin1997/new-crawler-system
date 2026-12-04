# PHP CLI 爬虫接入 WebSocket 派单

这个示例是持续运行的 PHP CLI 进程。标准 HTTP 流发送登录表单，Ratchet Pawl 和 ReactPHP 事件循环接收派单。业务入口在 [worker.php](worker.php) 的 `runBusiness`。[Ratchet Pawl 文档](https://github.com/ratchetphp/Pawl) · [Composer 安装文档](https://getcomposer.org/doc/00-intro.md)

## 安装与启动

准备 PHP CLI 8.2 或更新的 8.x、Composer 2 和 `mbstring` 扩展。HTTP 登录用到 `allow_url_fopen=On`。连接 HTTPS/WSS 时还需启用 OpenSSL 并配置可信根证书。在本目录执行：

```powershell
php -v
composer install
composer check-platform-reqs
```

在本目录的 PowerShell 中设置连接信息。用服务端的实际地址替换两个回环地址。若服务已配置 TLS，同时填写对应的 HTTPS 和 WSS 地址。每个独立进程使用自己的账号和稳定设备名，重复登录同一账号会替换旧会话。

```powershell
$credential = Get-Credential -Message '请输入平台执行器专用账号'
$env:CRAWLER_USER = $credential.UserName
$env:CRAWLER_PASSWORD = $credential.GetNetworkCredential().Password
$env:CRAWLER_DEVICE = 'php-ws-01'
$env:CRAWLER_API = 'http://127.0.0.1:8080'
$env:CRAWLER_WS = 'ws://127.0.0.1:8081'
```

账号和密码必填，其余三项可省略，默认值见上。Linux/macOS 可按相同名称导出环境变量或从服务管理器注入。

```powershell
php worker.php
```

## 首次派单

1. 在管理后台准备一个执行器账号，创建并启用编码为 `ws_demo` 的业务。
2. 启动程序，终端显示设备已登记后，在「业务管理 → 绑定设备」中把 `php-ws-01` 绑定给 `ws_demo`。
3. 在「任务管理」创建该业务的一次性 0 级任务，间隔填 0，超时例如 120 秒，参数填 `{"keyword":"沙发"}`。首次验收只绑定当前示例设备，便于确认由它执行。
4. 打开任务的运行日志，核对设备名、轮次、`success` 和摘要 `已读取关键词「沙发」`。第二个任务填 `{"keyword":""}`，应看到 `fail` 及原因「keyword 必须是非空字符串」。

## 接入已有 PHP 爬虫

`handleFrame` 处理 `welcome/bye/run`。收到 `run` 后，`runBusiness` 校验业务编码及 `params.keyword` 并生成摘要。把示例中的关键词处理换成自己的采集函数。在需要的记录保存成功后返回摘要，失败时抛异常。外层沿用服务器的 `taskId/runCount` 发送 `log` 与 `status`。

这个 CLI 示例的业务会立即返回。长时间阻塞 PHP 回调会影响事件循环处理 Ping、派单或断线通知。已有慢爬虫可交给子进程或异步 I/O，回到事件循环后再发结果，并在超时或断线后结束操作。使用其他业务编码时同步更新 `BUSINESS` 与管理后台绑定。

按 Ctrl+C 停止。收到 `bye` 或 WS 关闭时，CLI 打印原因并退出。临时故障恢复后重新运行命令，遇到停用应等管理员启用后再启动。断线时正在运行的任务以平台记录的轮次结算为准。[执行器消息、心跳与重连](../../WebSocket主动派单接入指南.md)
