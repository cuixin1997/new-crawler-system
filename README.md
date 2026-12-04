# 新版爬虫系统

集业务配置、设备管理、分层任务、云端 Python 脚本、移动端采集和数据交付于一体的采集平台。后端提供仿 PhalApi（π框架）的 Java 接口开发方式，Web 管理台负责配置与调试，Android 执行器下载并运行已发布的脚本包。

**后端仅依赖 JDK 17**，不使用 Maven、Gradle、Spring 或第三方 Java 运行库；前端使用 npm，Android 工程使用 Gradle，各自维护依赖。

本文按 2026-10-22 的已提交源码与配置整理。版本描述代表仓库基线；设备在线状态、已部署版本与真实采集结果需另行核对。开发约定见 [AGENTS.md](AGENTS.md)，历史决策和验证范围见 [PROJECT_MEMORY.md](PROJECT_MEMORY.md)。

## 系统组成

```mermaid
flowchart LR
    Web[Web 管理台] -->|HTTP API| Server[Java 后端]
    AI[AI / MCP 客户端] -->|MCP over HTTP| Server
    Server -->|状态、权限、脚本、去重与投递元数据| DB[(MySQL)]
    Phone[Android 执行器] -->|发现业务、领取任务、拉取脚本、日志与上传| Server
    Phone <-->|进度与远程调试 WebSocket| Server
    Worker[其他语言执行器] <-->|WebSocket 派单与回报| Server
    Phone --> Python[Chaquopy / Python 业务脚本]
    Python --> UI[无障碍 / 应用操作 / 本地视觉]
    Hook[HOOK 伴生模块] -->|手机本地回环通道| Phone
    Target[目标 App 的 OkHttp 请求与响应] --> Hook
    Server -->|AMQP 发布与确认| MQ[(RabbitMQ)]
    MQ --> Consumer[下游消费者]
```

- **管理与任务**：用户和权限组、业务与设备绑定、最多三级任务（0 → 1 → 2）、周期执行、执行授权、分页查询、任务日志与进度。
- **脚本仓库**：多文件项目、草稿、发布与历史版本、回滚、ZIP 导入导出、设备端脚本热更新。
- **脚本工作区**：Monaco Python 编辑器、命令列表编辑、SDK 文档与联想、从在线设备获取控件。
- **安卓能力**：应用控制、无障碍触屏与选择器、OkHttp 镜像、本地 OCR 和模板匹配、请求计量与账号额度、前台服务及可选 ROOT 恢复。
- **设备调试**：网页和 MCP 获取截图、UI 树及识别结果，取得调试租约后执行交互。
- **数据交付**：按资源去重、记录来源、向 RabbitMQ 投递并等待确认；可选钉钉通知。

## 技术栈

前端具体版本取自 [package-lock.json](frontend/package-lock.json)，Android 版本取自其构建脚本和版本目录；它们不代表本机当前安装版本。

