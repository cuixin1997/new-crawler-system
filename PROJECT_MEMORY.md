# 项目开发记忆

整理日期：2026-10-19。本轮前基线：`7bb584b`；脚本启动初始化与安卓界面改进随本文件一并提交。

这份文件用于接续「新版爬虫系统」的开发，来源为本项目对话、相关历史记忆、源码、README 和 Git 记录。只保留项目决策与验证结论，不包含完整聊天、其他项目记忆、账号口令、密钥、会话或原始抓包。实时状态需要重新检查，历史结论不能替代当前设备实测。

## 1. 用户目标与协作约定

- 用户希望业务脚本按面向对象方式组织：`app.py` 入口、每个页面一个 Python 文件、公共能力放 `services/`。
- 脚本编辑体验要求左侧文件树、右侧编辑器，输入时有联想；当前已实现 Monaco 编辑器与项目内模块、符号、执行器 API 等补全。补全基于本地规则与符号扫描，并非完整 Python 语言服务器。
- 执行器能力重点是无障碍操作与目标 App 的 OkHttp HOOK；业务任务由当前平台管理，避免继续依赖旧框架的配置提供器和任务接口。
- 当前调试方向是连接的实体手机。用户已经明确停用模拟器进行本轮业务联调；切换设备前先确认目标，不能自行另建模拟器替代。
- 用户明确要求只分析、暂不修改或排除某模块时，遵守当次范围；已经授权实施的工作继续完成。保留与当前任务无关的本地修改。
- 代码修改完成后必须提交并推送。构建成功、HOOK 接收端启动、收到任务都只是局部证据；报告实际验证范围，不能据此保证所有设备和业务都正常。

## 2. 架构与关键约束

完整规则见 [AGENTS.md](AGENTS.md)，后端协议见 [backend/README.md](backend/README.md)，安卓说明见 [client-android/README.md](client-android/README.md)。

| 模块 | 约定及关键入口 |
|---|---|
| Java 后端 | JDK 17 自带 HttpServer，零第三方依赖；业务接口在 `backend/api/`，不能给后端引入 Maven/Gradle |
| 网络入口 | HTTP 8080，WebSocket 8081；管理端 `/ui/`，在线接口文档 `/docs`，MCP `/mcp` |
| 数据库 | `framework.Db` 门面，外部参数使用占位符；单连接收发保持同步，不能移除 `Db.run` 的同步保护 |
| 权限 | 独立执行器账号；提交人、管理员及获授权账号可执行任务，上级任务授权继承给下级 |
| 执行器 | 安卓 Kotlin/Compose + Chaquopy Python；拉取任务、脚本热更新、状态和日志回报 |
| HOOK 伴生模块 | `client-android/xposed/`，现代 libxposed/Vector 接口；不是旧 LSPosed 1.x 的通用兼容包 |
| 前端 | React/Vite/MUI；构建输出由后端托管，页面使用 HashRouter |

后端用户、权限、设备、业务、任务和已发布脚本等数据在 MySQL 内。Git 中的示例脚本文件不等于数据库里的所有已发布版本。数据库配置文件也不等于数据库备份。

历史修复 `4bc63d8` 涉及执行器授权、WS hello 和消息归属校验、脚本发布事务同步、历史版本保留数、`/ui` 跳转。该次只做了编译与前端构建，未完成真实数据库/WS 权限拒绝场景的系统回归；后续普通真机业务成功也不能替代这些负面权限用例。

## 3. 脚本包当前契约

- 可配置入口 `app.py`，入口必须导出 `TaskClass`；任务类继承执行器内置的 `base_task.BaseTask`，业务包不应重复打入 `base_task.py`。
- `pages/` 放各页面处理，`services/` 放镜像筛选、解析、存储等共用逻辑。页面分层与后端任务级别是两个维度，用任务参数 `action` 选择业务流程。
- 草稿保存不下发；发布完整版本后，执行器启动及运行期间约每 60 秒预加载/比对，领任务时也再次比对。
- 可选 `init.py` 提供 `HOOK = {package, rules:[{host,path,maxBodyBytes}]}` 和 `initialize(ctx)`。初始化上下文只有 `getBizCode/log`，与每任务 `BaseTask.setup/run/teardown` 分离；按进程、业务与包版本初始化，15 秒未完成会等待实际 Python 线程退出，不能在其中写抓取循环。没有 init 的旧包仍兼容。
- 只读 `Task.Bootstrap(taskIds)` 复用执行授权，返回关注任务及两层已启用后代的业务编码，不认领任务，也不返回参数。执行器先恢复同服务器/账号/订阅范围的初始化缓存，再联网检查；明确停用/删除/撤权会撤销规则，IO/5xx 暂故保留缓存。脚本文件的 `sourceScope` 隔离服务器与账号，旧缓存升级后需完整拉取一次；原有 captures 不删除。
- 声明 `accessibility`、`hook` 等 capabilities，脚本通过 `self.ui`、`self.hook` 使用桥接能力。
- 当前已实现 `BaseTask.spawn_child(...)` → `RunContext.spawnChild(...)` → `Task.Spawn`。只创建相邻下级，任务级别最多到 2。早期记忆中的“安卓未暴露派生桥”已过时。
- 新示例和实际业务包见 `backend/examples/scripts/demo_app/`、`backend/examples/scripts/xhs_sofa/`；根目录 `examples/scripts/` 仍有旧示例。不能沿用旧记忆说后端示例目录不存在。
- 编辑器入口是 `frontend/src/pages/admin/ScriptWorkspace.jsx`，文件树和补全分别见 `ScriptFileTree.jsx`、`ScriptCodeEditor.jsx`。

## 4. 安卓已实现能力与边界

| 功能 | 实现与注意事项 |
|---|---|
| ROOT 恢复无障碍 | `RootAccessibility.kt`；首次需要 ROOT 管理器授权执行器使用 `su`，恢复时保留其他已启用服务，并检查实际绑定 |
| 自动启动 | `BootReceiver.kt`、`ExecutorStartup.kt`；有有效配置后打开 APP 可启动；开机首次解锁后处理 `BOOT_COMPLETED`，需首次配置及厂商后台自启动许可；默认启用 ROOT 恢复时还需首次 ROOT 授权 |
| 前台运行 | `TaskLoopService.kt`；Android 14+ 使用 specialUse 前台服务，不能把未解锁的启动阶段当成已开始执行任务 |
| 全局悬浮窗 | `ExecutorOverlay.kt`；依赖系统“显示在其他应用上层”授权，可拖动、展开、打开 APP、停止执行器 |
| 进程守护 | `RootWatchdog.kt`；独立 ROOT 守护约每 2 秒检查，检测 PID 变化、单实例启动、确认与失败退避；用户点击停止或关闭选项时撤销恢复意图 |
| 刘海与系统栏 | `MainActivity.kt` 使用 safeDrawing；悬浮窗按 currentWindowMetrics 四边 Insets 限制位置，横竖屏均需关注 |
| HOOK 身份 | 伴生模块固定首次目标应用包身份，避免加载系统共享包后把镜像来源改成共享包名 |
| 脚本启动配置 | `ScriptBootstrap.kt`、`HookRegistry.kt`；启动恢复、定时更新、规则持久化，按包名隔离任务缓冲读取与清理 |
| 规则同步 | 伴生模块约每 2 秒通过回环 sync 获取规则并确认 SHA256 版本；目标 APP 私有目录缓存配置，重启先恢复。已注册构建器 hook 且版本一致才确认就绪，接收端监听与实际流量分别展示 |
| 安卓界面 | 浅灰蓝控制台、深蓝运行卡、底部三页导航、指标及能力卡片；日志搜索/异常筛选/复制、配置分组、密码显隐；保留 safeDrawing 与 IME 处理 |

2026-10-19 新契约要求执行器与 HOOK 伴生模块同时更新，并发布包含 `init.py` 的完整脚本包。仓库示例不会自动改写数据库中已发布的版本。初始化指定目标后，UI bridge 启动该目标时最多等待 15 秒确认规则再继续页面操作。

规则在读 headers/body 前筛选，host 非空精确匹配且忽略大小写，path 精确原始路径且区分大小写；合并最多 256 条、正文最多 2 MiB。后台发送最多 3 次有界尝试，固定 id 去重；长时间停机、队列满仍可能丢失，未把原始镜像落盘。模块仍只覆盖加载时发现的未混淆 OkHttp 构建器，不能追补已创建客户端或承诺覆盖动态类加载。

守护恢复的是执行器进程与服务，不能保证进程死亡时正在运行的 Python 任务从原位置继续。厂商强停策略、ROOT 守护自身被杀等情况仍需按设备验证。

2026-10-16 的历史联调目标为小米 13 / Android 16 / KernelSU / Vector 2.2。记录包括：执行器被强停后约 1.58 秒恢复前台服务；显式停止后不再拉起；刘海、系统栏与悬浮窗横竖屏检查通过。这些是该设备当次结果；API 24–29 等其他系统版本未做对应真机验证。

相关提交：`0b27bde` ROOT 无障碍入口、`f28f762` HOOK 身份、`cab4d31` 开机启动、`8a61c1f` 悬浮窗与守护、`fdb1393` 刘海与系统栏。

## 5. 小红书业务现状

业务包为 [backend/examples/scripts/xhs_sofa](backend/examples/scripts/xhs_sofa/README.md)。已迁移关键词搜索、笔记详情、用户主页三类旧框架任务；参数使用 `action=search/note/user`，分别传 `keyword`、`note_id`、`user_id`，仍兼容旧 `platform_code`。

目标接口：

```text
api/sns/v10/search/notes
api/sns/v1/note/imagefeed
api/sns/v1/note/detailfeed
api/sns/v5/note/comment/list
api/sns/v3/user/info
api/sns/v4/note/user/posted
```

