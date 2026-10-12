# AGENTS.md — 新版爬虫系统

仿 PhalApi（π框架）开发体验的**零依赖 Java 接口后端**：只用 JDK 自带 HttpServer，无 Maven/Gradle/第三方库——不要给项目引入构建工具或任何依赖。环境为 Windows + Temurin JDK 17。

## 目录

- `backend/api/` — 业务接口类（**写接口只改这里**；Site.java 示例、Demo.java 模板、Auth.java 登录、Admin.java 权限管理）
- `frontend/` — React+Vite+MUI 前端数据平台（`npm run build` 后由后端 `/ui/` 托管；数据表在 DataList.jsx 的 SOURCES 里加）
- `backend/framework/` — 框架核心，一般不动（ApiServer 路由/校验/自动发现/鉴权拦截、Api 基类、ApiParam、ApiResult、Json 读写、AuthManager 权限引擎、DocsPage 文档页、AdminPage 管理页、McpEndpoint MCP 端点、@Title/@Desc/@ReturnNote 注解）
- `backend/App.java` — 启动入口，`PORT = 8080`（可命令行传参覆盖）
- `backend/run.bat` / `stop.bat` — 编译+启动 / 结束占用端口的进程
- `backend/README.md` — 最完整的使用说明，**扩展功能前先读**

## 构建与运行（Windows）

在 `backend/` 目录：

```bat
javac -encoding UTF-8 -d out App.java framework\*.java api\*.java   :: 编译
java -Dfile.encoding=UTF-8 -cp out App [端口]                        :: 运行
```

- 一键启动 `run.bat`；停止 `stop.bat`（结束占用 8080 的进程）
- 验证：<http://localhost:8080/docs>（自动生成的在线文档+调试）；`curl "http://localhost:8080/?s=Site.Index"`；权限管理页 `/admin`（默认 admin/admin123）；MCP 端点 `/mcp`
- **无热加载**：改完代码必须重启 `run.bat` 才生效

## 架构规则

- **新增接口**：在 `api/` 新建 public 类 `extends framework.Api`（必须有无参构造），`getRules()` 用 `ApiParam` 链式声明参数（框架自动校验，出错返回 `ret=400`），业务方法加 `@Title/@Desc/@ReturnNote` 注解。ApiServer 启动时扫描 `api/*.java` 自动发现接口类，**无需改框架**。
- **统一返回** `{ret, data, msg}`：200 成功 / 400 参数或业务错误 / 404 接口不存在 / 500 内部错误。业务主动报错：`throw new ApiException("...")`。
- **路由**：`?s=类名.方法名`（兼容 `?service=` 与 `/api/类名/方法名`，不传默认 `Site.Index`）。

## 约定与坑

- `.bat` 文件必须 CRLF 换行（`.gitattributes` 已强制 `*.bat eol=crlf`）；新建/改写 bat 后要确认换行是 CRLF，否则 cmd 解析失败，需端到端实测。
- Java 源码一律 UTF-8，编译必须带 `-encoding UTF-8`。
- Java 文本块内嵌 JS（如 DocsPage）时避免反斜杠转义（`\'` 会破坏内嵌 JS 语法），改用事件委托等写法。
- `NaN`/`Infinity` 由框架 Json 序列化为 `null`（JSON 标准不支持这两个值）。
- 控制台中文乱码只是显示问题，接口返回永远是 UTF-8 JSON。
- 端口 8080 被占：先 `stop.bat`，或换端口启动。
- `out/`、`.mimosa/`、`.zcode/` 是本地/工具产物，已 gitignore，勿提交。

## Git

任何代码更新完成后都要 `git commit` 并 `push` 到远程（用户要求，勿漏）。