| 层次 | 技术与仓库版本 | 主要用途 |
| --- | --- | --- |
| 后端语言与服务 | Java / JDK 17，JDK `HttpServer` | API、参数校验、鉴权、静态页面托管、在线文档 |
| 后端协议实现 | 自研 JSON、MySQL 协议客户端、WebSocket、AMQP 0-9-1 发布端 | 无第三方 Java 运行依赖；数据库不使用 JDBC 驱动 |
| 数据库 | MySQL，客户端实现声明支持 5.7+ | 账号权限、任务与日志、设备绑定、脚本及采集元数据 |
| Web UI | JavaScript / JSX，React / React DOM **19.3.0** | 用户门户与管理门户 |
| UI 组件 | MUI Material / Icons **9.5.0**，MUI X Data Grid / Charts **9.15.0**，Emotion **11.14.x** | 表单、表格、图表与主题 |
| 前端路由 | React Router DOM **7.18.4**，`HashRouter` | `/admin/*`、`/user/*` 页面导航 |
| 前端构建 | Vite **8.3.4**，React 插件 **6.1.2** | 开发服务与静态资源构建 |
| 脚本编辑 | Monaco **0.57.0**，React 包装器 **4.7.0**，`@lezer/python` **1.1.19** | Python 代码、语法解析、命令列表、补全与参数提示 |
| 前端其他依赖 | `qrcode.react` **4.2.0** | 二维码展示 |
| Android 构建 | Gradle Wrapper **8.10.2**（已提交基线），AGP **8.7.3**，Kotlin **2.0.21**，JVM 17 | Gradle Kotlin DSL 多模块工程 |
| Android UI | Jetpack Compose BOM **2024.12.01**，Material 3，Activity Compose **1.9.3**，Core KTX **1.15.0** | 执行器界面 |
| Python 运行时 | Chaquopy **17.1.0**，CPython **3.12**，`requests`（未固定版本） | APK 内运行云端业务脚本 |
| 本地视觉 | ML Kit 中文文字识别 **16.0.1**，Java 自实现模板匹配 | 离线 OCR、区域识图 |
| HOOK 模块 | libxposed API **102.0.0**（编译期依赖） | 注入目标 App，反射挂接其自带的 OkHttp |
| 网络联调夹具 | OkHttp **4.12.0** | 仅 `hook-fixture` 测试 App 使用 |
| 消息交付 | RabbitMQ，固定路由或按 App / 接口生成交换机与队列 | 采集正文投递、发布确认、消费者幂等处理 |
| AI 接入与 SDK | MCP Streamable HTTP / JSON-RPC，共享 JSON 命令目录，Python 标准库生成器 | 任务与脚本操作、设备调试、内置命令发现 |
| 测试工具 | Node 内置 `node:test`、Python `unittest`、独立 JVM / 回环协议夹具 | 分模块回归，不依赖统一后端构建工具 |

Android 主 App 的云端 HTTP 使用 `HttpURLConnection`，WebSocket 使用自实现 Socket / SSLSocket 客户端；主 App 没有引入 OkHttp 网络依赖。HOOK 负责观察目标 App 的 OkHttp，不覆盖所有网络库。

## 仓库导航

```text
.
├── backend/
│   ├── App.java                 后端启动入口
│   ├── api/                     HTTP 业务接口、采集与 MQ 交付
│   ├── framework/               API、鉴权、任务、脚本、MCP、协议实现
│   ├── data/db.example.json     数据库配置模板
│   ├── docs/                    协议与功能说明
│   ├── examples/SampleWorker.java  其他执行器接入示例
│   ├── examples/scripts/        推荐项目 demo_app、业务示例 xhs_sofa
│   ├── tests/                   后端隔离回归与协议夹具
│   ├── run.bat                  编译并前台启动
│   └── start-background.ps1     启动已编译产物并等待就绪
├── frontend/                    React 管理台、脚本与设备调试工作区
├── client-android/
│   ├── app/                     主执行器、Python 运行库及能力桥
│   ├── xposed/                  HOOK 伴生 APK
│   └── hook-fixture/            OkHttp 联调测试 APK
├── shared/script-sdk.json       前端、MCP、技能共用的内置命令目录
├── tools/generate_script_sdk.py SDK 生成与一致性检查
├── skills/crawler-script/       本项目的 AI 脚本开发技能
├── examples/scripts/            旧 main.py / task.py 结构示例
├── deploy/rabbitmq/             RabbitMQ Docker 编排参考
├── docs/                        采集配置与调度需求说明
├── AGENTS.md                    开发规则
└── PROJECT_MEMORY.md            项目决策、历史验证及限制
```

## 本地启动（Windows / PowerShell）

### 1. 准备环境与数据库

| 范围 | 要求 |
| --- | --- |
| 后端 | JDK 17；可访问的 MySQL 实例与已建数据库，数据库账号具备初始化及升级所需的建表、索引迁移、旧表清理与读写权限 |
| 前端 | Node.js 满足 `^20.19.0 \|\| >=22.12.0`，以及 npm；此要求来自锁文件中的 Vite 及插件 |
| Android 构建 | JDK 17、Android SDK 35、CPython 3.12；Gradle 依赖首次下载需联网 |
| 采集上传 | 配置 RabbitMQ；普通任务管理和不上传数据的脚本无需启用它 |

