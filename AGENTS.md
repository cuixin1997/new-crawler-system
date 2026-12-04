# AGENTS.md — 新版爬虫系统

仿 PhalApi（π框架）开发体验的**零依赖 Java 接口后端**：只用 JDK 自带 HttpServer，无 Maven/Gradle/第三方库——不要给项目引入构建工具或任何依赖。环境为 Windows + Temurin JDK 17。

## 项目记忆

- 接续本项目开发时先阅读根目录 [PROJECT_MEMORY.md](PROJECT_MEMORY.md)，其中记录已完成的决策、验证范围、当前限制与本地文件边界。
- 记忆中的设备、服务和任务状态均带历史时间；开展相关工作前核对当前状态。用户的新指令和当前源码优先于旧记录。
- 有需要长期保留的项目决策、已验证结果或限制变化时，更新项目记忆并随相关提交推送。只记录本项目内容，不写账号口令、密钥、会话令牌、原始抓包或其他项目的私人信息。
- 每次修改代码后，提交前检查本次变更涉及的 README、接口文档、接入指南和示例。凡是与新实现不一致的内容，随代码一并更新。

## 目录

- `backend/api/` — 业务接口类（**写接口只改这里**；Site.java 示例、Demo.java 模板、Auth.java 登录、Admin.java 权限管理、Database.java 数据库管理、Task/Biz/Device.java 爬虫任务三模块、Script.java 脚本仓库）
- `frontend/` — React+Vite+MUI 前端数据平台（`npm run build` 后由后端 `/ui/` 托管；数据表在 DataList.jsx 的 SOURCES 里加；任务管理页在 pages/user/Tasks.jsx，admin 门户的设备/业务/脚本管理在 pages/admin/）
- `backend/framework/` — 框架核心，一般不动（ApiServer 路由/校验/自动发现/鉴权拦截、Api 基类、ApiParam、ApiResult、Json 读写、AuthManager 权限引擎、TaskManager 任务引擎+WsServer 手写 WebSocket（8081，执行器接入）、ScriptManager 脚本仓库（脚本包三表+版本下发）、MySql+Db 零依赖 MySQL 客户端与门面、DocsPage 文档页、McpEndpoint MCP 端点、@Title/@Desc/@ReturnNote 注解；管理后台在前端 /ui/，AdminPage 已删）
- `backend/App.java` — 启动入口，`PORT = 8080` + `WS_PORT = 8081`（均可命令行传参覆盖：`java -cp out App 8080 8081`）
- `backend/examples/SampleWorker.java` — 示例执行器（WS 接入协议范例 + 联调工具，run.bat 不编译，单独 `javac -cp out -d out examples\SampleWorker.java`）
- `backend/examples/scripts/` — 云端脚本仓库的示例脚本包（demo_list/demo_detail，多文件 OOP，打包发布方式见目录内 README）
- `client-android/` — 自研安卓执行器 APP（Gradle 工程，`gradlew.bat assembleDebug` 出 app-debug.apk + xposed-debug.apk）：Chaquopy 内嵌 Python、拉模式领任务、脚本包热更新；能力服务=无障碍（UiBridge，`ctx.ui`）与 OkHttp HOOK（:xposed 伴生模块，`ctx.hook`），按脚本包 capabilities 声明启用。详见 client-android/README.md。**该目录用 Gradle（安卓生态必需），不适用后端零依赖约束**；构建机需 CPython 作 Chaquopy buildPython（大版本须与 chaquopy.version 一致）
- `backend/run.bat` / `stop.bat` — 编译+启动 / 结束占用端口的进程
- `backend/README.md` — 最完整的使用说明（含爬虫任务 WS 协议表与执行器接入指南），**扩展功能前先读**

## 构建与运行（Windows）

在 `backend/` 目录：

```bat
javac -encoding UTF-8 -d out App.java framework\*.java api\*.java   :: 编译
java -Dfile.encoding=UTF-8 -cp out App [端口]                        :: 运行
```

- 一键启动 `run.bat`；停止 `stop.bat`（结束占用 8080 的进程）
- 验证：<http://localhost:8080/docs>（自动生成的在线文档+调试）；`curl "http://localhost:8080/?s=Site.Index"`；前端管理后台 `/ui/`（默认 admin/admin123，旧 /admin 已删除并跳转 /ui/）；MCP 端点 `/mcp`
- **无热加载**：改完代码必须重启 `run.bat` 才生效

## 架构规则

