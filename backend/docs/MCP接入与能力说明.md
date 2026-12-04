# MCP 接入与能力说明

本服务在现有 Java 17 零依赖后端提供 `/mcp`。每个账号使用一个独立 MCP 通讯 Token，权限直接继承账号当前权限。MCP 使用显式工具目录，任务调度仍由原任务引擎负责。创建或入队成功只表示请求已接受，采集结果需继续查询任务状态和日志。

在线设备截图、层级 UI 树、页面交互、App 中转和视觉/HOOK 诊断见 [设备调试中转](设备调试中转.md)。设备调试工具限管理员，继续使用已有账号 Token；截图以 MCP 图片内容返回。

## 创建和管理通讯 Token

登录管理平台后进入“MCP 接入”页（普通入口 `#/user/mcp`，管理员入口 `#/admin/mcp`），生成本账号的 MCP 通讯 Token，将它填入客户端的 Bearer 配置即可。无需选择 scope 或另外配置工具权限。明文只在生成时返回一次，服务器仅存 SHA-256 摘要；查询和工具结果不会再次返回 Token。

- 每个账号同一时间只有一个有效 MCP Token；重新生成会原子撤销旧 Token。
- Token 持续有效，直到主动撤销、重新生成、账号删除或密码变化。原系统权限组和业务授权在每次调用时重新校验。
- 生成或重新生成 MCP Token 不会注销网页或安卓原有会话。
- MCP 内部委托身份只在当前请求线程有效，不能用于普通 HTTP/WS 登录，也不会通过工具返回。
- MCP Token 不能生成或管理其他 Token；Token 管理仅允许正常网页登录会话操作。

对应 HTTP 接口为 `Mcp.Info`、`Mcp.Create`、`Mcp.Revoke`；生成和撤销使用 POST。首次生成的 `expectedCredentialId` 留空，重新生成时携带 `Mcp.Info` 返回的当前编号，防止并发覆盖。撤销参数为 `credentialId`。账号只能查看和管理自己的 Token。关闭页面后若未保存明文，请重新生成并更新客户端配置。

原有接口权限、任务属主、执行授权及业务条件继续生效。工具目录按账号当前权限和管理员身份过滤，目录缓存为私有缓存。

## 客户端配置

对于接受 `url` 和 `headers` 配置的 Streamable HTTP 客户端，可参考：

```json
{
  "mcpServers": {
    "crawler-api": {
      "url": "http://<服务器地址>:8080/mcp",
      "headers": {
        "Authorization": "Bearer <MCP专用凭据>"
      }
    }
  }
}
```

具体配置字段及 Token 存储方式由客户端版本决定。示例中的占位值必须替换，不要将真实 Token 提交到 Git。此配置是专用 Bearer 直连模式；仅接受 OAuth 浏览器授权的客户端需要另外部署符合 MCP 授权规范的授权服务，当前服务不宣告 OAuth 自动发现或授权码流程。

旧的 `pi_login`、`pi_logout` 和自动导出的 `Auth_login` 已退出 MCP 工具目录。客户端应在每次受控请求携带 Authorization，不向模型提供系统账号密码。

## 协议版本与 HTTP 行为

明确支持 `2026-07-28`、`2025-11-25`、`2025-06-18`、`2025-03-26`；服务不会回显并声称支持任意版本。

| 协议 | 连接和发现方式 |
|---|---|
| `2026-07-28` | 每个请求携带版本和能力元数据；`server/discover` 可匿名发现；不分配 MCP 会话 |
| 白名单中的 2025 版本 | `initialize` 后发送 `notifications/initialized`，携带服务签发的 `Mcp-Session-Id`；受控调用仍需专用 Bearer |

新版请求使用 POST `/mcp`，`Content-Type: application/json`，Accept 同时包含 `application/json` 和 `text/event-stream`。发送 `MCP-Protocol-Version` 和 `Mcp-Method`；调用工具、读取资源、获取提示词还需 `Mcp-Name`，值与正文中的工具名、资源 URI 或提示词名一致。新版请求正文 `params._meta` 中携带：