首次配置时，在仓库根目录复制模板，再编辑新文件中的数据库连接信息；已有配置时直接检查原文件：

```powershell
Copy-Item .\backend\data\db.example.json .\backend\data\db.json
```

后端启动会初始化相关表。权限和业务数据依赖 MySQL，数据库不可用时服务不会降级为文件存储。

### 2. 构建 Web 管理台

在 `frontend/` 执行：

```powershell
npm.cmd ci
npm.cmd run build
```

输出为 `frontend/dist/`。生产环境由 Java 后端在 `/ui/` 托管，无需单独运行 Node 服务。

开发前端时可运行 `npm.cmd run dev`，访问 `http://localhost:5173/ui/`。当前配置没有 Vite 代理：开发模式的 API 直接请求 `http://localhost:8080`，生产模式同源请求；修改后端地址时同步检查 [api.js](frontend/src/api.js)。

### 3. 编译并启动后端

在 `backend/` 执行：

```powershell
.\run.bat
```

也可以分别编译和运行，第二个启动参数为 WebSocket 端口：

```powershell
javac -encoding UTF-8 -d out App.java framework\*.java api\*.java
java -Dfile.encoding=UTF-8 -cp out App 8080 8081
```

需要独立后台运行已编译产物时，在同一目录执行：

```powershell
powershell -NoProfile -File .\start-background.ps1
```

后台启动器检查双端口与 HTTP 就绪，日志写到 `backend/out/background-service/`。Java 无热加载，源码变更后必须重新编译并重启。后端依赖相对目录，应从 `backend/` 启动；当前架构按单后端实例部署。

### 4. 访问入口

| 入口 | 默认地址 / 用途 |
| --- | --- |
| Web 管理台 | `http://localhost:8080/ui/` |
| API 文档与调试 | `http://localhost:8080/docs` |
| API 目录 | `http://localhost:8080/apis` |
| 执行器 WS 协议文档 | `http://localhost:8080/wsproto` |
| MCP | `http://localhost:8080/mcp` |
| 执行器 WebSocket | `ws://localhost:8081` |

HTTP API 支持 `?s=类名.方法名` 及 `/api/类名/方法名`，业务响应统一为 `{ret, data, msg}`。登录及口令类接口使用 POST，鉴权凭据通过请求头传递。首次管理员初始化、权限配置与调用示例见 [后端说明](backend/README.md)。

### 5. 构建与接入 Android 执行器

先配置 `client-android/local.properties` 的 Android SDK 路径，并调整 [app/build.gradle.kts](client-android/app/build.gradle.kts) 中的 `buildPython` 为本机 CPython 3.12 路径。当前脚本使用开发机绝对路径，换机器不能直接沿用。

在 `client-android/` 执行：

```powershell
# 只构建主执行器
.\gradlew.bat :app:assembleDebug

# 构建全部三个模块
.\gradlew.bat assembleDebug
```

产物为各模块 `build/outputs/apk/debug/` 下的 `app-debug.apk`、`xposed-debug.apk`、`hook-fixture-debug.apk`。

主 App 的 `minSdk=24`，HOOK 与测试 App 的 `minSdk=26`；三个模块的 `compileSdk/targetSdk=35`，主 App 包含 `arm64-v8a` 和 `x86_64`。仓库 Wrapper 基线为 8.10.2；既有本地 Wrapper 调整应与正式基线分别核对。

截图及依赖实时截图的视觉识别需要 Android 11 / API 30+，并需无障碍服务就绪；主 App 的最低系统版本不代表所有能力均可用。

手机需配置可访问的服务器地址与独立执行器账号，在后台给业务绑定设备。无障碍业务需开启服务；HOOK 业务另需 ROOT、支持 libxposed API 102 的框架（如 Vector）及伴生模块，不承诺兼容旧 LSPosed 1.x。详细安装和能力配置见 [安卓说明](client-android/README.md)。

## 任务、脚本与数据流

