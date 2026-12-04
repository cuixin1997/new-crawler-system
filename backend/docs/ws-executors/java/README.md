# Java 17 执行器接入

[PushWorker.java](PushWorker.java) 是可编译的常驻进程。它用 JDK 17 的 `HttpClient` 登录平台，从 WebSocket 接收 `ws_demo` 任务，调用 Java 函数处理 `params`，再发日志和终态。本例使用仓库已有的 [framework.Json](../../../framework/Json.java)，无需安装构建工具。

## 编译并运行

在仓库根目录打开 PowerShell。复制下面的命令，将账号改成管理员为这台执行器创建的专用账号。类文件写到系统临时目录。

```powershell
$classes = Join-Path $env:TEMP 'crawler-ws-java'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
javac --release 17 -encoding UTF-8 -d $classes backend/framework/Json.java backend/docs/ws-executors/java/PushWorker.java
$env:CRAWLER_API = 'http://127.0.0.1:8080'
$env:CRAWLER_WS = 'ws://127.0.0.1:8081'
$env:CRAWLER_USER = 'worker_java'
$env:CRAWLER_DEVICE = 'java-ws-01'
java -cp $classes PushWorker
```

在 Linux/macOS 上用下面的命令编译同一份源码。

```sh
classes="$(mktemp -d)"
javac --release 17 -encoding UTF-8 -d "$classes" backend/framework/Json.java backend/docs/ws-executors/java/PushWorker.java
export CRAWLER_API='http://127.0.0.1:8080' CRAWLER_WS='ws://127.0.0.1:8081'
export CRAWLER_USER='worker_java' CRAWLER_DEVICE='java-ws-01'
java -cp "$classes" PushWorker
```

两种启动方式都会在交互式终端提示输入密码。作为系统服务运行时，由服务管理器给进程注入 `CRAWLER_PASSWORD`。远端平台须把 HTTP 和 WS 两个地址都改成执行器实际可达的地址。

## 第一次接单

1. 终端出现“已登记 java-ws-01”，说明平台已返回 `welcome`，程序会继续保持连接。
2. 管理员在「业务管理」启用或创建编码为 `ws_demo` 的业务，在「绑定设备」选中 `java-ws-01`。若要单独验收 Java，只将测试业务绑定给这台设备。
3. 在「任务管理」新建该业务的一次性跟任务，间隔设为 0，参数填 `{"keyword":"沙发"}`。设备空闲且任务到期时，由服务端推送 `run`。
4. 任务详情应显示对应设备、该轮日志“开始处理任务”、成功状态和“已读取关键词：沙发”。再新建参数为 `{"keyword":""}` 的任务，预期状态为失败，说明为“需要非空字符串 keyword”。

## 换成自己的 Java 业务

- 在 `handle(Map<?, ?> params)` 中调用已有爬虫，等结果落库或交付完成后返回简短摘要。业务失败时抛出运行时异常，消息可写明哪项业务输入需要修正。摘要与错误文本都会显示在平台任务详情里。
- `runTask` 从本次 `run` 原样取出 `taskId`、`runCount`，先发 `log`，最后发一次 `status`。`sendText(...).join()` 等到本地发送结束，最终是否结算可在平台查看。
- 增加业务时，同时修改 `hello.types`、`runTask` 的业务分派和后台绑定。每一条 `run` 的 `params` 都直接来自该任务。示例也可与其他语言的执行器共用调度平台。
- `onText` 将同一条消息的分段合并，在 `last=true` 时解析 JSON。接收回调请求下一段数据，单线程工作池处理业务，使网络层可继续处理 Ping 和断开。JDK 自动处理协议级 Pong。[JDK 17 WebSocket](https://docs.oracle.com/en/java/javase/17/docs/api/java.net.http/java/net/http/WebSocket.html) · [Listener 回调](https://docs.oracle.com/en/java/javase/17/docs/api/java.net.http/java/net/http/WebSocket.Listener.html)

## 断线和关闭

此示例每次启动建立一条会话，收到 `bye` 或连接关闭后退出。停用、设备名冲突、登录失效时，先看终端中的平台原因。修正后用同一设备名重新启动。若需在长时间网络波动时自动恢复，可在执行器内加入带退避的连接循环，对停用或账号配置错误停止重试。

关闭时工作池会中断正在运行的任务。把网络调用或长循环接入 `handle` 时，要给 I/O 设置超时、响应中断，并在写入外部系统时使用稳定的业务去重键。断开时服务端会处理当前轮次，重连只接收新的 `run`。需要派生下级任务时，可参考 [SampleWorker 的 spawn 示例](../../../examples/SampleWorker.java)。

[返回主动派单总指南](../../WebSocket主动派单接入指南.md)