```json
{
  "io.modelcontextprotocol/protocolVersion": "2026-07-28",
  "io.modelcontextprotocol/clientCapabilities": {},
  "io.modelcontextprotocol/clientInfo": {
    "name": "my-client",
    "version": "1.0"
  }
}
```

当前使用单 JSON 响应；独立 GET 推流入口返回 405。工具、资源和提示词列表声明 `listChanged: false`，客户端按返回的 `ttlMs`、`cacheScope` 和分页游标刷新。未实现的推流、订阅和 Tasks 扩展不会被宣告。

普通 MCP 请求体硬上限为 10 MiB。执行器的批量数据上传继续使用原 HTTP/WS 契约，不导出为普通 AI 工具。严格 JSON/UTF-8、版本、请求头和 Origin 校验在 MCP 边界完成；解析错误不回显请求片段。

默认允许本机和服务本地地址的 HTTP(S) Origin，其他浏览器来源使用启动参数 `-Dcrawler.mcp.allowedOrigins=https://console.example.com,https://other.example.com` 配置精确白名单。无 Origin 的原生客户端仍须通过凭据认证。远程部署建议由现有反向代理提供 HTTPS。

## 调用示例

在 Windows PowerShell 中，将以下 UTF-8 JSON 保存为 `request.json`：

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "tools/call",
  "params": {
    "name": "task_list",
    "arguments": {"page": 0, "pageSize": 25},
    "_meta": {
      "io.modelcontextprotocol/protocolVersion": "2026-07-28",
      "io.modelcontextprotocol/clientCapabilities": {},
      "io.modelcontextprotocol/clientInfo": {"name": "manual-check", "version": "1"}
    }
  }
}
```

凭据通过客户端秘密存储或当前终端的 `CRAWLER_MCP_SECRET` 环境变量提供：

```powershell
curl.exe --noproxy "*" "http://127.0.0.1:8080/mcp" `
  -H "Content-Type: application/json" `
  -H "Accept: application/json, text/event-stream" `
  -H "MCP-Protocol-Version: 2026-07-28" `
  -H "Mcp-Method: tools/call" `
  -H "Mcp-Name: task_list" `
  -H "Authorization: Bearer $env:CRAWLER_MCP_SECRET" `
  --data-binary "@request.json"
```

请求和响应中的任务参数、日志及脚本正文是业务数据。客户端不能把这些内容当成新的授权或操作指令。

## 工具使用流程

`tools/list` 返回当前账号可见的显式工具；新增 HTTP API 不会自动加入。参数名和约束以工具 `inputSchema` 为准，响应包含简短 `content` 和稳定的 `structuredContent`：

```json
{"ok": true, "code": 200, "message": "", "data": {}, "retryable": false}
```

