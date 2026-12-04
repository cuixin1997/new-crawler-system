# Chrome 扩展接入 WebSocket 派单

本目录是可直接加载的 Manifest V3 扩展。`executor.html` 是独立的扩展标签页，可以在页面里登录、等待派单，并看到最近 20 条回报。密码与 token 只在本次连接的页面内存中使用。扩展示例处理 `ws_demo` 的关键词，不需要读取用户的浏览记录。

## 1. 加载并登录

1. 在桌面 Chrome 打开 `chrome://extensions/`，启用「开发者模式」，点击「加载已解压的扩展程序」，选择本 `chrome` 目录（包含 [manifest.json](manifest.json)）。
2. 从扩展菜单点击「WebSocket 派单执行器」。也可以从其详情页打开「扩展程序选项」。页面一旦连接即可切换到其他标签页，保持执行器标签页和浏览器打开即可接收派单。[Chrome 扩展选项页](https://developer.chrome.com/docs/extensions/develop/ui/options-page)
3. 填好下表，点击「连接」。回环 HTTP 主机已在清单声明。换用其他主机时，Chrome 会按需请求你允许访问所填 HTTP 服务主机。使用你管理的平台地址和专用执行器账号，远程服务具备 TLS 入口时填写 HTTPS/WSS。[Chrome 跨源请求与主机权限](https://developer.chrome.com/docs/extensions/develop/concepts/network-requests) · [运行时申请权限](https://developer.chrome.com/docs/extensions/reference/api/permissions)

| 界面字段 | 配置名 | 示例或来源 |
|---|---|---|
| HTTP 服务地址 | `CRAWLER_API` | `http://127.0.0.1:8080`，用于登录 |
| WebSocket 地址 | `CRAWLER_WS` | `ws://127.0.0.1:8081/`，用于派单和回报 |
| 设备名 | `CRAWLER_DEVICE` | `ws-chrome-01`，每个浏览器配置文件取唯一名称 |
| 执行器账号 | `CRAWLER_USER` | 管理员在「设备管理 → 接入新设备」准备的独立账号 |
| 密码 | `CRAWLER_PASSWORD` | 在密码框输入，点击连接时立即清空 |

这些配置在表单中填写。浏览器扩展无法直接读取终端环境变量。`127.0.0.1` 指浏览器运行的那台电脑。

## 2. 接到第一条任务

1. 页面出现“设备 ws-chrome-01 已上线，等待派单”后，在后台「业务管理」新建或选用启用的 `ws_demo`，在「绑定设备」中勾选此设备。单独测试扩展时可以只绑定当前设备。
2. 在「任务管理」创建 `ws_demo` 的一次性跟任务，参数 `{"keyword":"沙发"}`，间隔 0、超时 120 秒。页面将显示对应任务编号、轮次、已发送的 `success` 与关键词摘要。打开后台任务核对轮次、设备、日志和最终状态。
3. 另建任务并传 `{"keyword":""}`。页面及后台应能看到 `fail`，并显示“keyword 必须是非空字符串”。

## 3. 连接和业务代码在哪里

[open.js](open.js) 只负责从工具栏打开执行器页面。[executor.js](executor.js) 的表单提交处理器向 `Auth.Login` 发送账号密码，然后建立原生 WebSocket。`listen` 在 `open` 回调中立即以 `hello` 提交 token、设备名和 `types=["ws_demo"]`，遇到 `welcome` 更新页面状态，遇到 `bye` 显示服务端原因并断开。

平台发来 `run` 时，`runTask(task)` 按 `bizCode` 和 `params` 处理关键词。`listen` 将结果发成两帧：`log` 的 `lines` 是字符串数组，`status` 帧带 `success/fail` 与简短说明。两帧使用收到的同一 `taskId/runCount`。若要抓取网页字段，可让扩展在获准的页面运行内容脚本，把结果传回执行器页，再回报该轮。需要异步等待时将消息回调改为 `async` 并 `await runTask(task)`。按需要声明目标网站及脚本权限，平台凭据留在扩展页面。[Chrome 内容脚本](https://developer.chrome.com/docs/extensions/develop/concepts/content-scripts)

## 4. 标签页寿命与重连

点击「断开」、关闭执行器页、浏览器退出或网络中断都会结束连接。重新打开执行器页，填写密码，使用原设备名点击「连接」。在原页面断线时，也可直接重新输入密码连接。服务端发来“设备已被停用”时，应由管理员先启用。断线前已收到的任务可能被平台结算为失败。重新连接后只处理平台新发的 `run`。

此实现的连接归执行器页所有，工具栏弹窗和后台 service worker 都不持有它。要实现完全后台运行，需要另外处理 service worker 休眠、恢复和任务中断。Chrome 116 起，在 30 秒窗口内收发 WebSocket 消息可以延长后台 worker 的生命周期。[Chrome 的 WebSocket 生命周期说明](https://developer.chrome.com/docs/extensions/how-to/web-platform/websockets)

[返回主动派单总指南](../../WebSocket主动派单接入指南.md)
