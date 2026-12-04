# Python 爬虫接入 WebSocket 派单

此目录的 [worker.py](worker.py) 可以直接运行在 Windows 或 Linux 上。程序登录一次，建立 WebSocket 并等待平台发来 `run`。把现有 Python 爬虫接进来时，改 `run_task(task)` 即可。

## 1. 安装与配置

从本目录运行命令。下面选用 Python 3.10 及以上、`websockets==15.0.1`。WebSocket 库只安装在执行器的虚拟环境里。[同步客户端 API](https://websockets.readthedocs.io/en/15.0.1/reference/sync/client.html)

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install websockets==15.0.1
$env:CRAWLER_API = 'http://127.0.0.1:8080'
$env:CRAWLER_WS = 'ws://127.0.0.1:8081/'
$env:CRAWLER_DEVICE = 'ws-python-01'
.\.venv\Scripts\python.exe worker.py
```

Linux 上运行 `python3 -m venv .venv`、`.venv/bin/python -m pip install websockets==15.0.1`，然后执行 `.venv/bin/python worker.py`。远程部署需将两个地址改为执行器可访问的服务端地址。启用 TLS 的入口分别使用 `https://` 和 `wss://`。密码在交互提示中输入时不回显。服务部署也可由进程环境提供 `CRAWLER_USER` 与 `CRAWLER_PASSWORD`。

## 2. 从设备上线到第一条任务

1. 管理员在「设备管理 → 接入新设备」准备一个专用账号。运行示例并输入该账号。终端出现“设备 ws-python-01 已上线，等待派单”时，后台可看到设备。
2. 在「业务管理」新建或选用已启用的 `ws_demo`，在「绑定设备」勾选 `ws-python-01`。要单独验收本机，可只将这次测试业务绑定到此设备。
3. 在「任务管理」新建 `ws_demo` 的跟任务，参数填 `{"keyword":"沙发"}`，间隔 0、超时 120 秒。程序会打印任务编号、轮次和已发送的状态。后台本轮日志及结果说明应出现“已读取关键词「沙发」”。
4. 再用 `{"keyword":""}` 建一条一次性任务。预期状态为 `fail`，结果说明为“keyword 必须是非空字符串”。两次均可在任务管理中核对执行设备、轮次与最终结果。

## 3. 接入自己的函数

`login` 以 URL 编码表单向 `Auth.Login` 提交账号密码，并从 JSON 的 `data.token` 取会话。连接打开后，`work` 立即发 `hello`，携带 `token`、固定设备名和 `types=["ws_demo"]`。`welcome` 表示登记成功。每个 `run` 本身就是已分配的一轮，含 `taskId`、`runCount`、`bizCode`、`params` 和 `timeoutSeconds`。

把 `run_task` 的示例返回语句改为调用原有爬虫，使用解析后的 `keyword`，完成所需的存储后返回简短摘要。该函数抛出的异常会转为 `fail`。摘要会进入平台日志，请使用不含凭据的业务错误信息。若换用自己的业务编码，同时调整 `types`、`run_task` 的编码判断和后台业务绑定。`work` 会将 **原任务编号和轮次** 写入 `log.lines` 所在的消息及最终 `status` 消息。

## 4. 断开与恢复

Ctrl+C 停止程序。服务端发送 `bye` 时程序显示原因并退出。网络中断或服务重启后，确认服务与账号可用，再用原设备名重新运行即可。被停用时先由管理员启用设备。每次启动会重新登录，同一账号的其他会话会失效。

平台可将已派发且尚未结算的任务判为断线失败。恢复连接后等待新的 `run`。对于已经向业务系统写过数据的一轮，应按 `taskId/runCount` 核对并去重。示例只处理短任务。接入真实爬虫时按 `timeoutSeconds` 设置请求超时和停止条件。WebSocket 库会自动回应协议级 Ping。[完整派单协议](../../WebSocket主动派单接入指南.md)