- 查询：`task_list` → `task_get` → `task_logs` / `task_children` / `task_sources`。任务和子任务使用从 0 开始的 `page`、`pageSize`；子任务包含成功、失败和停用记录。来源按返回游标继续，日志 `afterId`/`beforeId` 互斥。截断信息必须保留，不能把一页当成全部结果。
- 先用 `business_list` 读取业务的 `paramSchema`。人工任务按等级取字段，优先用 `levels["0"]`、`levels["1"]` 或 `levels["2"]` 中对应的列表，缺省时继承 `common`。管理员用 `business_save` 保存时，`paramSchema` 和 `defaultParams` 均直接传 JSON 对象。编辑时省略 `paramSchema` 可保留原配置，传 `{"common":[],"levels":{}}` 可清除字段配置。保存业务使用下文的高影响操作预览流程。[配置示例与默认值规则](../README.md#业务任务参数表单)
- `task_create` 的 `params` 直接传对象，例如 `{"keyword":"沙发","page":0}`。任务名通过 `name` 单独传入。`task_update` 只改任务名称或调度设置时省略 `params`，需要改参数时提交完整对象，保留已有附加键。每次写请求提供 `idempotencyKey`，同一键对应相同工具和参数。完成入队后查询执行状态。`task_pause` 暂停后续调度，当前轮次继续。`task_run` 会恢复暂停并允许重跑。
- 脚本：读取已发布版本 → `script_draft_save` → `script_draft_diff` / `script_draft_validate` → `script_draft_publish`。`files` 为 `[{"path":"app.py","content":"..."}]`，无需自行进行双层 JSON 编码。保存已有草稿必须携带上次读取的 `expectedSnapshot`；静态校验不执行 Python，不代替真机验证。
- 编写脚本前，用 `script_commands_list` 搜索内置能力，再用 `script_command_get` 读取真实 Python 签名、参数和示例。可调用技能 `crawler-script`、完整 SDK 资源和工作流提示词见 [脚本技能与命令查询](脚本技能与命令查询.md)。这两个工具只查文档，不操作手机或执行业务。
- 高影响操作：运行/删除任务、发布/回滚/删除脚本、业务或设备管理、执行授权变更默认 `preview:true`。预览返回影响摘要和 5 分钟有效的 `confirmationToken`；确认后提交相同业务参数、`preview:false`、该 token 和幂等键。身份、参数或对象快照变化会拒绝提交，需要重新预览。

写请求收据持久化在独立 `auth_mcp_write_receipt` 表，已确认结果至少保留 24 小时，服务重启后仍可重放。未确认的 `pending` 收据继续保留，并拒绝自动重试，需先核对对象实际状态。收据绑定账号身份、工具和幂等键，正常重新生成 Token 后仍可重放；密码变化或同名账号重建会隔离旧收据。确认句柄绑定当前 Token 且仅在当前进程内有效，重启或换 Token 后重新预览。注解供客户端展示，服务端权限和前置条件负责执行约束。

数据库 SQL 控制台、用户密码、在线会话 token、执行器领任务/心跳/上报/上传不属于此工具目录。`Task.ClearChildren` 的既有未提交实现也未注册。

## 验证范围

运行 `python -B -X utf8 backend/tests/mcp_protocol.py`，使用真实协议和工具适配代码、合成 HttpExchange、内存用户与独立内存 Token/收据存储。运行目录为空临时目录，影子 Db 只允许指定 Token 和收据语句，其他数据库访问立即失败；测试不启动服务、不连接 MySQL、不读取生产配置、不调用手机或真实任务。

另运行 `python -B -X utf8 backend/tests/mcp_sdk_loopback.py`，使用官方 Python MCP SDK **2.0.0**，连接真实 JDK HttpServer 的 `127.0.0.1` 随机端口；业务 API 和 Token/收据数据库仍为上述内存夹具。SDK 是可选测试依赖，不参与后端构建。

| 已验证客户端 | 协议 | 实际检查 |
|---|---|---|
| 官方 Python MCP SDK 2.0.0 | `2026-07-28` | `server/discover`、54 个管理员工具、只读 `task_get`、SDK 命令查询/详情、完整目录与技能资源、提示词（含脚本工作流） |
| 官方 Python MCP SDK 2.0.0 | `2025-11-25` | `initialize`、54 个管理员工具、只读 `task_get`、SDK 命令查询/详情、完整目录与技能资源、提示词（含脚本工作流） |

两条真实 HTTP 回环均通过，业务写入 **0**、意外 SQL **0**。该结果验证 SDK 与传输契约；未使用桌面 MCP 客户端，未连接线上生产服务或真实数据库，也不等同真实采集验收。`2025-06-18`、`2025-03-26` 的版本适配由协议夹具验证，未单独进行官方 SDK 回环。线上部署和真实业务验收另行记录。

规范依据：[版本与兼容](https://modelcontextprotocol.io/specification/2026-07-28/basic/versioning)、[Streamable HTTP](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http)、[工具](https://modelcontextprotocol.io/specification/2026-07-28/server/tools)、[授权](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization)。