- 自动流程必须取得明确的结束提示或分页 `has_more=false` 才能报告到底；达到最大滚动次数、超时或界面暂时不变都不等于完成。
- `guided` 和 `manual` 模式不承诺搜索到底。出现安全验证时停止，已解析数据保存，需由用户在设备上处理后再继续。
- JSONL 保存到执行器私有目录 `files/scripts/xhs_sofa/captures/`。后端只存任务状态、日志和短结果摘要，尚无完整采集数据存储表或文件下载接口。
- 普通旧包响应镜像上限 64 KiB，六条目标 JSON 接口兼容上限 2 MiB；新增 `xhs_sofa/init.py` 显式声明六条规则与正文上限。检查 `body_omitted`、`seen`、`parsed`，不能只看接收通道或规则确认。
- HOOK 面向未混淆的 OkHttp3/4；Cronet、裸 socket、改名网络库没有通用覆盖。
- 原框架的每日成功次数上限、限流冷却与连续限流停机规则尚未迁到调度层，重复业务启用前需要补齐。

2026-10-16，脚本 v8 / 小红书 9.50.0 的历史记录：

| 流程 | 当次结果 |
|---|---|
| 搜索“沙发”（guided） | 13 条笔记，未验证搜索到底 |
| 笔记详情（auto） | 1 条笔记、6 条评论，确认评论末尾 |
| 用户主页（auto） | 滚动 17 次，88 篇笔记、1 条资料，确认分页结束 |

当次验证了 5 条目标接口；`detailfeed` 未触发，不能说六条接口已全部完成真实验证。详情以业务包 README 为准。

## 6. 本机开发与构建

- 后端：JDK 17；Java UTF-8 编译；`.bat` 必须使用 CRLF。修改 Java 后必须重启才生效。
- 前端：PowerShell 遇到执行策略问题使用 `npm.cmd`。管理页面联调使用 HashRouter；历史 locator click 超时可用页面内 `el.click()`，仅在必要时采用该绕行。
- 安卓：需要 SDK、JDK 17、CPython 3.12；`app/build.gradle.kts` 的 `buildPython` 当前是本机绝对路径，换环境需调整。PATH 中其他 Python 版本不能直接替代 Chaquopy 的 3.12 构建解释器。
- `compileSdk/targetSdk=35`、`minSdk=24`，ABI 为 `arm64-v8a`、`x86_64`；支持编译不等于所有版本已实测。
- wrapper 仓库版为 8.10.2，本机存在用户原有的 9.7.1 未提交修改。保留该修改，不随其他任务顺手提交或还原；克隆后的环境需独立验证。
- 手机独立运行应配置手机可访问的服务地址，HTTP 8080；`adb reverse` 依赖 USB 和本次映射，不适合作为开机联网前提。地址和目标设备连接前重新确认，仓库不保存设备账号或令牌。

常用命令（分别在指定目录执行）：

```powershell
# backend/：编译，不自动启动
javac -encoding UTF-8 -d out App.java framework\*.java api\*.java
# backend/：显式启动，运行状态要另查
java -Dfile.encoding=UTF-8 -cp out App 8080 8081

# frontend/
npm.cmd run build

# client-android/：依赖已缓存时可离线构建
.\gradlew.bat :app:assembleDebug --offline --no-daemon
# client-android/：全部模块 APK
.\gradlew.bat assembleDebug

# 仓库根：业务逻辑的本地合成样本测试，不代表真机验证
python -m unittest discover -s backend/examples/scripts/xhs_sofa/tests -v
```

## 7. 2026-10-19 本地快照与待办

- 用户取消换电脑与迁移打包，选择继续使用本机，只清理项目临时文件；未生成数据库转储或完整迁移包。
- 旧截图、临时联调文件、过期安装包和构建中间文件共 3,143 个、约 558.63 MiB，被移到桌面的 `爬虫项目临时清理归档-20261019-093225`。采用可恢复移动，没有永久删除，也没有释放磁盘空间；清单与恢复说明位于归档内。
- 源码、数据库配置、抓取结果、最新 APK、当前构建依赖已保留。安卓 `:app:assembleDebug --offline --no-daemon` 当日通过；验证新生成的中间文件也已移入该归档的独立子目录。
- 截至整理时，8080/8081 未发现监听；本次整理记忆没有启动后端、修改手机或重新验证业务。下一次需要运行时重新检查。
- 当前未提交的既有本地内容：wrapper 配置修改与根目录一张用户 PNG。不要混进文档或其他功能提交。
- Git 不含 `backend/data/db.json`、抓取 JSONL、APK、前后端编译产物、`node_modules`、安卓本机 SDK 配置与缓存。需要恢复运行时，按需另备份本地配置、签名文件、数据库及采集结果。
- **已知仓库例外**：根目录 `zcode.json` 实际被 Git 跟踪，且未命中忽略规则，与早期说明不符。该文件按项目约定属于本机敏感配置；本次只记录差异，未读取内容、未移除追踪或改写 Git 历史。后续需单独处理，不能把“应忽略”误记成“已忽略”。
- 后续业务重点：补齐调度限流策略、按需要提供采集数据回收、验证 `detailfeed` 及真实权限拒绝场景。是否开展由用户当前任务决定。

## 8. 后续会话接续

先读本文件与相关 README，再执行 `git status` 检查当前改动。按当次目标检查后端监听、ADB 目标、手机配置和任务日志；不默认启动服务、不默认安装 APK、不自动恢复已停止任务。

新会话可用提示：

> 继续这个项目。先阅读 AGENTS.md 和 PROJECT_MEMORY.md，再核对当前 Git 与运行状态。保留既有本地修改，按我接下来的要求继续；不要把历史实测当成当前在线状态。

