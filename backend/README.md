# backend · π 风格接口服务

一个模仿 [PhalApi（π框架）](https://github.com/phalapi/phalapi) 开发体验的 **Java 极简接口后端**：
零依赖（只用 JDK 自带 HttpServer，不需要 Maven/第三方库）、`?s=类名.方法名` 路由、
`getRules()` 声明参数自动校验、**在线接口文档自动生成 + 在线调试**。

## 环境要求

任务列表/APP子任务分页及后台分批扫描契约见 [任务查询分页](docs/任务查询分页.md)。

采集扩展（多APP、任意层级上传、业务去重、RabbitMQ、手机账号限流和钉钉）的配置与脚本调用见 [采集内置接口与运行配置](../docs/采集内置接口与运行配置.md)。

管理员在“采集调度 → 待入库消息”查看队列统计；RabbitMQ 管理端口独立配置。独立 Python [小红书解析入库工具](../tools/mq_ingestor/README.md) 支持消息业务编号映射、七表解析预览、多表事务和失败重试；原通用字段映射保留为 `--generic`。统计不消费消息；入库由工具中手动启动。

- JDK 17 或更高（本机已安装 Temurin 17 即可，无需 Maven）

后台独立启动已编译的后端：在 `backend/` 执行 `powershell -NoProfile -File .\start-background.ps1`。
启动器通过桌面 Shell 隐藏启动，避免依赖当前工具终端的进程生命周期；检查8080/8081和HTTP就绪，已运行时复用，不结束占用端口的其他进程。
日志在 `out/background-service/`。源码有改动时仍须先编译，前台启动继续使用 `run.bat`。

启动先独占 `data/backend.lock` 并绑定 HTTP/WS 两个端口，成功后才加载数据库和处理上次中断任务；初始化期间 HTTP 返回 503。端口或实例冲突会直接退出，不修改任务/设备状态。锁文件可保留，是否占用由操作系统文件锁决定。HTTP 与 WS 端口必须不同。

2026-10-22 的逻辑修复、接口兼容边界及隔离验证见 [系统逻辑修复记录](docs/系统逻辑修复-20261022.md)。

## 启动

服务器 Docker 部署见 [Docker 全栈与宝塔步骤](../docs/Docker部署.md)，编排内含前端、后端、MySQL 和 RabbitMQ；开发机执行 `python tools/build_server_release.py --mode docker` 生成已编译发布包。

服务器直接 Git 拉取部署使用仓库根 `compose.yaml`，首次执行 `sh deploy/docker/init-env.sh` 和 `docker compose up -d --build`。后续在宝塔终端执行 `bash /www/server/crawler/deploy/docker/update.sh` 更新应用。详见 [Git 拉取部署步骤](../docs/Git拉取部署.md#后续更新)。

双击 `run.bat`（或在本目录命令行执行它），看到下面的输出即成功：

```
=======================================================
  π 风格接口服务已启动（零依赖，只需 JDK）
  接口文档 : http://localhost:8080/docs
  接口首页 : http://localhost:8080/?s=Site.Index
  已发现接口类 : Demo, Site
=======================================================
```

- 接口文档（自动生成，可在线调试）：<http://localhost:8080/docs>
- 前端数据平台/管理后台（React + MUI）：<http://localhost:8080/ui/>（默认账号 admin / admin123；需先构建前端，见下文）
- 文档页每个接口都有**调用代码一键复制**：fetch / axios / curl / Python / Markdown 文档五种格式，复制给前端或同事直接用
- 换端口：改 `App.java` 里的 `PORT` / `WS_PORT`，或命令行 `java -cp out App 9090 9091`（第 2 个参数是**执行器 WebSocket 端口**，默认 8081）

## 目录结构

```
backend/
├── run.bat            一键编译 + 启动
├── stop.bat           停止服务（结束占用端口的进程）
├── App.java           启动入口（端口配置）
├── framework/         框架核心（一般不用动）
│   ├── ApiServer.java   HTTP 服务 + ?s=路由 + 参数校验 + 接口自动发现 + 登录鉴权拦截
│   ├── Api.java         接口基类（getString/getInt 取参、getUsername 取当前登录用户）
│   ├── ApiParam.java    参数规则（链式声明）
│   ├── ApiResult.java   统一返回 {ret, data, msg}
│   ├── ApiException.java 业务异常（throw 即报错）
│   ├── AuthManager.java  登录与权限引擎（用户/权限组（含接口勾选授权）/会话，持久化到 MySQL auth_* 表）
│   ├── TaskManager.java  爬虫任务引擎（设备注册/业务目录/任务表/调度循环/下级任务派生，持久化到 MySQL crawler_* 表）
│   ├── WsServer.java     极简 WebSocket 服务端（RFC 6455 子集，纯 JDK 手写，执行器接入端口 8081）
│   ├── McpEndpoint.java  /mcp 端点（版本适配、账号通讯Token、显式业务工具、资源与提示词）
│   ├── Json.java        极简 JSON 序列化 + 解析
│   ├── MySql.java       零依赖 MySQL 客户端（纯 JDK 实现 41 号协议：认证/COM_STMT 预处理/参数绑定）
│   ├── Db.java          数据库访问门面（Db.query/execute/cell，单连接复用+自动重连，配置读 data/db.json）
│   ├── DocsPage.java    /docs 文档页（含权限徽标）
│   └── Title/Desc/ReturnNote.java  接口元信息注解
├── api/               业务接口目录（以后在这里写）
│   ├── Site.java        示例：欢迎接口、服务器时间
│   ├── Demo.java        模板：回声接口（含完整参数校验示例）
│   ├── Auth.java        登录鉴权（Login/Logout/Me/ChangePassword）
│   ├── Database.java    数据库管理（Ping/Tables/SQL控制台/Reload，仅 admin 组）
│   ├── Admin.java       权限管理（用户/权限组/接口勾选授权/会话，仅 admin 组）
│   ├── Task.java        爬虫任务（提交/列表/日志/立即执行/暂停恢复/编辑/删除，需登录）
│   ├── Biz.java         业务目录（列表需登录；保存/删除仅 admin 组）
│   └── Device.java      设备管理（列表需登录；启停/删除仅 admin 组）
├── examples/
│   └── SampleWorker.java 示例执行器（演示 WS 接入协议 + 三级任务链，也是联调测试工具）
└── data/
    ├── db.json          数据库连接配置（含密码，已 gitignore；模板见 db.example.json）
    ├── db.example.json  数据库配置模板（入库）
    └── auth.json.bak    旧文件版权限数据备份（首次启动已自动迁移 MySQL，均 gitignored）
```

## 新增一个接口（三步）

以「获取用户信息」为例：

**第 1 步**：在 `api/` 目录新建 `User.java`（或加到现有类里）：

```java
package api;

import framework.*;
import java.util.*;

public class User extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("getInfo", List.of(
            new ApiParam("id").type("int").require(true).min(1).desc("用户ID"),
            new ApiParam("fields").type("array").desc("要返回的字段，逗号分隔")
        ));
        return rules;
    }

    @Title("获取用户信息")
    @Desc("按用户ID查询用户信息")
    @ReturnNote("id 用户ID; name 用户名")
    public Object getInfo() {
        int id = getInt("id");          // 已按规则校验：必填、>=1、必须是整数
        // ... 这里写业务逻辑（查库/调接口等）...
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("name", "张三");
        return data;                    // 返回值就是响应里的 data
    }
}
```

**第 2 步**：重启 `run.bat`。

**第 3 步**：打开 <http://localhost:8080/docs>，新接口 `User.getInfo` 自动出现，直接在线调试。

## 参数规则一览（ApiParam 链式方法）

| 方法 | 作用 | 示例 |
|---|---|---|
| `type(t)` | 类型：string/int/long/float/bool/enum/array | `.type("int")` |
| `require(b)` | 是否必填，默认 false | `.require(true)` |
| `def(v)` | 默认值（未传时使用） | `.def("1")` |
| `min(v)` / `max(v)` | 数值范围；string 时为长度范围 | `.min(1).max(100)` |
| `range(...)` | enum 类型的可选值 | `.range(",", "-")` |
| `desc(v)` | 参数说明（自动进文档） | `.desc("用户ID")` |

框架自动校验，出错返回如 `{"ret":400,"msg":"参数 id 必填"}`，无需手写校验代码。
业务中要主动报错：`throw new ApiException("余额不足");`

## 怎么调用接口

统一格式：`http://localhost:8080/?s=类名.方法名&参数=值`（也支持路径式 `/api/类名/方法名`）。

```
# GET 请求（浏览器直接打开也行）
http://localhost:8080/?s=Site.Index&username=张三
http://localhost:8080/?s=Demo.Echo&msg=你好&times=3&sep=-

# curl 示例
curl "http://localhost:8080/?s=Demo.Echo&msg=hi&times=3"
curl -X POST -d "msg=hi&times=2" "http://localhost:8080/?s=Demo.Echo"   # POST 表单

# 路径式写法（等价）
http://localhost:8080/api/Site/Time
```

统一返回格式（与 PhalApi 一致）：

```json
{ "ret": 200, "data": { "title": "Hello π" }, "msg": "" }
```

| ret | 含义 |
|---|---|
| 200 | 成功，数据在 data |
| 400 | 参数错误或业务错误（看 msg） |
| 401 | 未登录或登录已过期（需 Auth.Login 获取 token） |
| 403 | 已登录但无权限（所属权限组未被授权） |
| 404 | 接口类/方法不存在 |
| 500 | 服务器内部错误 |

## 登录与权限管控

多维度权限模型，在**前端管理后台 <http://localhost:8080/ui/>**（admin 账号登录后进入 #/admin/* 路由）可视化配置（推荐），
也可通过 `Auth.*` / `Admin.*` 接口用 curl 操作。首次启动自动创建内置管理员 **admin / admin123**（请尽快改密）。

### 权限模型（只有权限组一层，简单直接）

1. **每个权限组勾选一批接口**（管理后台「权限组 → 设置权限」勾选；也支持 `类.方法` 精确 / `类.*` 整类 / `*` 全部）
2. **未被任何组勾选的接口默认公开**（无需登录即可调用）；接口一旦被某组勾选，就只有勾选它的组（登录后）能调用
3. **admin 组为超级管理员**：默认拥有全部权限、无需任何配置；`Admin.*` / `Database.*` 管理接口仅 admin 组可用（内置固定）
4. 登录/登出/`Auth.CheckCredentials` 公开、`Auth.Me` / `Auth.ChangePassword` 需登录（内置固定）；一个用户只属一个权限组，改组立即生效

### 快速上手（curl）

```bash
B=http://localhost:8080

# 1. 登录拿 token（同一账号重复登录会踢掉旧 token，单点在线）
TK=$(curl -s "$B/?s=Auth.Login" --data-urlencode "username=admin" --data-urlencode "password=admin123" | grep -o '"token":"[^"]*' | cut -d'"' -f4)

# 2. 携带 token 调用受控接口（三种方式任选）
curl "$B/?s=Admin.Overview&token=$TK"                # 参数
curl -H "token: $TK" "$B/?s=Admin.UserList"          # Header token
curl -H "Authorization: Bearer $TK" "$B/?s=Admin.UserList"

# 3. 完整配置流：建组 → 勾选接口 → 建用户
curl "$B/?s=Admin.GroupAdd&name=爬虫组&desc=爬虫业务&token=$TK"
curl "$B/?s=Admin.GroupSetApis&name=爬虫组&apis=Site.Time&token=$TK"   # 也可整类 Site.* 或 *
curl -H "token: $TK" "$B/?s=Admin.UserAdd" --data-urlencode "username=u1" --data-urlencode "password=123456" --data-urlencode "group=爬虫组"
# 此时 Site.Time：无 token → ret=401；u1（爬虫组）→ 200；其他组用户 → 403；admin → 200
# 未被任何组勾选的接口（如 Site.Index）对所有人公开

# 4. 撤销（清空该组全部接口授权，恢复这些接口默认公开）
curl "$B/?s=Admin.GroupSetApis&name=爬虫组&token=$TK"
```

> 密码、secret、webhook 等敏感字段必须通过 POST 表单体提交，不能放在 URL 中，否则返回 `ret=400`。
> Windows 下可用 `curl.exe "http://localhost:8080/?s=Auth.Login" --data-urlencode "username=你的账号" --data-urlencode "password=你的密码"`；不要加 `-G`，以免把表单转为 URL 参数。
> 升级前已打开的网页若仍报此错误，请按 Ctrl+F5 强制刷新后重试；新版 /ui/ 已自动使用 POST 提交敏感字段。

### 登录状态说明

- **权限数据（用户/组/规则/配置项）全部存于 MySQL 的 auth_\* 六张表**，启动时自动建表并加载；
  旧 data/auth.json 首次启动自动迁移并备份为 auth.json.bak；**数据库不可用时服务启动失败**（绝不静默降级成默认账号）
- token 有效期默认 7 天（`Admin.TokenExpireSet&hours=N` 可调），**服务重启后全部失效需重新登录**（会话按设计只存内存）
- **防在线爆破：同一账号连续 5 次密码错误临时锁定 10 分钟**（锁定期间正确密码也拒绝；管理员重置密码可立即解除；登录与连接凭据验证共用）
- 改用户权限组、删用户、重置密码均**立即生效**（无需重新登录）
- 仅检查连接时使用 `POST Auth.CheckCredentials`，请求体传 `username` / `password`，返回 `ok` / `username`，不创建或撤销会话，沿用登录失败锁定规则。不要用重复登录代替连接检查。
- 删除用户会事务化撤销执行授权和业务设备绑定，停用原设备，把任务/来源/设备历史归属转为不可注册的归档标识；`auth_deleted_user` 保留原用户名映射。同名新账号不会继承历史任务或设备，需使用新的设备名并重新绑定业务。
- 在线会话可在前端管理后台（/ui/）查看/踢出
- 密码为 SHA-256 加盐哈希后存储于 MySQL 的 auth_user 表
- 忘记 admin 密码：数据库执行 `DELETE FROM auth_user WHERE username='admin'` 后重启，即自动重建 admin/admin123
- 业务接口内取当前登录用户：`getUsername()`（需登录的接口中恒非空）

## 爬虫任务模块（设备 / 业务 / 任务三级体系）

在 /ui/ 前端使用：**任务管理**（所有登录用户，管理后台与用户门户都有入口）、**设备管理 / 业务管理**（仅 admin 组）。
系统只负责任务的提交、调度、状态与日志，**不存抓取到的业务数据**（由执行器自行处理）。

### 三级任务模型（level 反映数据依赖）

```
跟任务（level 0）        周期抓「列表」，可设固定间隔重复执行
  └─ 1级任务（level 1）   抓跟任务发现的目标（如「详情」），挂在上级任务下
       └─ 2级任务（level 2） 再下一层
```

- 下级任务两个来源：①执行器跑完上级任务后通过 WS `spawn` 消息**自动申报**（主流程）；②用户在页面手动创建（必选上级任务，级别须相邻）
- 一次性任务跑完即终态；间隔任务每次跑完自动排下一轮（`next_run_at = now + interval`），暂停/恢复/立即执行随时可控
- 执行超时（默认 600 秒，可按任务配置）或设备断开连接的任务自动判失败，间隔任务照常排下一轮
- 数据落在 MySQL 四张表（启动自动建表）：`crawler_device`（设备）、`crawler_business`（业务）、`crawler_task`（任务）、`crawler_task_log`（日志，每任务保留最近 5000 行）

任务日志支持按关键词、级别与执行轮次筛选、暂停刷新、跟随最新及复制/下载筛选结果。默认先读最近500条，`Task.Log(id,limit,afterId,beforeId)` 可按行号读取新增或更早记录；两个游标不可同时使用，返回仍为时间正序数组，limit最大5000。界面每3秒只读取新增记录，不反复下载整份历史。旧日志缺少执行起点时显示“未标记轮次”，不推断归属。

### 业务任务参数表单

例如，商品搜索的跟任务需要搜索词和页码，一级详情任务只需要商品编号。

1. 管理员打开「业务管理 → 编辑业务 → 任务参数字段」，在「共用」页点「批量添加 key」，粘贴下列两行。每行可只填 key，也可用空格分隔 key 和显示名称，或直接粘贴 Excel 两列。遇到重复 key 会指出行号，修正后可重新添加。

   ```text
   keyword 搜索词
   page 起始页
   ```

2. 将「搜索词」设为文本、必填，将「起始页」设为数字，勾选「设置默认值」并填 `1`。点「1 级 → 单独配置此级别」，移除复制过来的两项，通过「批量添加 key」输入 `sku 商品编号`，选文本、必填。保存业务。0 级和 2 级继续继承共用字段，一级只显示商品编号。使用「恢复继承」可让一级重新跟随共用字段。独立列表中移除全部字段并保存，会保留该级的空列表。
3. 在「任务管理」选择这个业务和 0 级，填写任务名称，再在「搜索词」输入“沙发”。保留默认页码时，执行器收到 `{"keyword":"沙发","page":1}`。任务名称单独保存。批量添加的每个名称都会创建一条任务，本次填写的参数由这些任务共用。若需要不同关键词，应分别提交对应参数。

已有业务的 JSON 默认值可在字段编辑器下方的「高级 · 旧版默认参数」查看和修改。所有级别继承且共用字段为空时，任务页沿用原有参数输入方式，创建时参数留空才整体使用业务默认 JSON。启用字段配置后，当前级别每个字段依次取任务显式值、字段默认值、旧版 JSON 中的同名值。创建任务或恢复默认参数时，旧版 JSON 中与各级字段都无关的附加键仍会带入，仅属于其他级别的默认字段不会自动出现。

手动清空可选文本时可提交空字符串。可选数字若设有默认值，清空输入框会使用业务默认值。

**通过接口管理。** `Biz.List` 的 `paramSchema` 返回对象或 `null`。上述配置对应下面的对象。HTTP `Biz.Save` 将它序列化为 JSON 字符串放入表单的 `paramSchema` 参数。编辑已有业务时，省略此参数保留原配置，显式传 `{"common":[],"levels":{}}` 可清空配置。等级键缺省表示继承，等级键对应的数组完整替换共用列表，例如 `"1":[]` 表示一级无表单字段。

```json
{
  "common": [
    {"key": "keyword", "label": "搜索词", "type": "text", "required": true},
    {"key": "page", "label": "起始页", "type": "number", "required": false, "defaultValue": 1}
  ],
  "levels": {
    "1": [{"key": "sku", "label": "商品编号", "type": "text", "required": true}]
  }
}
```

**数字与编辑。** 数字字段在 JSON 中传有限数字，`0` 是有效值。保存字段配置时，整数默认值范围为 `-9007199254740991` 至 `9007199254740991`，超长编号请使用文本类型。这个范围适用于字段定义中的默认值。HTTP `Task.Submit` 与 `Task.Update` 的 `params` 使用 JSON 对象字符串。编辑时省略 `params` 可保留已有任务参数，即使业务字段已变化。显式提交 `params` 会整体替换，调用方应同时携带要保留的附加键。传 `resetParams=1` 可按当前级别恢复默认值，它与 `params` 互斥。必填字段若没有可用默认值，需显式填写。已存任务保留自己的参数，执行器自动派生子任务时继续使用原派生接口的参数。HTTP 拉取与 WebSocket 派单均通过原有 `params` 对象传递执行参数。

### 执行器（设备）接入协议

执行器是**任何语言实现的爬虫程序**，与后端通过 WebSocket 长连接通讯（`ws://主机:8081`，RFC 6455，
消息为 UTF-8 JSON 文本帧）。接入四步：

1. 在「设备管理 → 接入新设备」填写专用账号和 6–64 位设备密码，再创建账号。登录指引和配置二维码使用你填写的密码。执行器用这组凭据调用 `Auth.Login` 获取 token，同一账号再次登录会使旧会话失效。
2. 连接 `ws://主机:8081`，在 10 秒内发 `hello` 注册。设备出现后，管理员到「业务管理 → 绑定设备」勾选它并保存。子任务按自身业务的绑定派发。
3. 收到 `run` 就执行任务，过程中发 `log` 流式上报日志，结束时发 `status`
4. 需要派生下级任务时发 `spawn`；连接保活靠协议级 Ping/Pong（服务端 30 秒一探，75 秒无响应断开）

| 方向 | 消息 | 说明 |
|---|---|---|
| 设备→服务端 | `{"action":"hello","token":"...","name":"设备名"}` | 注册。专用执行器可自行附加 `types` 数组，按其实际支持的业务编码进一步筛选；省略或传空数组时可接收全部已绑定且符合条件的业务 |
| 设备→服务端 | `{"action":"log","taskId":1,"runCount":1,"lines":["行1","行2"]}` | 追加运行日志（单条上限 2000 字） |
| 设备→服务端 | `{"action":"status","taskId":1,"runCount":1,"status":"success","message":"..."}` | 结束回报，status 为 success/fail |
| 设备→服务端 | `{"action":"spawn","parentTaskId":1,"runCount":1,"name":"...","bizCode":"...","params":{...},"intervalSeconds":0}` | 仅认证设备可对当前分配给自己的执行中父任务申报下级任务（level=父+1，最多到 2级）；不设单父任务子任务数或全库任务总数的创建上限 |
| 服务端→设备 | `{"action":"welcome","deviceId":1,"name":"..."}` | 注册成功 |
| 服务端→设备 | `{"action":"run","taskId":1,"runCount":1,"name":"...","bizCode":"...","level":0,"parentTaskId":0,"timeoutSeconds":600,"params":{...}}` | 派单（超时不回报会被判失败） |
| 服务端→设备 | `{"action":"spawned","parentTaskId":1,"taskId":9,"message":""}` | spawn 回执（taskId=0 表示被拒，看 message） |
| 服务端→设备 | `{"action":"bye","reason":"..."}` | 被拒绝/被踢（token 无效、设备被停用等） |

调度规则：服务端每 3 秒一轮，把到期任务分给「支持该业务、云端已绑定且空闲」的在线设备（单设备串行）；
没有可用设备时任务排队等待。设备重启后重连即恢复，身份按设备名归一（首次自动注册）。
**设备名须全局唯一**：同名新连接接入会替换旧连接（半开连接因此自愈），旧连接执行中的任务会被判失败——
多台执行器请分别配置不同 name。
设备名会绑定首次注册的账号；其他账号使用同名设备会被拒绝。管理员在业务管理绑定设备即授权该设备账号执行对应业务的任务，无需再逐任务授权；任务编辑、删除等管理操作仍只允许提交人或管理员。

「设备管理」的「已绑定业务」列显示该设备在业务管理中绑定的业务，包含仍有绑定的停用业务。没有绑定时显示「未绑定」。登录后调用 `Device.List`，每台设备的 `boundBusinesses` 返回同一份绑定列表，数组元素含业务 `id`、`code`、`name`、`enabled`，未绑定时为 `[]`。原 `types` 字段继续提供执行器在 WebSocket 注册时声明的业务编码。

> 给执行器开发者的完整对接文档（逐消息字段表、保活与断线重连、调度规则、Python 最小示例、限制速查）：
> [docs/执行器对接文档.md](docs/执行器对接文档.md)

希望平台直接向 PC 程序或扩展派单，可从这里选择语言，按说明运行源码并验收成功和失败两种任务。[WebSocket 主动派单九种接入示例](docs/WebSocket主动派单接入指南.md)

已有 PC 爬虫、Linux 程序或 Chrome 扩展可按 HTTP 接入，示例涵盖首次登记、绑定业务、领取一次性任务和回报。[第三方执行器接入指南](docs/第三方执行器接入指南.md)

新版安卓的每5秒任务状态WS及进展续期机制见 [任务进度与续期](docs/任务进度与续期.md)。状态通道独立于HTTP领取/回报和原有WS派单，固定总超时仅用于没有接入进度通道的执行器。

### 示例执行器（backend/examples/SampleWorker.java）

纯 JDK 实现，演示完整接入与三级任务链（`demo_list` 抓完列表自动 spawn 3 个 `demo_detail` 1级任务）：

```bat
:: 在 backend 目录编译（run.bat 不编译 examples）
javac -encoding UTF-8 -cp out -d out examples\SampleWorker.java

:: 运行（先给执行器建专用账号，如 worker1）
java -cp out SampleWorker worker1 worker123
:: 可选参数：java -cp out SampleWorker <用户名> <密码> [设备名] [ws地址] [api地址]
:: params 里传 {"sleep":秒数} 可模拟慢任务（验证超时判失败）
```

参考接口（提交后即可在 /ui/ 任务管理看到全链路）：

```
# 建业务（admin）：demo_list / demo_detail，见「业务管理」页
# 提交跟任务（10 秒一轮）
?s=Task.Submit&name=列表采集&bizCode=demo_list&level=0&intervalSeconds=10&params={"url":"https://example.com/"}
# 在「业务管理 → 绑定设备」给 demo_list 和 demo_detail 分别绑定相应的设备。

# 编辑任务（不传的项不改；改间隔后未在执行中的任务从现在起按新间隔重排下次执行时间）
?s=Task.Update&id=1&name=列表采集-改名&intervalSeconds=3600&timeoutSeconds=300
```

> 接口层提示：`Task.*` / `Biz.List` / `Device.List` 需登录（框架内置规则）；
> `Task.ExecutorList/Task.SetExecutors` 仅 admin 组，用于按任务授权独立执行器账号；
> `Biz.Save/Biz.Del/Device.SetEnabled/Device.Del` 仅 admin 组；
> `Script.*` 同为登录可用，其中 Save/Enable/Rollback/Del 仅 admin 组。
> 通过 `/mcp` 接入的 AI 使用账号通讯Token调用 `task_create` 等显式工具提交或管理任务，权限继承该账号。

### 脚本仓库（云端下发脚本包，脚本热更新）

抓取脚本放云端、设备自动下载：/ui/ → 脚本管理创建脚本项目，默认入口 `app.py`
（暴露 `TaskClass`），页面逻辑放在 `pages/` 的独立 Python 文件中；旧 `main.py` 包继续兼容。
管理页可在草稿中编辑多个文件、导入或导出 ZIP，发布时把文件、入口和能力声明一起固化为
完整版本（一业务一包，保留最近 10 版可回滚）。草稿不下发设备；每次发布后设备下次领任务才拉取。
草稿编辑器为全屏工作区：左侧目录树管理文件和文件夹（新文件夹自动创建 `__init__.py`），
右侧代码编辑器提供 Python 高亮、项目文件与执行器 API 补全；`Ctrl+S` 保存草稿。
工作区最右侧提供可折叠的「内置命令文档」，可按名称、用途或分类搜索，展开查看参数、默认值、
返回值、能力要求和可复制示例；窄窗口通过顶部「内置命令」按钮打开抽屉。

同一份内置命令目录现在也通过 MCP 的 `script_commands_list` / `script_command_get` 提供，
供 AI 查询后编写脚本。可调用的 `crawler-script` 技能及安装、维护方式见
[脚本技能与命令查询](docs/脚本技能与命令查询.md)。
文档与补全、悬停说明、参数提示共用 `frontend/src/pages/admin/scriptCommands.js` 清单。
输入 `self.`、`self.ui.`、`self.tasks.` 等触发联想，`Ctrl+Space` 手动补全，
`Ctrl+Shift+Space` 查看函数参数；页面对象支持 `self.task` / `task`，初始化文件支持 `ctx`。
这是 SDK 清单与项目符号扫描，不是完整 Python 类型检查或任意变量类型推断。
修改执行器公开接口时同步更新清单；在 `frontend/` 运行 `npm.cmd run test:script-sdk`，
会用本机 Python 校对实际 SDK 方法、参数名 / 默认值及示例语法，并验证参数提示解析。
Python 文件默认打开「普通视图」，也可切换「Python 代码」。普通视图使用中文命令列表：
左侧按分类或搜索选择命令，右侧填写参数，点击「插入命令」插入当前行之后；先点击
循环、条件或异常处理内的「在此添加」行，可插入对应分支。支持修改、复制、删除及同层上下移动，
控制结构连同内部命令整体移动。命令说明与示例位于参数区，完整内置文档由顶部按钮展开。
参数可选文本、数字、布尔、空值或变量 / Python 表达式；文本无需引号。可选参数不勾选时省略，
结果可保存到变量供后续命令使用。「重复指定次数」生成 range 循环。
插入、更新或调整命令自动同步到所选函数体；保存、切文件或切换视图时会同步正在修改的已有行。
尚未插入的新命令参数需要先插入或取消，非法参数会阻止保存以免丢失修改。
编辑 Python 后旧列表暂停更新，使用「从 Python 读取」重新解析；不支持的语法会提示并保留源码。
普通 Python 的函数/方法调用、属性、下标、常用运算及按条件取值也会拆成可编辑参数，
例如字典 `get`、列表 `append`、字符串 `join`；嵌套调用可逐层展开。通用调用保留参数原顺序、
关键字及 `*args` / `**kwargs`，不猜测别名对象的 SDK 类型。单行函数说明单独显示为「函数说明」。
仍需保留原文的表达式会说明原因；旧命令草稿可点击「重新识别」升级，未应用或过期草稿不会自动覆盖。
不转换 with、嵌套函数、循环 else、多个 except、await/yield、多行表达式或制表符缩进等，
这些结构继续在代码视图编辑；不承诺任意 Python 的无损双向转换。
编辑辅助数据继续保存在 `_visual/<源文件路径>.json`，兼容之前已保存的图形草稿；随源码一起保存、
导入/导出 ZIP、重命名或删除，执行器仍只运行 Python。旧草稿尚未应用时先点击「应用到 Python」，
源码基线已变化则重新读取；异常数据可在「更多 → 保留代码并清除草稿」恢复。发布按钮继续拦截
未应用或损坏的辅助草稿。普通视图使用前端 Python 解析器，不再依赖 Blockly、积木画布或媒体。
在 frontend/ 运行 `npm.cmd run test:visual` 和 `npm.cmd run test:commands`，验证 Python 转换、
AST / 执行语义、旧数据兼容、命令编辑操作及覆盖保护。
脚本包可在根目录放可选的 `init.py`，配置目标 APP、精确 URL 规则及启动初始化；`app.py`
仍按任务执行。安卓执行器首次联网启动使用 `Task.DeviceSync` 注册/保活并获取云端绑定业务的编码和可执行任务，
再用 `Script.Pull` 拉取已发布包并初始化，之后重启优先恢复本地缓存。每次轮询同步绑定，包版本每60秒检查。
`Task.DeviceSync` 保留 `taskIds`、`bizCodes` 和原游标，额外返回可选的 `taskHints`（本页可执行候选的
`taskId/bizCode/targetApp`）及 `bizTargets`（全部已启用且绑定业务的 `bizCode/targetApp`）。提示复用既有批量查询，
不逐任务读取运行配置，不含任务参数或限流数值；目标来自 `crawler_collection_policy.target_app`，未配置时为空字符串。
安卓可用这些提示跳过冷却目标的后续候选检查，其他目标继续发现；全部已知目标都冷却时仍以最多15秒间隔刷新发现，
独立 `Task.DeviceHeartbeat` 保活照常。提示只是减少无效查询，不是认领凭据；实际领取前仍用 `Task.RuntimeConfig`
与 `Task.Pull` 核对当前策略、绑定和任务状态。旧客户端可忽略新字段，新客户端遇到旧服务或缺失提示则回退原检查。
初始化无需认领任务；监听缓存按服务器、账号和设备隔离。解绑/停用业务后撤销监听，网络暂故保留已知缓存。
业务管理通过 `Biz.Devices`/`Biz.SetDevices(id,deviceIds)` 设置多对多设备绑定，空 JSON 数组解除全部绑定。
业务管理每行的「重置任务」只重开该业务的跟任务（level=0），先展示数量再确认；成功、失败、待执行和暂停任务均可重新启用并立即入队，运行中的任务跳过。任务管理每行的「重置任务」只重开所选任务，沿用 `Task.Run`。两种操作都保留参数、执行次数、日志、子任务及永久去重记录，并给原任务下一轮刷新许可，避免重开后直接复用旧采集结果。
管理员接口 `Biz.ResetTasks(id,preview)` 默认 `preview=1` 只预览，`preview=0` 才执行，建议通过 POST 表单提交；返回 total/resettable/running/resetCount。批量操作在同一事务内完成，失败整体回滚；停用的业务仍须先启用才能领取重置后的任务。
设备无需填写任务编号，未绑定时在线等待。绑定同时约束 HTTP Pull 与 WS 调度，并动态授予设备账号对应业务的执行权限；无需逐任务授权，不修改旧授权表。
子任务按自身业务绑定分配，解绑允许已认领的一轮完成，不会强制重跑已完成任务。新绑定表初始为空，不自动沿用手机旧订阅。
回归：`python -X utf8 backend/tests/business_devices.py` 使用影子 Db + 内存 SQLite，不连接真实 MySQL 或手机。

业务编辑的「从手机选择 APP」读取设备上报的应用名称和包名，选中后填入 targetApp，仍需保存业务才生效。
`Device.ReportApps(device,apps)` 仅允许登录账号上报自己已注册且启用的设备，最多1000项/256KiB；
`Device.Apps(deviceId)` 仅管理员可读取，返回 apps 和 updatedAt/online/enabled。新表 crawler_device_app_catalog
仅存可启动应用名称/包名快照与时间，删除设备时级联清理，不包含应用内部数据。未同步与成功扫描空列表分别表示，
离线列表明确展示历史同步时间；手机约60秒同步一次，页面刷新读取最新快照。回归：`python -X utf8 backend/tests/device_apps.py`。
草稿不下发；旧包不含 `init.py` 仍可执行原任务入口，但不会自动生成 URL 监听规则。
脚本包可声明 `capabilities`（accessibility=无障碍 / hook=OkHttp HOOK），执行器按声明启用能力服务。
URL 规则来自已发布脚本包，HOOK 模块不再内置某个业务的接口；接收端已启动与目标 APP
已注入且确认规则是不同状态，启动日志与 APP 分别显示，真实采集仍以镜像及解析结果为准。
详见 [docs/执行器对接文档.md §11](docs/执行器对接文档.md)，示例包在 `examples/scripts/`，
安卓执行器 APP（内嵌 Python + 拉模式 + 脚本热更新 + 能力桥）在 `client-android/`。

初始化接口的离线权限回归：在仓库根运行 `python -X utf8 backend/tests/task_bootstrap.py`。
测试使用生产接口/权限引擎与只读内存数据库夹具，验证授权、停用分支、遍历深度和参数边界；
需要 PATH 中的 JDK 17，不连接 MySQL，不能替代真实 HTTP、数据库或设备联调。

## 数据库（MySQL，零依赖直连）

后端内置**纯 JDK 实现的 MySQL 客户端**（`framework/MySql.java`，实现 MySQL 41 号协议子集：
mysql_native_password / caching_sha2_password 认证、COM_STMT 预处理与参数绑定、utf8mb4、
断线自动重连），依旧零依赖——不需要任何驱动 jar，连接配置见 `data/db.json`（当前库：MySQL 5.7.44）。

### 业务接口里用数据库（framework.Db 门面）

```java
import framework.Db;

// 查询（? 占位 + 参数绑定，防注入，等价 JDBC PreparedStatement）
List<Map<String, Object>> rows = Db.query(
        "SELECT id, name FROM task WHERE status = ? ORDER BY id DESC LIMIT ?", "done", 50);

// 写入：返回 {affectedRows, insertId}
Map<String, Object> r = Db.execute("INSERT INTO task (name) VALUES (?)", "t1");
long newId = (Long) r.get("insertId");

// 单值：COUNT / SUM 等
Object cnt = Db.cell("SELECT COUNT(*) FROM task");

// 连接检测（业务一般用不到）
Map<String, Object> ping = Db.ping();   // {ok, serverVersion, latencyMs, host, ...}
```

要点：

- **所有语句都走服务端预处理（参数绑定）**：外部值一律用 `?` 占位传参，绝不拼进 SQL 文本
- 类型映射：整数 → Long（无符号超界 → BigInteger）、浮点 → Double、DECIMAL/日期时间 → 字符串（保精度）
- 单连接串行复用 + 空闲探活 + 出错自动重连重试，业务无需关心连接生命周期

### 连接配置（backend/data/db.json）

```json
{
  "host": "127.0.0.1",
  "port": 3306,
  "user": "your_user",
  "password": "your_password",
  "database": "your_database",
  "timeoutSeconds": 120
}
```

- **含密码，已 gitignore 勿提交**；模板见 `data/db.example.json`
- 改完配置不重启：admin 调用 `Database.Reload` 热生效

### 管理接口（Database.*，仅 admin 组）

登录后携带 token 可用（/docs 在线调试同享）：

- `Database.Ping`：连接检测（版本、耗时、连接信息）
- `Database.Tables`：表清单（近似行数、体积 KB、表注释）
- `Database.Query`：SQL 控制台——`sql`（必填，`?` 占位）+ `params`（逗号分隔绑定值）+ `limit`（默认 200 行截断）
- `Database.Reload`：修改 db.json 后热重载

> 另可在 MCP 客户端配置 `mysql` 服务器（uvx mysql-mcp-server，见根目录 `zcode.json`，
> 内含密码已 gitignore）让 AI 直接管理数据库。
> 权限数据也在库里：`auth_user` / `auth_group` / `auth_group_apis` / `auth_setting`；
> 爬虫任务模块的四张业务表：`crawler_device` / `crawler_business` / `crawler_task` / `crawler_task_log`。

## 前端数据平台（frontend/，React + Vite + MUI）

`frontend/` 是数据平台前端（React 19 + Vite + MUI v9 + React Router），**admin/user 双路由结构**，
登录对接本系统 token 体系，登录后按权限组自动分流：

- **`#/admin/*` 管理后台**（仅 admin 组，路由守卫拦截普通用户）：
  系统概览（统计卡直达）、任务管理（全部任务）、设备管理（执行器启停/删除）、业务管理（业务目录）、
  用户管理（增删/改组/重置密码）、权限组管理（接口勾选授权）
- **`#/user/*` 用户门户**（任何登录用户）：数据概览（统计 + 权限分布图表）、任务管理（提交跟任务/1级/2级任务、
  状态跟踪、运行日志、暂停/恢复/立即执行/删除；普通用户只见自己的任务）、数据展示
  （DataGrid：排序/筛选/分页/CSV 导出）；admin 组用户可从顶栏一键切回管理后台
- 普通用户调 `Admin.*` 等受限接口被后端拦 403，页面显示权限提示——前后端双重权限防护

```bash
cd frontend
npm install          # 首次
npm run dev          # 开发模式：http://localhost:5173（热更新，API 直连 8080）
npm run build        # 生产构建 → frontend/dist
```

- 构建后由后端托管，访问 **<http://localhost:8080/ui/>**（无需额外部署，run.bat 一个进程全搞定）
- 未构建时访问 /ui/ 会显示构建提示页
- 爬虫业务接口就绪后在 `frontend/src/pages/user/DataList.jsx` 的 `SOURCES` 数组里加一个数据源即可接入新表

## MCP 接入（账号通讯 Token）

每个账号使用一枚独立的 **MCP 通讯 Token**，通过 `Authorization: Bearer` 直接通讯，操作权限继承账号当前权限，无需额外选择权限范围。网页登录后进入侧栏“MCP 接入”生成或重新生成 Token；明文仅生成时显示一次。重新生成、撤销、改密或删除账号后旧 Token 失效，网页登录和安卓登录不受生成操作影响。

在支持 Streamable HTTP 和自定义请求头的 MCP 客户端中配置：

```json
{
  "mcpServers": {
    "crawler-api": {
      "url": "http://<服务器地址>:8080/mcp",
      "headers": {"Authorization": "Bearer <本账号MCP通讯Token>"}
    }
  }
}
```

工具使用稳定的业务名称，例如 `task_list`、`task_get`、`task_logs`、`script_draft_save`。目录显式注册，新增 HTTP API 不自动成为 AI 工具；数据库 SQL、会话凭据和执行器领任务/上报/上传接口不进入普通工具目录。任务参数和脚本文件支持原生对象/数组，返回结构化结果及输出 Schema。

支持 `2026-07-28` 的逐请求协议与 `server/discover`，同时适配 `2025-11-25`、`2025-06-18`、`2025-03-26` 的初始化与会话。受控请求始终携带账号 Bearer Token；原 `pi_login`/`pi_logout` 已移除。当前单 JSON 响应，GET 返回405，不宣告未实现的推流/订阅/Tasks扩展。具体客户端的版本支持以实测矩阵为准。

写请求要求幂等键；发布、删除、批量重置和配置变更先预览，再使用绑定参数及对象状态的短期确认句柄执行。持久收据在服务重启后继续防重复，结果不确定的请求不会自动重执行。任务入队不表示采集完成，暂停只停止后续调度。详见 [MCP接入与能力说明](docs/MCP接入与能力说明.md)，含接口、工具流程、Origin配置、HTTP示例和验证范围。

## 常见问题

- **端口被占用**（启动时提示"端口已被占用"）：双击 `stop.bat` 结束旧进程后重新运行 `run.bat`；或关闭旧的命令行窗口；或换端口启动 `java -cp out App 9090 9091`
- **改了代码不生效**：重启 `run.bat`（每次启动都会重新编译）
- **新增接口类不显示**：类必须继承 `framework.Api`、是 public 的、有无参构造，且放在 `api/` 目录
- **接口返回 NaN/Infinity**：JSON 标准不支持这两个值，框架会自动序列化为 `null`
- **调数据库报「数据库未配置」**：创建 `backend/data/db.json`（格式见 `data/db.example.json`），改完调 `Database.Reload` 或重启
- **启动提示「权限数据存于 MySQL，但加载失败」**：数据库不可用——检查 data/db.json 配置、网络与 MySQL 状态后重启（权限数据全在库里，服务不做静默降级）
- **执行器连不上 / 频繁掉线**：确认 8081 端口可达（防火墙/安全组）；hello 必须在连接后 10 秒内发出；token 失效会收到 bye（重新 Auth.Login 再连）；给执行器用专用账号避免登录互踢
- **控制台中文乱码**：不影响接口返回（接口永远是 UTF-8 JSON），只是显示问题

## 与 PhalApi（π框架）的对应关系

| PhalApi (PHP) | 本项目 (Java) |
|---|---|
| `?service=Class.Method` / `?s=` | `?s=类名.方法名`（一致） |
| `src/app/Api/` 目录 | `api/` 目录 |
| `getRules()` 数组规则 | `getRules()` + `ApiParam` 链式规则 |
| 注释 `@param/@return/@desc` | 注解 `@Title/@Desc/@ReturnNote` |
| `docs.php` 在线文档 | `/docs` 在线文档 |
| `{ret, data, msg}` | `{ret, data, msg}`（一致） |

定时/异步能力按「接口，从简单开始」的思路按需扩展：目前的任务调度（`TaskManager` + `WsServer`）
就是在此骨架上长出来的第一个业务模块，后续同类需求照此模式扩展。


### 2026-10-20 执行协议安全更新

HTTP Pull 与 WS run 均返回 `runCount`；Report/AddLog/Spawn 和 WS status/log/spawn 必须原样回传。缺少轮次或迟到旧轮次拒绝，不推断当前轮次。升级后端时须同步升级执行器。日志 HTTP 的 lines 字段最多8000字符，应按JSON编码后长度拆批。暂停仅停止后续调度，已分配轮次可继续上传与收尾。多来源详情可由任一已成功来源释放，HTTP/WS共用资源复用检查。

认证与修改口令使用 POST 表单，不把口令放URL；Admin.SessionKick 的目标参数为 `sessionToken`，认证token放Header。MCP请求限10MiB；执行器Task.UploadData继续走原HTTP上传，传输预算128MiB，业务JSON仍限UTF-8 20MiB。

安全回归（仓库根执行，均为临时目录/影子数据库/本机夹具，不接触真实MySQL或设备）：`python -B -X utf8 backend/tests/bug_regressions.py`、`python -B -X utf8 backend/tests/transport_regressions.py`；前端 `npm.cmd run test:task-safety`；安卓 `python -B -X utf8 client-android/app/tests/run_task_cloud.py`（从仓库根运行）。
# 设备调试中转

在线设备截图、层级 UI 树、MCP 页面交互和 App/视觉/HOOK 状态中转见 [设备调试中转说明](docs/设备调试中转.md)。需要同步更新主执行器 APK；控制连接独立于任务进度，不领取业务任务。