- **新增接口**：在 `api/` 新建 public 类 `extends framework.Api`（必须有无参构造），`getRules()` 用 `ApiParam` 链式声明参数（框架自动校验，出错返回 `ret=400`），业务方法加 `@Title/@Desc/@ReturnNote` 注解。ApiServer 启动时扫描 `api/*.java` 自动发现接口类，**无需改框架**。
- **统一返回** `{ret, data, msg}`：200 成功 / 400 参数或业务错误 / 404 接口不存在 / 500 内部错误。业务主动报错：`throw new ApiException("...")`。
- **路由**：`?s=类名.方法名`（兼容 `?service=` 与 `/api/类名/方法名`，不传默认 `Site.Index`）。
- **数据库**：业务里用 `framework.Db` 静态门面——`Db.query(sql, params...)` / `Db.execute`（返回 affectedRows+insertId）/ `Db.cell`，**全部走预处理参数绑定（`?` 占位），禁止把外部值拼进 SQL 文本**。连接配置 `backend/data/db.json`（模板 db.example.json；改后调用 `Database.Reload` 或重启生效）。`Database.*` 管理接口框架内置仅 admin 组。**权限数据（用户/组/组接口授权）也全在 MySQL**：权限模型=权限组勾选接口（`类.方法`/`类.*`/`*`），未被任何组勾选默认公开，admin 组超管全权限（AuthManager 内置旁路）；启动自动建表（auth_user/auth_group/auth_group_apis/auth_setting 四表）/加载/变更后事务化全量写回，数据库不可用则启动失败（不静默降级）；旧 data/auth.json 首次启动自动迁移备份为 auth.json.bak；会话仍只存内存（重启下线）。
- **爬虫任务模块**（TaskManager + WsServer，表 crawler_device/crawler_business/crawler_task/crawler_task_log 启动自动建）：执行器=任意语言的爬虫程序，WS 长连接（8081）发 hello（带平台 token + 支持的业务编码）自动注册；调度循环 3 秒一轮把到期任务派给支持该业务的空闲设备；三级任务=跟任务(0，可间隔重复)→1级(1)→2级(2)，下级任务由执行器 spawn 消息申报或用户手动建（parent 级别须相邻）；系统只存状态+日志（每任务留 500 行），不存抓取数据；超时/断连自动判失败。`Task.*/Biz.List/Device.List` 内置需登录，`Biz.Save/Del`、`Device.SetEnabled/Del` 业务层校验仅 admin。**Db.run 是 synchronized 的**（单连接上语句收发绝不能交叉，曾因缺锁导致协议流错乱挂死，勿移除）。

## 约定与坑

- `.bat` 文件必须 CRLF 换行（`.gitattributes` 已强制 `*.bat eol=crlf`）；新建/改写 bat 后要确认换行是 CRLF，否则 cmd 解析失败，需端到端实测。
- Java 源码一律 UTF-8，编译必须带 `-encoding UTF-8`。
- Java 文本块内嵌 JS（如 DocsPage）时避免反斜杠转义（`\'` 会破坏内嵌 JS 语法），改用事件委托等写法。
- `NaN`/`Infinity` 由框架 Json 序列化为 `null`（JSON 标准不支持这两个值）。
- 控制台中文乱码只是显示问题，接口返回永远是 UTF-8 JSON。
- 端口 8080 被占：先 `stop.bat`，或换端口启动。
- `out/`、`.mimosa/`、`.zcode/` 是本地/工具产物，已 gitignore，勿提交。
- `backend/data/db.json`（数据库密码）已 gitignore，勿提交；模板 `data/db.example.json` 入库。根目录 `zcode.json` 属于本机敏感 MCP 配置，按约定不应提交；2026-10-19 核查发现其实际已被 Git 跟踪且没有忽略规则，尚待单独处理，勿新增或扩散其内容。
- MySQL 客户端（framework/MySql.java）只用预处理语句（COM_STMT）；SHA-1 仅为 mysql_native_password 与 WebSocket 握手协议要求（均带 mimosa-ignore 注释），勿另作他用。
- Git Bash 里 curl 直接传中文会按 GBK 发出导致乱码/匹配失败（曾踩：业务名入库乱码）——命令行测试带中文参数时改用 `out/t.mjs`（node 读 UTF-8 参数文件）等方式。
- 浏览器自动化实测本项目 /ui/ 时：locator 的 click 常超时（fill 正常），按钮改用 `playwright.evaluate` 里 `el.click()` 触发；路由是 HashRouter，直接 `location.hash = '#/...'` 跳转。

## Git

任何代码更新完成后都要 `git commit` 并 `push` 到远程（用户要求，勿漏）。