这是一份可随仓库更新的项目记忆摘要，不是 Codex 全部个人记忆、原始会话数据库或自动同步备份。`AGENTS.md` 中加入了读取入口；关于项目说明的官方用法见 [OpenAI 文档](https://developers.openai.com/cookbook/examples/codex/iterating-development-workflows-with-codex)。

## 9. 2026-10-19 初始化与界面改进验证

- 后端 `javac`、前端 `npm.cmd run build`、安卓执行器与伴生模块离线 `assembleDebug` 通过；APK 内已核对打包了新的 Python 初始化入口。
- 可复用回归：Python 初始化 5 例；脚本 Bootstrap/Store/Registry 11 个独立 JVM 场景、63 项检查；HOOK 接收协议/冷缓存/作用域 38 项；模块身份 17 项、规则与传输 50 项；只读 Task.Bootstrap 权限 27 项；既有启动流程 16 场景、小红书合成业务 19 例。命令见安卓 README 和 `backend/tests/task_bootstrap.py`。
- 缓存回归覆盖同版本不重复初始化、更新与回滚、离线冷恢复、跨服务器/账号同包 id/版本、停用后离线不复活、撤权、IO/5xx/会话暂故、非法初始化禁用旧规则、恢复 legacy。通道回归使用生产接收代码与真实本机回环 socket；不等于 Vector 真机注入。
- 首次代码实现时只读取 ADB 设备列表，未安装 APK、未启动模拟器、未修改云端已发布脚本或启动真实后端；后续装机结果见下。目标冷启动接口、重启丢流窗口、真实 MySQL 权限拒绝场景仍待联调，不能沿用历史设备成功记录替代。
- 构建保留既有 wrapper 本机修改；未将其或根目录用户 PNG 混入功能提交。后端没有新增构建工具、依赖或 framework 修改。

### 用户授权后的实体手机安装

2026-10-19，用户明确要求编译安装。重新确认唯一连接设备为小米 13（fuxi / 2211133C，Android 16，OS3.0.308.0.WMCCNXM），执行器和伴生模块离线构建成功，并使用 `adb install -r` 覆盖安装两个 APK，未清除配置和采集数据。

两个已安装 base.apk 的 SHA256 均与本次构建一致，安装更新时间已核对；因版本号仍为 1/1.0，不用版本号单独作为更新证据。新执行器界面已在真机前台显示，概览的安全区域与底部导航已目视检查，无障碍服务已连接、执行器前台服务运行。截图和安装校验只保存在已忽略的 `backend/out/install-verification-20261019/`。

当次 APP 显示后端 8080 连接超时，本机 8080/8081 没有监听；本轮未启动后端或改写手机配置、云端已发布脚本。目标 APP 尚未为本次模块更新进行冷重启，因此未验证新模块重新注入、初始化规则同步或真实抓取，不能把旧目标进程收到的流量当成新模块验证结果。

### 用户授权后的后端启动

2026-10-19 10:46（北京时间），用户要求启动后端。重新 UTF-8 编译通过后，以隐藏后台 Java 进程启动默认 HTTP 8080 / WS 8081，两个端口均监听，`/docs` 与 `/ui/` 返回 HTTP 200。默认接口在当前权限配置下未登录返回 `ret=401`，不将此记作服务故障。启动日志保存在已忽略的 `backend/out/service-20261019-104612.*.log`，后续仍须核对进程与端口，不把记录当常驻保证。

手机当前日志确认重新登录，并下载、初始化云端现有 `xhs_sofa v8`（9 个文件），证明手机到本机后端及脚本预加载链路当次已连通。未改写云端发布版本，未验证含新 `init.py` 的 URL 规则或真实采集；日志里出现的会话失效后已重新登录，不据此承诺长期在线。真机截图仅存本地 `backend/out/backend-start-20261019-phone.png`。

### 用户授权后的 xhs_sofa v9 发布

2026-10-19，用户要求更新 `xhs_sofa`。通过平台 API 核对包 id=12、当前 v8、已启用、入口 app.py、能力 accessibility/hook，且没有未发布草稿；原 9 个文件与本地一致。使用 DraftSave/DraftPublish 发布 v9，仅新增 `init.py`，保留原业务文件、元信息和 v8 回滚版本；新包共 10 个 Python 文件，SHA256 为 `d06cb66be6bbdf021cf93e985fc01104d88f61645cac5905d322b7f0cb1fcae1`。

手机自动热更新到 v9，私有 meta 中的包指纹与云端一致，初始化日志显示 URL 规则已恢复，执行器规则缓存包含 com.xingin.xhs 的六条路径。确认当时没有运行中的该业务任务后冷启动小红书，目标进程日志确认模块加载与 OkHttp3 镜像挂载；目标 APP 私有模块缓存中的六条路径、2 MiB 正文上限与脚本一致，规则版本为 `2030b6af816e6359446fc8bd53a7f54d4cdc8b500408693f8c7171b8dbca8631`。

本次未主动创建或运行新采集任务，不把手机上先前 v8 的任务成功记录当作 v9 真实采集验证。发布、手机指纹、模块规则与真机日志截图证据仅留在已忽略的 `backend/out/xhs-sofa-publication-20261019/`，不保存登录令牌或口令。

## 10. 2026-10-19 APP 内置 Java 应用命令

- 新增原生 `AppCommands.java`，任务内经 `RunContext.getApp()` / Python `self.app` 使用；Java 可直接调用。支持打开、ROOT 强停、重启、安装检查、前台包名/等待、应用信息七种方法，编辑器提供对应补全。任务脚本仍用 Python `TaskClass`，无需新增 capability；初始化上下文不提供应用操作。
- 每次调用与等待检查任务有效期，缓存门面不延长生命周期。ROOT 仅运行固定的当前用户 `am force-stop`，校验包名、拒绝执行器/伴生模块/系统应用/其他用户，并以私有令牌与过期守卫撤销迟到授权；不提供任意 shell，不清除应用数据。动作/等待须在后台线程调用，超时为 1~120 秒，重启的停止和打开共用总预算。
- `requestAccepted` 与 `foregroundConfirmed` 分开；无障碍未连接只可报告 REQUESTED，不能当作目标进入前台。停止的证据为 `packageStoppedFlag`，未逐个枚举或保证所有相关 PID 永久消失。重启在强停前预检桌面启动入口。
- 强停成功仅使目标包的运行时 HOOK 确认失效，保留初始化规则。接收端在阻塞 accept 前记录连接代次，拒绝停止前旧连接迟到的确认，包括此前未登记的 PID；新连接可重新确认。历史有界为 128 个包，溢出保守拒绝旧连接；scope 切换同样禁止旧连接恢复就绪。不改变模块线上协议，目标模块 2 秒同步可重新确认。

本次验证：Python 门面与初始化 14 例、原生命令 JVM 回归、HOOK 连接/缓存/作用域/生命周期共 86 项均通过；前端构建与安卓 `:app:assembleDebug :app:assembleDebugAndroidTest --offline --no-daemon` 最终构建通过，没有新增依赖或后端框架改动。首次构建测试包时在线补齐了工程既有传递依赖的本地缓存。

重新确认实体小米 13 且没有运行中云端任务，覆盖安装执行器；安装后 SHA256 与最终 APK 一致，为 `430cb2cf33f81ca0580f6f21b5d4168da5ec7ef4e43cbcd480c59478158214e4`。使用临时 Instrumentation 包在执行器 UID 下经过真实 Chaquopy/BaseTask 调用七种方法：最终 24 项检查全通过，打开/重启均确认小红书进入前台，停止/重启均确认系统强停标志。未创建或发布平台任务，未改动 xhs_sofa v9，也不把本次应用命令验证当作新业务抓取验证。

测试环境记录：首轮无障碍未绑定，单独停止的一次 10 秒请求超时，后续重启成功；第二轮恢复连接后应用方法均成功，但开始时的连接前置检查仍失败。系统把安装/Instrumentation 重启后的执行器无障碍标记为 crashed；只移除并恢复原有列表里的执行器组件、保留其他项后，最终一轮连接与前台检查全通过。Runner 使用不抑制无障碍的 UiAutomation 标志，仍需核对实际绑定。测试包已卸载，临时源文件已清理。

恢复时不能用裸 `am start-foreground-service ... START` 替代 APP 的 `TaskLoopService.start()`：裸命令不记录 `desiredRunning`，被拒绝时曾触发一次前台服务超时。已恢复正常 APP，结束核对无障碍绑定、执行器前台服务、后端 `/docs` 与 `/ui/` HTTP 200。仅为当次状态，不承诺常驻。报告、指纹与截图只保存在已忽略的 `backend/out/native-commands-20261019/`。

## 11. 2026-10-19 原生触屏、选择器与本地视觉

- 用户批准补充内置方法，并要求点击/滑动有像素随机偏移。新增 `ui.find_all/wait_for/set_text/click_center/swipe/long_press`、`app.open_url`、`hook.poll` 与 `self.sleep`；Python 门面支持 dict 选择器和原生结果解码，旧方法/JSON 字符串保持兼容，编辑器补全和安卓 README 已更新。
- UiBridge 原有点击、tap、上下滚动一并改用 `dispatchGesture`，不再通过 ACTION_CLICK/ACTION_SCROLL 驱动。默认随机半径 3px，可调 0~64px（0 为精确/直线），滑动有受控中间曲线点，点击限制在控件可见祖先矩形/屏幕内；时长 1~10000ms。系统手势注入不等于物理手指，也不保证业务页成功。已发给系统的手势无法撤回，但任务取消后拒绝新动作、等待停止、迟到回调不再交付。
- 选择器多条件 AND，支持文字/包含文字、资源 ID、描述/包含描述、类名及 editable/enabled/selected/clickable/visible；未知字段/类型报错，遍历最多 2000 节点、25 层、400 结果。新增节点 bounds 为数字矩形，旧 dump 文本 bounds 兼容并补 bounds_px。输入仍用 ACTION_SET_TEXT，业务流程可全部在 Python 编排；APP 必须提供 Android 无障碍服务/权限与原生桥，不能靠普通 Python 包替代系统服务。
- 新增 `self.vision.find_image/click_image/ocr/find_text/click_text`。NativeVision 使用 `com.google.mlkit:text-recognition-chinese:16.0.1` bundled 中文及 Latin 模型，不需云 Key/运行时下载模型；只增加安卓依赖，后端仍零依赖。屏幕识别/点击需 accessibility，识别已有图片不需新 capability。
- 模板为单尺度、带透明遮罩的 RGB 像素相似度，候选采样后全有效像素确认，不是概率置信度，也不保证找出所有近似候选。拒绝纯色/低变化模板（含已复现的白底单黑点误匹配）；图像最大 800 万像素、模板 100 万、单文件 32MiB，单次视觉预算 15s/有限比较量。OCR 优先词框定位，跳过空/倒置框；识别文字和位置仍可能误差，节点能定位时优先节点。
- 仓库继续仅下发 UTF-8 文本，无二进制数据库/后端格式改造。PNG 可作为 `{"image_base64":"..."}` 的 JSON 模板资产（单文件512KiB），运行时按内容 SHA 缓存在当前版本 `.vision-templates/`，也可读取手机已有 PNG。RunContext 在任务开始前绑定版本目录，内置 Python 模块先于业务导入，防止业务同名文件覆盖运行时。
- UI/HOOK 缓存对象现在每次调用/等待都检查任务取消；poll 正常超时返回 None、0秒立即尝试，原 wait 仍返回 JSON 串且超时抛错。open_url 指定包处理 HTTP(S)/深链，拒绝危险 scheme、凭据与控制字符；前台成功不代表正确业务页。

验证结果：Python 26 例、小红书业务合成 19 例通过；原生命令 JVM 回归、真实生产 UiBridge 与 20000 次几何随机裁剪、模板像素 23 项、HOOK 113 项通过；前端构建通过，主 APK 和 Instrumentation APK 最终离线构建通过。首次完整打包在线补齐 ML Kit 及已有传递依赖缓存，不把 dependency report 或编译单独当作真机成功。

实体小米 13 / Android 16 重新确认无云端运行任务后覆盖安装。最终执行器 APK/base.apk SHA256 一致：`f853a2c5503d58a7893fd122ac9fdc9c26779886ed3b3f2b16f3029737bc4234`。专用页面下真实 Chaquopy/BaseTask 链路 24 项全通过，7.045 秒完成：原始 MotionEvent 验证点击/长按/滑动与偏移，模板 PNG/JSON、中文/Latin OCR、识别后两次点击均实际收到触屏事件，过期 UI/休眠拒绝调用。此为本设备本次结果，不代表其他机型/版本或小红书真实新采集。

测试过程的限制已处理：首版独立测试页被 HyperOS 跨应用弹窗阻拦，独立 test APK 也没有 Kotlin 运行类，随后改为纯 Java。独立 test UID 在前台时，厂商 Greeze 曾冻结后台 instrumentation 宿主；日志明确记录发诊断信号后 THAW，解冻后 OCR 各次约120ms且整轮成功，不能误判为 OCR 死锁。最终 fixture 移到主 APP 的 debug 源集，保持同 UID 可见，Activity 不导出、release 不包含；最终整轮未发解冻信号。长按检查还修正为等待新的事件计数，避免读到上一次点击的旧节点快照。

Instrumentation 结束后测试包已卸载，临时脚本、截图、模板与版本内模板缓存按已知文件清理。恢复原无障碍绑定并从正常启动入口重试，最终核对前台服务、无障碍已连接，后端 HTTP8080/WS8081 在线、`/docs` `/ui/` HTTP200。云端 xhs_sofa v9 未改动、未创建采集任务。报告与截图仅留在已忽略的 `backend/out/native-controls-20261019/`；既有 wrapper 修改和根目录用户 PNG 保留，不混入提交。

## 12. 2026-10-19 启动应用自动选择 ROOT 或 Intent

- 用户明确要求 APP 自行判断执行器是否获得 ROOT：可用时用命令，无 ROOT 时用原始方式。`AppCommands.openApp/openUrl` 及 `restart` 的打开阶段每次先执行无副作用的 ROOT 身份检查，最多 1.5 秒且不超过剩余总预算四分之一；未安装 `su`、拒绝授权或检查超时，使用原来的无障碍服务/Context Intent。
- ROOT 可用时使用固定 `am start --user 当前用户 -W`，Intent 经 Android `toUri` 保留组件、包、分类、flags 与链接，作为单个 POSIX 引用参数传入。复用私有令牌/到期守卫与取消检查，不提供任意 shell；输出最多32KiB，不把命令、链接、原始输出写入日志。只有退出码0、完整行 `Status: ok` 且没有错误或输出截断才表示请求被接受。
- ROOT 身份探测与启动分开，迟到的探测授权没有启动副作用。ROOT 启动命令一旦进入执行阶段，任何失败/超时均直接报告，不再补发 Intent，避免可能重复启动；取消也不会回退。所有阶段继续共用原方法的总预算。已进入系统的瞬时启动无法原子撤回。
- 结果增加 `launchMethod=ROOT/INTENT`；回退附 `rootFallbackReason`。仍独立确认 `foregroundConfirmed` 与 `hookReady`，ROOT 命令成功不等于前台或业务页成功。首次 ROOT 授权、无障碍与厂商限制没有被自动取消。
- `xhs_sofa` 实际使用的旧入口 `ui.launch_app/open_xhs_deeplink` 同样委托该策略，保留布尔值、有效任务/后台线程/无障碍连接约束和小红书深链严格格式；无需更新已发布的 xhs_sofa v9。

本地验证：原生命令 JVM 回归覆盖 ROOT/Intent 选择、探测拒绝/不可用/超时、启动后失败不重复、取消、统一预算、ROOT 输出解析、前台/HOOK 证据与迟到授权守卫；本机 POSIX shell 实测 URI 单参数引用不展开 `$()`、反引号、单引号或 `&`。生产 UiBridge JVM 回归及20000次随机几何验证通过，兼容入口委托参数/失败/取消/能力约束均覆盖；Python 应用门面10例、小红书合成业务19例通过。

安卓主 APK 和 Instrumentation APK 最终离线构建通过。重新确认实体小米13/Android16处于等待任务后，以 `adb install -r` 覆盖安装执行器，保留配置与采集数据；新版 APK SHA256 为 `dcc6d24d9669c494911466abddfe29cd094ab1e6d55afc9286805d8b309526a1`。正常启动后已恢复等待任务、无障碍连接。

本轮 ROOT 启动专项真机验证未完成：系统拒绝安装临时 `com.crawler.executor.test`，普通 `-r` 及一次明确 `-r -t` 均返回 `INSTALL_FAILED_USER_RESTRICTED: Install canceled by user`，没有可确认的安装页面。未改系统安装策略、撤销 ROOT 或继续循环尝试；未安装测试包、未运行本轮 Instrumentation，不能沿用第10/11节的旧成功报告。无 ROOT 回退与 ROOT 启动逻辑本轮证据为 JVM 回归，已装机不等于手机上新启动路径已实测。

安装收尾已核对手机 base.apk 与最终构建 SHA256 完全一致，执行器前台服务、无障碍绑定和“已连接，等待任务”均正常；原无障碍列表/总开关保持一致，临时测试包不存在。后端8080/8081继续监听、`/ui/` HTTP200。未发布或运行新云端任务/脚本；最小设备报告和恢复截图只留在已忽略的 `backend/out/root-launch-20261019/`。

### 用户后续简化：启动时记录模式

用户随后明确要求无需每次检测：APP 启动拿到 ROOT 就用 ROOT，没拿到就普通模式。此决策替代本节开头的逐次探测策略。新增进程内 `RootMode`，由 `ExecutorApplication.onCreate` 在后台只检查一次，最多20秒；结果只放内存，APP进程重启才重新判断，Activity重建不重查。`AppCommands` 及旧 UI 启动入口只读标记，不再调用 `probeRoot`；命令超时也不再包含逐次检测预算。

TaskLoop 在领任务前可中断等待这次检查；ROOT不可用仅选择普通模式，不新增启动失败条件。原无障碍准备的真实 `ROOT_OK` 可升级标记，`connected=true` 不能用来推断 ROOT；迟到的失败不能覆盖已确认的授权成功。启动日志显示“应用启动模式：ROOT/普通”，仍保留命令的取消/到期守卫、前台/HOOK证据与失败不重复拉起的行为。

本次简化验证：应用命令 JVM 回归通过，连续多轮 open/open_url/restart 均断言没有 ROOT 探测；ROOT/普通分支、取消/预算、输出/守卫测试保留。临时 JVM 直接编译生产 RootMode 的4个场景通过，每场景30个并发 start 与20次重复 start/await 仅触发一次检查，覆盖普通/ROOT缓存、真实成功升级、迟到失败及等待中断。主 APK 离线 assembleDebug 与测试源码 compileDebugAndroidTestKotlin 均通过。

本次简化版已覆盖安装到同一实体小米13，最终APK SHA256为 `bb414fbafdecd2bdbacb1dec788845a9a1e5e74c76a4a07e216d053aaf8e5a2e`。新进程日志页实际显示“14:06:25 应用启动模式：ROOT”，证明APP自身启动检查取得ROOT并写入标记。本轮没有安装临时测试包、运行Instrumentation或触发其他目标应用；模式初始化证据不等于实际目标启动/业务页验证。最小模式截图与安装报告仅留在已忽略的 `backend/out/root-mode-20261019/`。

## 13. 2026-10-19 任务采集与调度需求确认

用户要求补充按业务编码查询三级任务、创建二级详情任务、上传采集结果、APP限流和后台钉钉配置，随后明确要求先不要写代码，先确认完整需求。当前交付为 [采集任务与调度需求确认稿](docs/采集任务与调度需求确认稿.md)，本轮没有实现接口、修改服务或手机、创建任务、接入消息队列或发送通知。后续应先阅读需求稿和用户最新确认，不能把接口草案或建议当作已批准实现。

已确认：业务编号来自业务管理；跟任务0级→一级→二级，各级可用不同业务编码；同一APP的同一帖子跨业务永久去重，多个业务、关联词及来源任务只补多对多关联，共用实际详情任务/已采标识。后发现来源不重抓、不重发正文、不发MQ关联更新；平台不需要保存或查询历史详情正文。人工需要更新时重跑原任务。去重不能按“父任务＋业务＋详情ID”拆分，否则会违反最新要求。

结果上传目标是消息队列，类型和连接信息仍待提供。请求限流按目标APP全部接口统一累计，单个目标账号每日达到额度后由人工换号；一账号只在一台手机登录，本地数据库可保存计数/冷却。后台增加钉钉配置。具体阈值、计数细节、日界线、账号识别、队列确认/临时重发缓存、共享任务管理权和通知规则尚未定稿，详见文档待确认表；既有captures是否停写/迁移也未获处理授权。

用户随后纠正任务模型：本框架面向多APP；跟任务是否创建一级、一级是否创建二级，均由业务脚本和页面规则决定，不要求每次完整走三层。第二版需求稿已据此修改：层级只表达父子关系，不固定为小红书的列表/详情页面；保留通用spawn_child；任意层级产数据时可上传，无子任务或无上报数据也可按业务规则完成。帖子永久去重是已确认的具体业务能力，不能强制所有APP的二级对象都是帖子。不同APP的计数/冷却/账号额度隔离，是否冷却时自动切到其他APP仍待定。本轮仍只修正文档，没有功能实现或运行操作。

## 14. 2026-10-19 采集内置接口、RabbitMQ 与本地请求额度

用户随后明确批准开发，补充“有些业务只抓一层，上传时判断是否需要去重”，并确认消息队列为 RabbitMQ。本节记录实际实现，取代上一节“尚未实现”的阶段状态；原需求稿保留确认过程。使用说明及真实边界见 [采集内置接口与运行配置](docs/采集内置接口与运行配置.md)。

### 后端与脚本接口

- 新增 `Task.QueryByBiz/CreateDetail/UploadData/RuntimeConfig/Sources/NotifyEvent`；`Pull` 返回当前 `runCount`。对应 Python `self.tasks.list/iter/create_detail/upload`，编辑器补全与安卓说明同步。Java 的 `Object.notify()` 是 final，因此事件接口实际名称为 `NotifyEvent`，不是草案 `Notify`。
- 任意0/1/2层均可上传；保留通用 `spawn_child`，不强制完整三层。`Biz.Save/List` 扩展 targetApp、resourceType、dedupeMode；旧业务默认 none。resource 模式按 APP＋类型＋资源ID永久去重，多业务/词/父来源只补关联，后发现来源不重发正文/变更事件。none 模式不同 recordKey 保留各次结果，仍有投递幂等。
- `CollectionStore` 在 api 内懒建五张 metadata 表；后端框架及其同步 Db 没有改动，没有增加依赖或构建工具。无正文投递元数据冻结相同 messageId 的来源快照/时间，recordKey 冲突检测、短租约与单调确认序号避免并发或迟到轮次覆盖。消息最多附200条来源，完整关系可分页查询。
- 当前轮次、设备账号/启用状态、执行授权、超时和有效会话均在新写入口验证；Auth→Db 锁顺序，网络发布不持数据库锁。来源关联不授予他人任务管理权。QueryByBiz 包括有权访问的关联业务并使用服务端游标，不先取500再过滤。前端增加按业务分页、来源弹窗，对只有执行授权的他人任务禁用管理/日志按钮。
- 只新建二级详情；已采资源实际可能由根/一级任务产出，此时复用原任务实际level并返回 requestedLevel=2。已采/发布中的受管理详情任务领取前会跳过/等待，避免排队后重复采集。Task.Run 明确授予原任务下一轮刷新许可，失败不擦历史成功标识；删除任务不删除永久资源标识。

### RabbitMQ、限流与通知

- 新增管理员「采集调度」页面及 `Collector.Get/Save/TestRabbit/TestDing`。凭据仅存本机已忽略的 data/collector.json，读取不回显密码、Webhook、加签密钥；留空保留，页面可明确清除。失效会话返回401让前端回登录，非管理员403。
- 纯 JDK17 的 AMQP0-9-1 publish-only 客户端支持TLS系统信任及主机名检查，持久消息、mandatory与publisher confirms。新连接单条投递；没有队列客户端依赖、管理插件要求、自动建拓扑或自动重发。认证/协议/无法路由/nack/超时/未配置均失败，不伪造上传成功。DNS、连接和读写共用有界预算。
- MQ确认仅表示broker接收；确认丢失或broker接收后DB写回前中断，重试仍可能重发相同messageId，下游须幂等。后端不存正文outbox，需调用方携原数据/recordKey重试。RabbitMQ实际地址、凭据、vhost、exchange、routingKey仍未提供，因此没有真实队列联调。
- 限流由后台按APP包名唯一配置N/T/Q及时区，默认0关闭；同APP跨业务共享本地账号计数。手机新增手动目标账号选择与请求额度卡，先人工在目标APP登录/换号，再确认稳定ID，框架不自动识别或切号。SQLite保留日期桶、周期/冷却、绑定/事件去重，切回原账号保留当日计数。
- 独立OkHttp networkInterceptor在网络交换派发前计数，所有URL不受正文过滤规则限制；网络重试/重定向各次交换计数，缓存无网络不计。目标UID SQLite metadata outbox确认后清待发，旧绑定迟到归原账号。丢失状态按原账号/统计日持久停抓，新账号/新日独立；A→B→A不能绕过同日不可靠标记。多进程目录创建竞争已修复。
- 计量仅覆盖已成功注入、已接入并近期同步的活跃OkHttp进程/客户端；不保证Cronet/裸socket/HTTP3/挂载前客户端等全覆盖，也不阻断人工网络或撤回在途请求。未同步/积压/不可靠时保守阻止新自动化。首次配置需手动打开目标APP等同步，更新伴生模块需目标APP冷重启加载；本轮没有启动目标业务APP做该验证。
- 运行中COOLDOWN在后台可取消等待后继续，计入原任务超时；主线程不等待。日Q/账号或计数异常结束本轮，上传/日志可收尾；领前仅跳过当前受限APP，继续扫描其他订阅。钉钉通知异步有界队列及频控，仅运行元数据；通知失败不影响手机停抓。领前无有效run的限制仅记录本地，不伪造任务轮次通知。

### 验证与装机

新增后端SQLite绑定SQL/事务与真实任务授权回归82项、原Bootstrap27项通过；真实MySQL使用随机前缀独立测试表（生产Db仅替换表命名空间），22项通过并清理，当前数据库不能CREATE独立测试库，未扩大数据库权限。受控AMQP对端与配置/凭据隐藏/401/403回归10例通过，覆盖确认、return、nack、确认丢失、分帧与异常帧，不把受控协议对端当真实RabbitMQ。

Python门面40项、真实回环HTTP与RunContext38项、限流持久存储seam与10条真实SQLite DDL、目标counter/outbox/loss回归、原HOOK113项均通过。后端UTF-8完整编译、前端production build及Android app+xposed离线构建通过。前端真实浏览器核对调度配置、业务筛选、对象参数编辑弹窗和来源空态，无console error；未保存配置或编辑真实任务。既有Vite大chunk提示保留。

确认实体46bd3f89/小米13 fuxi/2211133C没有运行任务后，两个APK均覆盖安装且保留数据。手机base.apk SHA与最终产物一致：APP `c4bd0ebbcd2a39803e8897cb5adc6942d09a8ed4be0dbf08532bf33f881a6b2b`，伴生模块 `44bbb1ac94557306e1dde7a55d89acbd539968382566fdb6fad6bf7d097f28e8`。最终后端PID24380监听8080/8081，/docs及/ui/ HTTP200；运行任务和测试残留表均0。前台服务/无障碍和“已连接，等待任务”恢复核对见本地报告。

没有安装Instrumentation、改Xposed作用域、修改目标APP账号/启动新采集任务、发布xhs_sofa新版本或发送真实钉钉。新增限流真实目标流量/SQLite多进程重启及RabbitMQ消费全链路仍需实际配置后验收，装机和host回归不替代业务抓取验证。无敏感装机报告/截图仅留已忽略的 backend/out/collection-20261019/。既有wrapper修改和根目录用户PNG继续保留，不混入提交。

## 15. 2026-10-19 按拦截 URL 自动生成队列名称

用户补充消息队列按拦截自动拼装、`.` 和 `/` 等特殊字符自动改为 `_`，并在澄清中明确指的是**队列名称**。实际实现为可选 RabbitMQ `queueMode=url`；默认 fixed 保留既有路由，后台「采集调度」可切换，queuePrefix 是全局可选前缀，不是每个来源的独立配置。

- `QueueNames` 提取小写host、非默认端口和rawPath，丢弃scheme/query/fragment，拒绝userinfo、非HTTP(S)、控制/空白字符、非法端口、过长输入；不解码百分号路径。只保留ASCII字母数字下划线，其它字符改 `_`，合并连续 `_` 并去首尾。前缀规范后自动加 `_` 分隔；`prod`/`prod_` 长短名称都一致。`https://api.example.com/v1/detail?id=123` → `api_example_com_v1_detail`。超过255字符时取238字符＋`_`＋16位SHA256摘要；正常短名不附hash，归一化同名的来源共队列，消息sourceEndpoint可区分。
- URL模式首次上传自动声明 durable/non-exclusive/non-auto-delete 队列，确认声明名后，经默认exchange以队列名为routingKey进行mandatory/confirm投递。不会绑定自定义交换机，URL模式忽略保留的fixed exchange/key；固定模式不自动建队列。声明被拒/参数冲突、缺URL、无法路由、nack、超时都失败，不改投其它队列。连接测试仍只测试认证/通道，不建队列。
- `Task.UploadData`增加可选sourceUrl，APP/Python链路对应source_url；普通upload完整capture可提取同条request.url；新增 `self.tasks.upload_capture`只上传该事件完整JSON响应体，省略/截断/非JSON拒绝，默认不携请求响应headers。显式URL与capture比较规范端点，忽略scheme/query/fragment、省默认端口，不从全局last猜测。旧4参native和固定模式无URL调用兼容。
- 新投递metadata增加sourceEndpoint和无凭据deliveryRoute，冻结首次目标队列；同messageId重试不随新mode/prefix/key改投，换端点冲突。查询参数/片段只用于输入校验，不保存到来源/路由元数据。旧confirmed无快照可重复返回成功但queueName为空，旧pending无快照明确409，不能猜当前配置重发。未启用/固定key空的首发在预约前拒绝，避免把不可用空路由冻结为pending。去重成功/跳过不依赖当前队列配置，也不重复声明或投递。
- 回执增加可确认的queueName，固定exchange非空不能推断最终队列时返回空；消息增加sourceEndpoint/deliveryRoute字段，实际资源去重规则未变。新增管理员只读 `Collector.PreviewQueue`，只计算不连接队列；页面提供可变前缀静态示例和自动模式禁用固定路由字段，测试输入未保存。

验证：后端合成104项、真实MySQL随机前缀独立表＋5个受控AMQP确认26项、旧Bootstrap27项、协议/命名/配置16例均通过并清理临时表。覆盖声明拒绝/错名不发布、确认丢失、跨配置重试路由固定、规范端点去query、legacy hash兼容。Python46项、真实回环HTTP/RunContext49项、前端build与主APP离线build通过。真实浏览器检查自动模式及prod_预览为prod_api_example_com_v1_detail、exchange/key被禁用，无console error；未保存真实配置。依然没有真实RabbitMQ地址/凭据，不把受控对端当真实队列联调。

同实体46bd3f89/fuxi/2211133C确认无运行任务后，仅主APP覆盖更新，最终SHA256 `909910d6dd182e8a7160010975a208ff4b7d37770ddd4a1ecaececca1af767ed`；伴生模块本轮无变更，保留上一节 `44bbb1ac...97f28e8`。后端最终PID55364监听8080/8081，/docs和/ui/ HTTP200，未登录PreviewQueue返回401。未触发目标业务APP、采集任务或通知，没有安装Instrumentation、改账号/作用域/既有云端xhs_sofa。装机恢复报告仅留backend/out/url-queue-20261019/，以报告中的当次状态为准；wrapper和用户PNG仍不提交。

## 16. 2026-10-19 APP 包名作为交换机、接口共用队列

用户进一步确认目标APP的包名生成交换机名，接口URL生成队列名，两者特殊字符均替换 `_`；用户在澄清中明确选择“队列仅按接口命名，同接口共用队列”。本节替代第15节对**新投递**使用默认交换机的设计；历史投递快照仍保留原路由。

- URL自动模式首发从授权任务业务的 `targetApp` 生成交换机名，如 `com.xingin.xhs` → `com_xingin_xhs`；与队列相同，仅保留ASCII字母数字下划线、合并连续 `_` 并去首尾。交换机不加队列环境前缀。targetApp只读业务配置，不能由脚本上传参数覆盖；即便业务去重关闭，自动模式也必须配置包名。后台业务表单提示已同步。
- 接口队列名规则不变，不拼APP包名；同一接口的消息可经不同APP交换机流入同一队列，消息targetApp字段用于区分来源。可选全局queuePrefix仍仅作用于接口队列，不代表按APP隔离。
- 新v2自动路由依次声明 durable/non-auto-delete direct 交换机、durable/non-exclusive/non-auto-delete队列，以队列名为routingKey绑定；各阶段收到OK后才mandatory发布并等待confirm。交换机声明/队列声明/绑定失败都不发布，不回退默认或其它交换机。固定模式行为不改，连接测试仍不创建或绑定拓扑。
- 路由快照增加topologyVersion=2、exchangeType=direct并冻结真实exchange；回执新增exchangeName，与queueName一起从实际历史metadata返回。旧无版本且exchange为空的URL记录保持原默认交换机路线重试，不凭新APP配置迁移，已确认/资源复用也不重发。PreviewQueue可额外传targetApp只读预览exchangeName，实际Upload仍只认业务配置。
- 配置页和两份使用文档已同步交换机/队列/绑定示例、共享语义、权限和旧快照兼容；后端仍零依赖、修改仅api，未改框架。本轮无Android源码/APK变化，不重复装机或发布云端脚本。

验证：后端合成113项、真实MySQL随机前缀独立表＋6个受控AMQP确认30项、Bootstrap27项、协议/命名/配置22例均通过，临时表已清理。覆盖两个APP交换机绑定同接口队列、交换机/绑定拒绝时不发布、原默认路线不迁移和实际回执。前端production build及diff检查通过，独立只读复核未发现阻断。

确认没有运行任务后重启后端，最终PID35320监听8080/8081，/docs、/ui/ HTTP200，未登录PreviewQueue返回401；运行任务和测试残留表均0。这些仅为本次核验快照。没有真实RabbitMQ地址/凭据，未声明真实交换机/队列、发送业务采集或钉钉；受控协议和真实MySQL验证不替代真实RabbitMQ联调。手机恢复证据仅留backend/out/app-exchange-20261019/。用户既有wrapper修改和PNG继续保留，不提交。

## 17. 2026-10-19 采集调度表单排版修复

用户截图反馈标题说明和表单浮动标签重叠。真实浏览器确认本地MUI 9的Stack不再将mb/mt/alignItems/justifyContent/flexWrap等system props转换为样式，旧写法成为DOM属性，标题行实际margin-bottom为0。Collector页面相关布局全部迁入sx；保留Stack自身direction/spacing接口，不修改全局主题或其它页面。

卡片标题/开关及按钮说明支持折行，标题下方保留24px间距；表单采用按实际容器宽度自动增减列数的grid，设置最小列宽、提示文字行高及长词换行。APP额度策略改为独立标题/删除按钮，钉钉字段采用flex gap避免标签margin覆盖spacing。配置保存、测试、开关和凭据行为未变。

验证：production build及diff检查通过；真实浏览器720/876/1440px宽度下均无页面横向溢出，876px标题行至首个浮动标签实际间隔15px，旧布局DOM属性为0；最终钉钉字段gap=24px，控制台无error。测试额度策略仅在临时标签页添加并随关闭丢弃，未保存配置或发起队列/通知测试。布局截图仅留忽略目录backend/out/collector-css-20261019/。未改Android或重启后端；既有wrapper修改和用户PNG继续保留、不提交。

## 18. 2026-10-19 xhs_sofa v10 接入任务派生和 RabbitMQ

用户确认消息队列已配置，明确授权改造脚本。本次修改生产包app.py/services/capture.py，新增services/delivery.py/services/scheduling.py，其余8个生产文件（包括init.py和页面操作）保留v9原样；不改框架、Android或依赖。

- 搜索/用户列表默认对当前已验证响应中的全部合法笔记ID调用create_detail。一级直接派二级；跟任务首次需要时spawn一个纯一级detail_group分组，再将二级挂在其下，后续根任务轮次复用分组，不重复新建或重置已有任务。人工停用分组会报错，不绕过；spawn_details=false支持只抓当前层；二级默认不再派生。detail_biz_code可指定兼容的其它详情业务，需相同APP/资源类型策略及授权。搜索来源词使用keyword，笔记继承source_word，用户/手动详情不猜来源词。
- 按本条HOOK的request.url经upload_capture上传完整JSON响应体，不携headers。首个包含目标的笔记主响应暂存内存，在页面结束、其它响应上传和派生、完整性检查均通过后，最后用原始note_id投递；只有该MQ确认才把整篇笔记永久标采。用户主响应类似，ID为user:<id>；没有另发完成标记或来源变更消息。
- 辅助响应资源ID为capture:<action>:<目标>:<规范端点和正文SHA256>，搜索目标用keyword的SHA256。列表/评论不会提前占用note_id；不同笔记的相同空评论也不会互吞。同资源跨词/业务由后端只补来源。固定record_key/数据/端点最多重试3次；校验/取消/超时不重试，失败锁存、传播且阻止主响应完成。已确认的部分响应不能回滚，消费者仍须幂等。
- 每个动作只接受自身接口；明确不同关键词/笔记/用户的请求不使用，搜索词无法从请求核实时拒绝来源写入。评论正文/用户列表作者与明确目标冲突时失败。省略/截断、非200或未知结构错误保留为整轮错误，后续一页成功不能擦除先前缺页。
- 页面操作前记录接收端/目标模块dropped基线，收尾检查计数变化或重置、未就绪和未排空缓冲，拒绝已观察到的丢失；模块统计为异步快照，4秒收尾不是传输屏障，不承诺逐页绝无遗漏。现有单条上传上限仍256KiB，超过则明确失败，不将2MiB镜像截断冒充上传成功。手机JSONL继续只备份解析的公开字段，不新增原始正文磁盘缓存。

配置及发布：通过已有浏览器登录会话操作，仅为xhs_sofa补targetApp=com.xingin.xhs/resourceType=post/dedupeMode=resource，名称、说明、默认参数及启用状态保留。用户当前保存的RabbitMQ认证和publisher-confirm通道测试成功，测试不声明、绑定或发布数据。不重新登录admin（平台同账号单点会踢掉原会话），未读取手机口令/令牌。

先导出v9源文件备份；草稿#11/baseVersion9的12个生产文件逐个SHA与本地manifest一致、无额外/遗漏，元信息保留后通过UI发布。实际最新版本v10，整包SHA256为 `2cbb8c48c12eb369d90882ea6965ee06e6080ce023820bf850d5eaa2bbfdc2dd`；云端文件内容/存储hash/size及总SHA再次逐一匹配，v9原10文件和指纹仍保留，xhs草稿0。原有demo草稿未操作。

验证：67项脚本测试（含真实CaptureSession/parser、上传/派生合成链路及丢包负例）、20项内置任务门面测试、Python编译及diff检查通过；独立复核通过。最后云端运行任务0，既有4个xhs任务层级、父子关系、启停、状态和run_count与发布前一致；不据全库计数声称其它业务所有内容均作了对比。手机46bd3f89/fuxi/2211133C已自动下载v10，meta和12个生产文件SHA逐一与云端/本地匹配，六条HOOK声明及2MiB上限一致；PID18514前台服务与无障碍启用/绑定正常，当前UI显示“已连接，等待任务”。未切页补取v10初始化日志，不据旧日志作额外断言；无需重装APK。

没有启动目标APP、创建或执行真实采集任务、向业务MQ投递数据或发送钉钉。真实页面采集、队列声明绑定/发布及消费全链路仍未验收，不能将连接测试或旧v8实测当v10真实投递成功。备份、发布manifest、无凭据云端/手机摘要及截图仅在忽略目录backend/out/xhs-mq-20261019/；既有wrapper修改和用户PNG继续保留、不提交。

## 19. 2026-10-19 单条 JSON 提升至20 MiB

用户明确要求将数据上传上限调为20M。本次按20 MiB（20,971,520个UTF-8字节）实现，精确边界接受，多1字节拒绝；不是字符数、整个HTTP请求大小或MQ信封大小。

- 脚本ResponseDelivery、Python NativeTasks、原生RunContext、Task参数规则、CollectionStore均提升至20 MiB。URL编码可放大至约60 MiB，因此仅显式URL路由Task.UploadData的HTTP请求允许64 MiB，框架其它请求仍20 MiB；body-only路由仍20 MiB，合并表单后若覆盖为其它服务会再次拒绝。ApiServer是为承载20 MiB业务的必要最小框架变更，未增加依赖。
- APP CloudClient仅上传接口放宽64 MiB，其它受保护任务请求2 MiB及响应4 MiB不变。表单分片预检长度后按相同编码路径固定长度写出，保留UTF16代理对与取消/deadline检查，避免同时持有约60 MiB的整份编码String和byte[]。JSON序列化、幂等key与数据指纹未改。
- RabbitPublisher从旧1 MiB整消息cap提升为64 MiB。现有Json把短控制转义重写为较长转义，20 MiB合法输入可能变成约60 MiB信封，故不能仅将整消息设20 MiB。仍按协商frame_max分片、mandatory并等待确认，不改历史hash或冻结路由。
- HOOK规则允许20 MiB原始正文；镜像发送封包48 MiB、接收单包64 MiB，发送等待队列/接收缓存/并发inflight读取预算96 MiB，数量上限仍有界。大镜像有界20秒传输预算，小计数及配置超时保持原值。超限或未知长度读取不完整仍明确省略，不静默截断。旧普通64 KiB及小红书legacy2 MiB默认不改，新包显式声明20 MiB；HOOK配置JSON256 KiB等无关上限保留。

用户提供的是宝塔Docker RabbitMQ 3.13.6编排。官方3.13配置默认max_message_size=134217728（128 MiB），按给出的编排未发现主动调低项，本身已足够；这不是对远程运行值的实测。新增deploy/rabbitmq/compose.yaml和说明，只显式保留128 MiB，原服务/延迟插件/端口/挂载/网络保持，继续引用用户原.env；没有保存或复述用户给的口令，未访问SSH或部署远程容器。本机无Docker命令，未将文件检查称为docker compose实际部署验证。

验证：后端生产javac通过，HTTP预算20项、采集122项、受控Rabbit协议24项（含20 MiB ASCII/中文及约60 MiB控制转义真实帧）、Bootstrap27项通过；APP Python48项与真实回环HTTP/RunContext72项通过；HOOK HostIdentity17＋规则/传输66＋接收通道135项通过；脚本68项、diff检查和独立交叉复核通过。精确边界、超限、UTF8、编码膨胀、取消、队列淘汰/内存预算均有回归。Android app+xposed离线assembleDebug成功。

维护前确认同一小米13且运行任务0，通过正常STOP意图暂停执行器并保留配置。使用已有浏览器会话导入/核对草稿#12/baseVersion10并发布xhs_sofa v11；12个生产文件只变init.py/delivery.py，SHA `79792f8ee33940ac33efaab739846f0c2a81e834b32a0ed1dad01921ceee71e9`，v9/v10保留、xhs草稿0。云端业务/任务/策略hash相对本次基线完全相同（4业务/34任务）；这些任务数已不同于上一节20任务，不能将用户期间变更归于本次维护。

后端重启为PID64544，8080/8081监听、/docs和/ui/ HTTP200；重启会使此前内存会话失效。两APK覆盖安装并保留数据：APP SHA `80cc66da984a208c8a932baf9657a9aaac6ac5bc15dd369541db32ee083ec23f`、模块 `eadb8c958a6fb5797d6a455204da5f435bb77b64335a86c084529f5d00237521`，手机base.apk哈希逐一相同。正常打开APP自动恢复运行并下载v11，12文件逐一匹配；手机runtime/native_tasks.py与新APK源码一致，目标小红书冷重启后私有规则缓存六条均20 MiB，证明新模块接受新上限。最终执行器PID15444、目标PID30182，FGS/无障碍绑定正常、UI为“已连接，等待任务”。未改变账号/作用域，未新建/执行测试采集任务、向真实队列投递合成大消息或发送通知；目标仅为更新模块冷启动，不能据此宣称20 MiB真实业务投递/消费已验收。

无凭据manifest、受控测试/云端/装机/规则核验摘要、发布截图仅在忽略目录backend/out/upload20m-20261019/。既有wrapper修改和用户PNG继续保留、不提交。

## 20. 2026-10-20 小红书两层任务与搜索滚动修复

用户确认小红书采集链路为：关键词跟任务（0）先自动搜索并确认到底，成功后再执行列表解析出的一级笔记详情（1），详情/评论结束即完成，不再派生二级。检查发现#633显式mode=guided覆盖业务默认auto，且旧脚本为根任务创建detail_group再挂二级；#632历史失败信息为“搜索结果页无法继续滚动”，不能据此断言当前原生手势仍必现故障。

- xhs_sofa移除新建详情分组路径，跟任务直接create_detail，一级/二级默认不派生，显式开启会拒绝；保留已存在旧detail_group的只读兼容入口。完整列表响应上传、跨词/业务去重、多来源、20 MiB及安全验证中止逻辑保留。
- CollectionStore.createDetail省略parent时以当前来源为父，根创建一级、一级创建二级；根显式指定自己的已启用一级子任务仍兼容旧二级接口。已登记一级/二级资源复用实际任务，不重置状态。服务端写入来源任务id/轮次依赖，新任务需来源成功，重试成功轮次可更高。通用spawn_child没有自动增加依赖，其他APP仍可按自己的页面层级派生。
- TaskManager共用claim路径增加依赖校验和run_count守卫，在Db.class锁内连续读取并认领，单服务器内父任务结算/重跑不能穿插；HTTP和WS同样受控。无新增依赖/表，旧无依赖参数任务保持原调度。执行器Python门面核对requestedLevel=1/2及复用真实层级，保留原生调用签名。
- 搜索页按当前窗口高度定位顶部关键词，兼容标题由父节点承接点击，排除EditText/正文同名卡片。触屏返回false时先检测安全验证、消费响应并判断明确终点，最多连续重试3次；失败/超时/达到滚动上限不作为到底。明确guided/manual仍保留，不强制覆盖用户今后显式选择。

验证：脚本69项、NativeTasks24项、生产API/TaskManager/AuthManager配合真实SQLite绑定SQL134项、Bootstrap27项通过；真实MySQL随机测试表命名空间与受控AMQP37项通过并清理。包括根任务运行/失败/待执行时HTTP及共用WS claim阻止领取，旧成功轮次不能放行新依赖，父任务停用拒绝、成功放行、重复领取拒绝、跨词一级资源复用、旧显式二级接口和调用方不能覆盖调度字段。生产javac及APP离线assembleDebug成功；未改前端或HOOK模块，不重复声称真实RabbitMQ消费或真实滑动验收。

部署：先确认34任务中running=0，正常STOP暂停手机执行器。通过后台UI先发布v12（12文件、3个生产文件改动），随后补有界滑动重试发布最终v13；v13仅较v12变search.py，SHA `141166cf85d0294d92fd8bb45114b1005d4da61bec68c97e87c0312aaaefba00`，全部12文件与本地/手机匹配，xhs草稿0，旧版本保留。现有后台会话已失效，使用正常UI登录后发布；后端重启使会话再次失效，发布v13时正常重新登录。没有读取或导出口令/令牌。

用户确认后的现有任务修复仅针对#633和其原分组#636：#633 mode改auto、timeout改600秒；#636停用保留；其#637~649共13条笔记从二级改为直属一级，原任务id/status/run_count/enabled保持，不重置或自动重跑。迁移在数据库事务中执行，验证分组标记/父子关系/13个笔记且无分组专属执行授权，其他任务逐行比对不变；collection资源、来源、已确认/待投递及replay表整体哈希不变。历史消息的层级/来源快照不回写，不删除旧组、数据或永久采集标识。仅调整结构不能视为采集成功。

后端新PID42992监听8080/8081，/docs及/ui/均HTTP200。实体46bd3f89/fuxi/2211133C主APP覆盖安装保留数据，最终安装base.apk SHA `3e133fc985fd13f1d9a1c1b6e98386f75dd2f5462d047ced4b9c10821ced6397`与构建匹配；手机runtime的native_tasks.py/base_task.py逐字节匹配源码，FGS与无障碍绑定正常，自动下载v13。HOOK未修改/重装，本轮未启动目标APP或新建/重跑真实采集任务，因此完整自动搜索到底、当前目标窗口真实手势及真实MQ消费仍需实跑验收。证据/受限字段任务恢复快照仅留忽略目录backend/out/xhs-audit-20261020/，不包含账号凭据；既有wrapper修改和用户PNG继续保留、不提交。

## 21. 2026-10-20 小红书本地账号自动识别与额度绑定

用户批准将已核实的本地小红书账号资料接入执行器，免手填用户 ID，并按稳定 ID 保留每日请求额度。只改主 APP，不改后端、脚本或 HOOK 模块。

- `TargetAccountDetector` 复用进程启动 ROOT 决策；ROOT 小红书约每3秒读取当前 Android 用户的两个固定 MMKV 存储及校验文件。真机发现 APP 的数据隔离使普通 `su -c` 无法看见其它 APP 目录，ADB 全局视图能读；设备 KernelSU `su --help` 明确支持 `-M`，最终使用 `su -M -c` 让短命固定读取进程采用全局挂载视图，未改系统隔离设置。无 ROOT 或其它 APP 保留手工账号模式；不支持该 ROOT 选项或不可读时暂停自动化，不静默沿用旧账号。
- `XhsAccountStorage` 按有效区解析 MMKV，检查读前后元数据一致、版本/标志、长度和 CRC，最后写入覆盖、零长删除，不从分配尾部恢复旧值。白名单只取登录 ID、登录信息及展示资料键，核对登录标记与多处稳定 ID；本版实际资料字段为小写 `userid`，兼容已声明旧别名，多个身份字段冲突拒绝。文件/输出/时间有界；静态诊断不附原始数据、凭据或异常正文。未引入依赖，兼容工程原 minSdk 使用的集合/整数 API。
- SQLite v2→v3 只新增 `account_profiles` 展示表，保存公开 ID、昵称、小红书号及校验时间。当前账号相同不换绑定，切换后保留原有账号/日期桶、冷却及旧事件归属；重启重新读取，历史展示资料不能授权执行。成功证明超过12秒、损坏、未登录、资料不一致或读取失败均暂缓领任务和新动作。
- 领任务前固定绑定；RunContext 动作、上传/派生及执行结束再次检查身份，变化/不可用异常锁存，脚本捕获后仍不能报告成功。同账号仅日额度到限时仍可上传最后结果。界面显示昵称、小红书号、只读用户 ID 与重新识别按钮；未知状态明确标记上次资料。

边界：这是本地登录缓存证明，不校验服务端会话。轮询与手动换号/在途网络之间有观察延迟，不能原子证明每条请求的真实账号；事件仍按目标侧取得的绑定归属。已开始的系统动作及已确认消息不能撤回。请求计量仍只覆盖已注入 OkHttp 的原有范围，换号后启用额度还需新绑定计量就绪。

验证：生产解码器54项、生产限流回归及真实 SQLite 的12条建表/升级语句、RunContext/回环 HTTP77项通过；覆盖实际字段、CRC/尾部/删除/冲突、往返账号保留计数、迟到事件、过期证明、重启与身份变化后的写入阻止。APP 离线 assembleDebug 成功。实体46bd3f89/fuxi/2211133C主 APK 覆盖安装保留数据，最终SHA `1c93204728c165c092b4d717650c10833fd33ef12ccc700d74e707a859f3a5f9` 与手机base.apk一致；新进程独立完成 READY，UI显示当前账号公开资料且“已连接，等待任务”，FGS及无障碍绑定正常。维护前本机无既有每日计数桶/绑定，已验证实际v2→v3升级和资料入库；接入后目标侧已有网络事件同步，产生非空每日桶。另保存哈希基线后正常STOP、仅强停并重开执行器，验证非空桶数值未减少、原绑定保留、新进程重新 READY；真实换号行为仍仅有合成回归，本轮未切换实际账号。

后端未重启，复核PID42992监听8080/8081。云端仍xhs_sofa v13、12文件SHA `141166cf85d0294d92fd8bb45114b1005d4da61bec68c97e87c0312aaaefba00`，手机逐文件一致；4业务/34任务/策略与本轮基线一致，running=0。本轮未启动目标APP、新建或执行采集、向MQ投递或发通知，未改后台额度开关。无凭据核验摘要和界面截图仅留忽略目录backend/out/xhs-account-audit-20261020/，原始MMKV只在内存解析，不落盘。既有wrapper修改和用户PNG保留、不提交。


## 22. 2026-10-20 脚本工作区内置命令文档与联想

用户确认在脚本工作区最右侧加入内置命令文档，并补齐联想及参数提示。仅修改前端和项目说明，不改后端运行逻辑、安卓 APK、已发布业务脚本或数据库。

- 新增 scriptCommands.js 作为文档、Monaco 补全、悬停说明及参数提示的共同清单；按实际 Python 门面与转发的安卓公开方法核对，共 57 个方法与 14 个属性。包含基础任务、应用、无障碍、HOOK、识图/OCR、任务与上传、初始化 7 类。
- ScriptCommandDocs 提供搜索、分类、参数/默认值/返回值/能力要求、可复制示例；宽屏右侧停靠，可收起，窄屏使用抽屉，文件树与顶栏相应适配。
- 补齐 spawn_child、ui.launch_app/open_xhs_deeplink/foreground_package 等；修正 create_detail 为默认当前任务作父、创建相邻下一级并等待来源成功，保留资源复用的真实层级说明。明确上传一份 JSON 对应一次调用、20 MiB、脚本负责重试与批次，以及 HOOK poll 返回 dict 而旧接口部分仍返回 JSON 字符串。
- 参数解析忽略字符串/注释内逗号，处理多行、嵌套 JSON 与命名参数；普通页面 self 保留自身类成员，BaseTask 子类补全也包含其自定义成员。支持 self/self.task/task 的约定接收者和 init.py 的 ctx；没有引入完整 Python 语言服务器，不承诺任意别名/继承链的类型推断。

验证：frontend/ 下 npm.cmd run test:script-sdk 7 项通过，直接解析实际 Python SDK，比较公开方法、参数名/默认值并检查全部示例语法；同时覆盖补全、注释/字符串隔离、多行/嵌套/命名参数及新层级规则。npm.cmd run build 通过，保留原有大分块提示。独立临时工作区在真实浏览器验证搜索、分类、空结果、复制示例、Monaco 任务命令列表、上传关键字参数提示及悬停说明；1280、1024、390 像素布局检查通过，无页面横向溢出，窄屏抽屉可读。临时页只编辑内存内容，未保存/发布草稿、执行采集或调用上传接口，验收后删除；截图仅留忽略目录 backend/out/script-docs-qa/。用户原有 wrapper 修改和 PNG 保留、不提交。


## 23. 2026-10-20 图形编程与 Python 双模式

用户确认引入图形、代码与分屏编辑。新增依赖仅在 frontend：Blockly 13.4、@lezer/python 1.1；后端继续 JDK 零依赖，安卓与业务脚本未修改。本轮不发布真实业务包、不重启后端、不安装 APK。

- ScriptEditorPane / ScriptVisualEditor 提供代码、图形、分屏；按实际可用宽度左右或上下排列，窄屏默认收起文件树，可用顶部“文件”切换。Blockly 按需加载，媒体由 predev/prebuild 从本机 npm 包复制至 public/blockly-media（忽略产物，附 LICENSE），不依赖 CDN。
- visualBlocks 复用 scriptCommands 清单生成应用、无障碍、HOOK、识图、任务与上传、初始化积木；任务生命周期在函数选择器中编辑，底层 ctx 不做任务积木。另含条件、for/while、单个 except/finally、赋值/更新、返回/抛错、注释、循环控制、文本/数值/布尔/空值、参数、变量及 Python 列表/字典/表达式。命令结果可接入变量或条件；初始化工具箱只提供 ctx 公共命令。
- visualPython 使用 Python 语法树解析所选多行函数体，保留导入、类、TaskClass 和其它函数的原文。图形变化实时生成预览，显式“应用到代码”才替换函数体。任意源码编辑使旧图形基线失配时暂停应用，必须重新转换；拒绝不支持的语句、无效表达式、循环外 break/continue、未连接积木和未知图形类型，不丢弃源码后强行转换。
- 第一版不承诺任意 Python 无损互转：with、嵌套函数、循环 else、多 except/try-else、await/yield、多行表达式及 tab 缩进等保留在代码模式；复杂但受支持的单行表达式可保留为 Python 表达式积木。没有执行用户代码来做转换。已知 SDK 调用的参数按签名映射；非顺序命名参数等保留原表达式，避免改动求值顺序。
- 每个源文件布局保存在 _visual/<源路径>.json，含各函数的基线、生成预览、Blockly 布局和 pending 状态，随既有草稿/ZIP/版本保存。平时隐藏关联布局，孤立布局仍可见便于清理。重命名/删除源文件或文件夹同步处理布局；有布局时修改 Python 扩展名需先清除布局。只打开视图不会创建文件；已有源和布局均在文件数100、单文件512KiB、包4MiB边界内原子更新。
- 保存/导出/切文件前刷新图形快照，草稿允许保留未应用图形，编辑器发布按钮拒绝 pending 或坏元数据。源码冲突时仍可继续代码编辑；“保留代码，清除图形”只删除对应布局。此保护是编辑器工作流，既有后端发布 API 不新增图形语义校验；执行器仍只执行 Python。

验证：test:script-sdk 7项、test:visual 14项通过；后者使用真实 Blockly Workspace 保存/恢复，核对所有命令积木生成代码可由 CPython 编译、常规控制流 AST 等价、上传实际参数执行等价、参数求值顺序、初始化/非目标源码保护、CRLF、过期基线、未连接/非法积木、布局持久化及大小边界。生产前端 build 通过，仅保留原有大分块提示。

真实浏览器使用独立临时 Vite 配置和本地模拟草稿 API，与真实后端隔离。验证拖入并连接命令、编辑参数、生成并应用 Python、手写代码优先和重新转换、不支持 with 时保留原文、未应用图形拦发布、保存/重载恢复布局；应用后可到达被模拟端明确拒绝的发布入口，未调用真实发布。页面函数生成后将 pages 重命名 pages_new，导出 ZIP 验证布局同名迁移、pending 清零及 Python 编译；真实生产 ScriptManager.parseZip 在不连数据库的反射夹具中接受全部5个源码/布局文件。1280/1024/390布局检查通过，窄屏内部画布可滚动、页面无横向溢出；初始化渲染时发现的 Stack flexWrap DOM 属性提示已修正。

临时验收页和配置完成后删除，截图/导出ZIP/Java夹具仅留忽略目录 backend/out/visual-qa/；浏览器生成的隔离示例 ZIP 另在本机 Downloads。未修改后台账号、真实任务、发布脚本或手机，原 wrapper 修改和用户 PNG 保留、不提交。


## 24. 2026-10-20 按键精灵式普通视图替换积木界面

用户明确认为积木界面复杂，批准改为“选择命令、填写参数、插入逐行脚本”，本节替代第23节的交互与前端依赖方案。默认普通视图，另保留 Python 代码、原联想和完整内置命令文档；不再显示积木或分屏。

- ScriptCommandEditor 提供左侧分类/搜索命令、中间带行号与缩进的命令列表、右侧参数与说明。命令可插入当前行之后、插入控制结构的指定分支，支持同层上下移动、复制、删除；控制结构连同子命令整体操作。循环和条件有明确结束标记，固定次数使用 range 循环。
- ScriptCommandForm 提供文本、数字、布尔、空值、变量/表达式，文本无需引号；可选参数保持省略或显式设置，命令结果可写入变量。新命令点击插入，已有行可更新；保存、切文件或视图时自动提交已有行正在填写的参数。非法参数或尚未插入的新参数阻止离开/保存，提示先修正、插入或取消，避免静默丢失。
- 有效列表操作原子更新所选函数体和辅助元数据，自动同步 Python；没有执行用户代码来转换。手写 Python 后旧列表的源码基线失配时只读，须从当前 Python 重新读取。原有不支持语法范围及源码保留策略不变；代码模式可继续编辑复杂代码。
- scriptCommandList 复用已验证的 Python 解析/生成器与 SDK 清单，兼容旧 `_visual/<源路径>.json` 格式。旧未应用草稿须应用或重新读取；未连接旧草稿拒绝转换，不丢弃游离内容。原重命名、删除、ZIP、发布拦截与包大小限制继续适用。完整文档默认收起，通过顶部按钮展开，参数区自带当前命令帮助；窄屏命令库可折叠、参数区改为上下布局。
- 移除 Blockly、积木组件、媒体复制脚本及36个相关依赖包，只保留前端 Python 解析器；旧生成媒体可恢复归档到忽略目录 backend/out/visual-qa/retired-blockly-media。后端仍 JDK 零依赖，未改 APP、执行器运行协议或任何生产业务脚本。

验证：SDK清单7项、Python转换14项、命令编辑6项共27项通过，含真实 CPython 编译、AST/上传语义、旧元数据、字段精度、分支插入/整段复制/同层移动及源码覆盖保护；production build 通过，保留既有大分块提示。真实浏览器使用临时Vite配置将API整体替换为独立本地模拟草稿存储，验证循环内插入/复制/移动/删除、表单更新、保存及刷新恢复、非法数字阻止保存、新命令未插入保护、可选参数取消/重设、视图切换自动同步、手写Python基线保护和重新转换。1280/390宽度无页面横向溢出，390下编辑/保存和文档抽屉可用；最终桌面控制台无warning/error，截图仅留 backend/out/visual-qa/commands.jpg。

临时页面和配置验收后删除，不保存/发布真实脚本、不运行采集、上传或操作手机；仅构建前端供现有后端静态托管，无需重启后端或重装APP。用户既有wrapper修改和PNG保留、不提交。

## 2026-10-20 业务设备云端绑定

用户确认以业务管理云端绑定替代手机任务订阅：业务与设备多对多；未绑定保持在线等待，绑定后领取到期且账号获授权的任务；已完成一次性任务不因绑定重跑；解绑当前一轮继续完成，之后停止领取；跨业务子任务按自身业务绑定独立分配。

- 新表 crawler_business_device 仅存 business_id/device_id，双外键删除级联，启动幂等建表，初始为空；不自动把旧手机订阅或历史执行设备转为绑定。Biz.Devices/SetDevices 仅管理员可操作，数组校验、存在性检查及事务全量替换，绑定不替代账号任务授权。Biz.List 增加 boundDevices，前端业务页增加设备多选、搜索、状态与清空绑定。
- Task.DeviceSync 无需任务编号即可注册/保活，返回绑定的启用业务以及获授权到期任务编号。按 next_run_at/id 游标分页，依赖未完成不会阻塞后面的可执行项，跨业务子任务无需遍历其父业务。该接口不认领、不修改任务状态。Task.Pull 在采集复用前校验绑定；HTTP/WS 共用原子认领边界再次检查绑定、业务和设备启用及单设备串行；解绑不改变已认领任务的日志与结果回报。
- 安卓移除 taskIds 配置/界面和启动门槛，旧偏好不参与执行；每轮 DeviceSync 同步绑定并撤销解绑业务的规则，脚本版本仍约60秒刷新，新增绑定立即初始化。监听缓存作用域包含新协议标记、服务器、账号和设备名，升级不恢复旧订阅的监听；现有脚本文件和 captures 保留。网络暂故仍保留已知规则，运行中解绑在本轮任务结束后的同步时撤销。

验证：后端编译、前端生产构建、安卓 :app:assembleDebug --offline --no-daemon 通过。business_devices.py 44项使用影子Db+独立进程内存SQLite（入口核对隔离身份及类来源），覆盖权限/绑定/停用/重复认领/单设备串行/解绑完成/跨业务依赖/分页/保存回滚；原采集134项、旧只读Bootstrap27项通过。安卓启动16场景、脚本初始化12场景71项、HOOK通道135项及真实本机回环HTTP任务协议81项通过；这些不代表真实MySQL、手机或Vector联调。

真实浏览器使用临时Vite配置将Bizs的API完全替换为独立模拟存储，验证多选、保存重载、设备/账号搜索、空结果、清空解绑、失败保留弹窗；1280和390布局无页面横向溢出。修正MUI新版Stack样式及Checkbox输入属性引起的控制台提示，修正后重载无新增错误。临时入口和配置验收后删除，截图/隔离前端构建仅留忽略目录 backend/out/biz-device-qa/。

本轮未调用真实数据库API/测试、未修改真实业务绑定或任务数据、未重启运行后端、未安装APK；前端构建输出到隔离目录，未替换线上dist。启用本功能需要切换新版后端/前端并覆盖安装新版执行器，随后在业务管理手动绑定设备。原清空子任务未提交代码、其事故记录、wrapper修改和用户PNG均保留，不混入本次功能提交。