管理员可以在「业务管理 → 编辑业务 → 任务参数字段」批量添加参数，例如 `keyword 关键词`。提交任务时选择该业务即可填写「关键词」。各级任务默认使用共用字段，也可单独配置。操作步骤见[后端使用说明](backend/README.md#业务任务参数表单)。

**任务执行**：当前 Android 通过 `Task.DeviceSync` 发现设备绑定业务及可执行任务，经 `Task.Pull` 原子领取；独立的 `Task.DeviceHeartbeat` 只负责保活。每设备同时执行一项任务。其他语言仍可按 WebSocket 协议实现执行器，示例见 `backend/examples/SampleWorker.java`。

任务最多三级，按业务需要使用其中一层或多层。执行器上报需携带当前 `runCount`，防止旧轮次结果覆盖新轮次。新版 Android 使用独立 `task_progress` WebSocket 通道报告有效进展；每任务云端日志保留最近 **5000 行**。暂停只阻止后续调度，当前已分配轮次可继续收尾，详见 [进度与续期](backend/docs/任务进度与续期.md)。

**业务脚本**：推荐入口为 `app.py`，导出继承内置 `BaseTask` 的 `TaskClass`，生命周期为 `setup/run/teardown`。`pages/` 按页面组织，`services/` 放公共逻辑；可选 `init.py` 声明 HOOK 规则和短时初始化。SDK 提供 `self.app/ui/hook/vision/tasks` 等门面，按 `capabilities` 检查无障碍与 HOOK 能力。运行库 `base_task.py`、`native_*` 随 APK 提供，不打入业务包。

脚本先保存草稿，发布完整版本后才下发；执行器启动、定时检查及领任务时核对已发布版本。仓库示例不等于数据库里的已发布脚本，修改本地文件不会自动更新手机。推荐示例见 [demo_app](backend/examples/scripts/README.md)，业务示例见 [xhs_sofa](backend/examples/scripts/xhs_sofa/README.md)。

**采集交付**：脚本每次向 `self.tasks.upload` 或 `upload_capture` 提交一个 JSON 对象或数组，业务 JSON 的 UTF-8 上限为 **20 MiB**。后端检查轮次、权限、资源去重及稳定 `record_key`，经 RabbitMQ 发布确认后返回回执。HTTP / MQ 编码信封另有预算，不能与业务正文上限混为一谈。

MySQL 保存资源标识、来源、去重状态和交付元数据，**不保存完整采集正文**。消费者应按 `messageId` 幂等处理，脚本负责自己的批次与重试。RabbitMQ 配置和接口调用见 [采集内置接口与运行配置](docs/采集内置接口与运行配置.md)。[Docker 编排参考](deploy/rabbitmq/README.md) 依赖服务器原有环境变量、挂载和网络，不是开箱即用的全系统部署文件。

**设备调试**：`device_control` WebSocket 独立于任务进度。截图与 UI 树可只读获取，点击、输入及 App 控制需要调试租约，并与任务执行互斥。HOOK 模块和主执行器另通过手机本地 `127.0.0.1:9517` 交换规则与镜像，详见 [设备调试中转](backend/docs/设备调试中转.md)。

## MCP、共享 SDK 与技能

MCP 客户端连接 `/mcp`，使用本账号独立的 MCP 通讯 Token，权限继承账号当前权限；网页登录后可在“MCP 接入”页管理。工具显式注册，包含任务、脚本、业务、设备与调试能力；写操作按接口契约使用幂等收据，发布、删除及配置等操作具有预览与确认流程。接入方式见 [MCP 说明](backend/docs/MCP接入与能力说明.md)。

内置 Python 命令以 [shared/script-sdk.json](shared/script-sdk.json) 为共同来源：

```text
shared/script-sdk.json
├── 前端直接导入 → 编辑器补全、参数提示、文档与命令列表
└── tools/generate_script_sdk.py
    ├── backend/framework/ScriptSdkData.java → 编入后端，供 MCP 查询
    └── skills/crawler-script/references/sdk-commands.md → 离线参考
```

MCP 提供 `script_commands_list`、`script_command_get` 查询；[crawler-script 技能](skills/crawler-script/SKILL.md) 指导 AI 查询契约、编写脚本、保存草稿及按授权调试发布。命令目录和技能资源编译进 Java，后端运行时不需要 Node 或 Python。编辑器提供规则与符号补全，尚未接入完整 Python 语言服务器；普通命令视图只转换支持的 Python 语法，复杂逻辑可继续使用代码视图。

维护共享目录或技能后，在仓库根执行并一同提交生成文件：

```powershell
python tools/generate_script_sdk.py
python tools/generate_script_sdk.py --check
```

更多查询、资源与维护说明见 [脚本技能与命令查询](backend/docs/脚本技能与命令查询.md)。

## 开发与验证

- 新业务 HTTP 接口放在 `backend/api/`，使用 `Api`、`ApiParam` 和注解，框架自动发现；通常无需改 `backend/framework/`。
- SQL 外部值必须用 `?` 参数绑定。`Db.run` 串行复用单连接，其同步保护不可移除；当前 MySQL 客户端不支持 TLS、多语句和多结果集。
- Java 源码使用 UTF-8 编译，`.bat` 文件必须 CRLF。前端构建、Android Gradle 依赖不受“后端零依赖”限制。
- 数据库连接、采集配置、APK、抓取结果和构建产物按本地边界管理，不把账号或令牌写入文档。`backend/data/` 下的运行配置不是数据库备份。

按改动范围选择检查，下面列出部分常用入口，不代表完整系统验收：

```powershell
# frontend/：SDK 一致性、Python 转换、命令列表、任务操作保护
npm.cmd run test:script-sdk
npm.cmd run test:visual
npm.cmd run test:commands
npm.cmd run test:task-safety

# 仓库根：共享生成物一致性、业务示例的本地样本测试
python tools/generate_script_sdk.py --check
python -m unittest discover -s backend/examples/scripts/xhs_sofa/tests -v
```

后端测试需逐项检查隔离方式；**不要运行 `backend/tests/task_clear_children_mysql.py`**，该脚本有已记录的真实数据误写事故。任何数据库写测试都必须先独立证明随机表命名空间隔离。安卓离线与真机验证入口见 [安卓测试说明](client-android/app/tests/README.md)。编译、隔离回归、部署与真实采集是不同验证范围，结果应分别记录。

## 更多文档

| 文档 | 内容 |
| --- | --- |
| [后端说明](backend/README.md) | 接口开发、鉴权、数据库、构建与运行 |
| [执行器对接](backend/docs/执行器对接文档.md) | HTTP 拉模式、WS 协议、设备与执行轮次 |
| [安卓说明](client-android/README.md) | 安装、脚本桥、无障碍、HOOK、视觉与排错 |
| [采集配置](docs/采集内置接口与运行配置.md) | 资源与来源、上传、RabbitMQ、额度与通知 |
| [任务查询分页](backend/docs/任务查询分页.md) | 管理列表与子任务分批读取 |
| [任务进度与续期](backend/docs/任务进度与续期.md) | 进度通道、有效进展与超时 |
| [设备调试](backend/docs/设备调试中转.md) | 截图、控件树、调试占用、App 与视觉工具 |
| [MCP 接入](backend/docs/MCP接入与能力说明.md) | 账号通讯 Token、工具、幂等与确认 |
| [SDK 与技能](backend/docs/脚本技能与命令查询.md) | 命令查询、共享目录、生成与技能维护 |
| [RabbitMQ 编排](deploy/rabbitmq/README.md) | 现有 Docker 环境的配置参考 |
| [Linux / 宝塔部署](docs/Linux宝塔部署.md) | Java 17 直接运行、systemd、迁移、验收与回滚 |
| [Git + Docker 部署](docs/Git拉取部署.md) | 从源码启动全栈服务，在宝塔终端一键更新应用容器 |
| [开发约定](AGENTS.md) / [项目记忆](PROJECT_MEMORY.md) | 约束、历史决策与验证边界；旧描述以当前源码为准 |
