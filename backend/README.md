# backend · π 风格接口服务

一个模仿 [PhalApi（π框架）](https://github.com/phalapi/phalapi) 开发体验的 **Java 极简接口后端**：
零依赖（只用 JDK 自带 HttpServer，不需要 Maven/第三方库）、`?s=类名.方法名` 路由、
`getRules()` 声明参数自动校验、**在线接口文档自动生成 + 在线调试**。

## 环境要求

- JDK 17 或更高（本机已安装 Temurin 17 即可，无需 Maven）

## 启动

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
- 权限管理页（登录/用户/权限组/接口授权）：<http://localhost:8080/admin>（默认账号 admin / admin123）
- 前端数据平台（React + MUI）：<http://localhost:8080/ui/>（需先构建前端，见下文）
- 文档页每个接口都有**调用代码一键复制**：fetch / axios / curl / Python / Markdown 文档五种格式，复制给前端或同事直接用
- 换端口：改 `App.java` 里的 `PORT`，或命令行 `java -cp out App 9090`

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
│   ├── AuthManager.java  登录与权限引擎（用户/权限组/API分组/规则/会话，持久化到 MySQL auth_* 表）
│   ├── AdminPage.java    /admin 可视化权限管理页
│   ├── McpEndpoint.java  /mcp 端点（MCP Streamable HTTP：接口动态映射为 AI 可调用的 tools）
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
│   └── Admin.java       权限管理（用户/权限组/API分组/规则/会话，仅 admin 组）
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

多维度权限模型，打开 **<http://localhost:8080/admin>** 可视化管理页即可配置（推荐），
也可通过 `Auth.*` / `Admin.*` 接口用 curl 操作。首次启动自动创建内置管理员 **admin / admin123**（请尽快改密）。

### 权限模型（每个接口的生效权限按优先级判定）

1. **接口级规则**（最精确，优先级最高）：如 `Demo.echo` → 仅「爬虫组」可访问 —— 对应"接口1只能权限组1"
2. **API 分组级规则**（批量）：把一批接口归为 API 分组（成员支持 `类.方法` 精确与 `类.*` 通配），
   按分组整体授权；一个接口命中多个分组时授权取并集（更宽松的生效）
3. **默认公开**：没配置任何规则的接口任何人可访问（兼容既有行为）

每个规则的访问级别三选一：`public` 公开 / `login` 需登录（任意账号） / `groups` 需登录且属于指定权限组。
一个用户只属一个权限组；**admin 组为超级管理员**，永远拥有全部权限，`Admin.*` 管理接口仅 admin 组可用。

### 快速上手（curl）

```bash
B=http://localhost:8080

# 1. 登录拿 token（同一账号重复登录会踢掉旧 token，单点在线）
TK=$(curl -s "$B/?s=Auth.Login&username=admin&password=admin123" | grep -o '"token":"[^"]*' | cut -d'"' -f4)

# 2. 携带 token 调用受控接口（三种方式任选）
curl "$B/?s=Admin.Overview&token=$TK"                # 参数
curl -H "token: $TK" "$B/?s=Admin.UserList"          # Header token
curl -H "Authorization: Bearer $TK" "$B/?s=Admin.UserList"

# 3. 完整配置流：建组 → 建用户 → 限某接口仅该组
curl "$B/?s=Admin.GroupAdd&name=爬虫组&desc=爬虫业务&token=$TK"
curl "$B/?s=Admin.UserAdd&username=u1&password=123456&group=爬虫组&token=$TK"
curl "$B/?s=Admin.RuleSetService&service=Demo.echo&access=groups&allowGroups=爬虫组&token=$TK"
# 此时：无 token 访问 Demo.echo → ret=401；u1 → 200；其他组用户 → 403；admin → 200

# 4. API 分组批量授权（组内接口一次配置）
curl "$B/?s=Admin.ApiGroupAdd&name=爬虫接口&apis=Crawler.*&token=$TK"
curl "$B/?s=Admin.RuleSetApiGroup&apiGroup=爬虫接口&access=login&token=$TK"   # 整组需登录

# 5. 撤销规则（恢复默认公开）
curl "$B/?s=Admin.RuleDelService&service=Demo.echo&token=$TK"
curl "$B/?s=Admin.RuleDelApiGroup&apiGroup=爬虫接口&token=$TK"
```

> Windows 下 curl 传中文参数建议用 `curl -G "$B/" --data-urlencode "name=爬虫组" ...` 避免编码问题；
> 浏览器 /admin 页面操作不受影响。

### 登录状态说明

- **权限数据（用户/组/规则/配置项）全部存于 MySQL 的 auth_\* 六张表**，启动时自动建表并加载；
  旧 data/auth.json 首次启动自动迁移并备份为 auth.json.bak；**数据库不可用时服务启动失败**（绝不静默降级成默认账号）
- token 有效期默认 7 天（`Admin.TokenExpireSet&hours=N` 可调），**服务重启后全部失效需重新登录**（会话按设计只存内存）
- **防在线爆破：同一账号连续 5 次密码错误临时锁定 10 分钟**（锁定期间正确密码也拒绝；管理员重置密码可立即解除；MCP 的 pi_login 同样受限）
- 改用户权限组、删用户、重置密码均**立即生效**（无需重新登录）
- 在线会话可在 /admin「在线会话」页查看/踢出
- 密码为 SHA-256 加盐哈希后存储于 MySQL 的 auth_user 表
- 忘记 admin 密码：数据库执行 `DELETE FROM auth_user WHERE username='admin'` 后重启，即自动重建 admin/admin123
- 业务接口内取当前登录用户：`getUsername()`（需登录的接口中恒非空）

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
> 权限数据也在库里：`auth_user` / `auth_group` / `auth_api_group(_apis)` / `auth_rule` / `auth_setting`。

## 前端数据平台（frontend/，React + Vite + MUI）

`frontend/` 是数据平台前端（React 19 + Vite + MUI v9 + React Router），**admin/user 双路由结构**，
登录对接本系统 token 体系，登录后按权限组自动分流：

- **`#/admin/*` 管理后台**（仅 admin 组，路由守卫拦截普通用户）：
  系统概览（统计卡直达）、用户管理（增删/改组/重置密码）、权限组管理、API 分组（含批量授权）、
  接口授权（接口级精确规则，优先级最高）
- **`#/user/*` 用户门户**（任何登录用户）：数据概览（统计 + 权限分布图表）、数据展示
  （DataGrid：排序/筛选/分页/CSV 导出）；admin 组用户可从顶栏一键切回管理后台
- 普通用户调 `Admin.*` 接口被后端拦 403，页面显示权限提示——前后端双重权限防护

```bash
cd frontend
npm install          # 首次
npm run dev          # 开发模式：http://localhost:5173（热更新，API 直连 8080）
npm run build        # 生产构建 → frontend/dist
```

- 构建后由后端托管，访问 **<http://localhost:8080/ui/>**（无需额外部署，run.bat 一个进程全搞定）
- 未构建时访问 /ui/ 会显示构建提示页
- 爬虫业务接口就绪后在 `frontend/src/pages/user/DataList.jsx` 的 `SOURCES` 数组里加一个数据源即可接入新表

## MCP 接入（让 AI 直接调用全部接口）

服务内置 **MCP 端点**（Model Context Protocol，Streamable HTTP 传输）：把 `/apis` 里的全部接口
**动态映射为 MCP tools**，其他同事在自己电脑的 MCP 客户端（ZCode / Claude Code / Cursor 等）里
配置一个 URL，就能让 AI 直接调用本系统接口进行开发调试——**新增接口重启后自动出现，无需改任何配置**。

### 同事接入（一次配置）

在 MCP 客户端配置（以 ZCode / Claude Code 的 `mcpServers` 为例，把 IP 换成服务器实际地址）：

```json
{
  "mcpServers": {
    "crawler-api": {
      "url": "http://172.16.26.50:8080/mcp"
    }
  }
}
```

配置后对 AI 说「用 crawler-api 调一下 Demo.echo」即可。AI 会先拿到全部工具清单（含参数说明与
JSON Schema），直接生成参数调用，无需查文档。

### 登录态怎么处理

- 每个工具的描述里都标注了权限要求（公开 / 需登录 / 需某权限组），AI 能看到
- 受控接口：让 AI 先调内置工具 `pi_login`（参数 username/password），登录态**自动绑定到 MCP 会话**，
  本会话后续调用全部自动携带 token；token 过期或服务重启后 AI 会收到 401 提示，重新 `pi_login` 即可
- 客户端重连（重新 initialize）时登录态自动继承，不用重复登录
- 内置工具共 2 个：`pi_login` / `pi_logout`；系统接口按 `类名_方法名` 命名（如 `Demo_echo`、`Admin_userAdd`）

### 协议与安全说明

- 端点：`POST /mcp`（JSON-RPC 2.0，支持 initialize / notifications/initialized / ping / tools/list / tools/call），
  `DELETE /mcp` 结束会话，`GET` 返回 405（不提供 SSE 推流）——兼容主流 MCP 客户端的 Streamable HTTP 模式
- MCP 会话登录态仅存服务器内存，重启即清空
- 权限拦截与 HTTP 调用完全一致：AI 未登录调受控接口得到 401、权限组不符得到 403，
  账号该有的权限它才有（给同事的账号按需分权即可）

## 常见问题

- **端口被占用**（启动时提示"端口 8080 已被占用"）：双击 `stop.bat` 结束旧进程后重新运行 `run.bat`；或关闭旧的命令行窗口；或换端口启动
- **改了代码不生效**：重启 `run.bat`（每次启动都会重新编译）
- **新增接口类不显示**：类必须继承 `framework.Api`、是 public 的、有无参构造，且放在 `api/` 目录
- **接口返回 NaN/Infinity**：JSON 标准不支持这两个值，框架会自动序列化为 `null`
- **调数据库报「数据库未配置」**：创建 `backend/data/db.json`（格式见 `data/db.example.json`），改完调 `Database.Reload` 或重启
- **启动提示「权限数据存于 MySQL，但加载失败」**：数据库不可用——检查 data/db.json 配置、网络与 MySQL 状态后重启（权限数据全在库里，服务不做静默降级）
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

后续要接定时任务时再按需扩展，保持「接口，从简单开始」。
