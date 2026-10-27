# client-android · 爬虫执行器 APP

设备调试可在停止采集时独立开启，支持截图、层级 UI 树、页面操作、App 中转与本地视觉诊断。需要同步后端版本；权限、调试占用和完整协议见 [设备调试中转](../backend/docs/设备调试中转.md)。

任务查询使用后端分页；`CloudClient.childrenPage` 每页最多100项并返回游标，不累计所有子任务。实际派单继续沿 `DeviceSync` 的100条游标读取。契约见 [任务查询分页](../backend/docs/任务查询分页.md)。

任务进度WS及续期规则见 [任务进度与续期](../backend/docs/任务进度与续期.md)。新版按后端确认的动态租期执行，每5秒回复阶段及计数；主APK、后端与业务脚本需同步更新。

自研安卓执行器：内嵌 Python（Chaquopy），启动时恢复已缓存脚本的初始化规则 → 登录云端并预加载绑定业务的脚本 →
轮询拉任务（拉模式）→ 按脚本包能力（capabilities）检查无障碍 / HOOK → 执行 → 日志/结果回报。
**脚本在 /ui/ 发布；启动时及运行期间约每 60 秒检查更新，不必等待任务到期。领任务时也会再次比对版本。**

领取前先核对云端脚本可用性、完成初始化及能力检查，失败不认领、不消耗任务轮次；每次实际认领后清除这一批次所有业务的成功检查缓存，下一条重新核对云端，坏包仅在当前批次内缓存失败。任务执行固定使用此次检查过的版本。

目标应用冷启动时先在有时限的准备阶段等待HOOK和请求计数恢复可靠同步，再开放普通UI/深链动作。仅计量过期可使用准备启动；账号变化、计数丢失/未回放、额度及冷却保护继续生效。领取前恢复占用同一设备任务互斥，最长15秒，失败按目标应用至少退避30秒；没有可靠账号时仍需人工处理。

请求冷却按目标APP及账号绑定合并等待，同一等待只记录一次暂停、一次到期恢复。新版后端DeviceSync附带taskHints/bizTargets，APP凭本页提示在读RuntimeConfig、脚本预检和本地额度查询前跳过已知冷却目标；提示只用于省去检查，实际认领仍重新读取权威配置并复查额度/身份。全部已绑定目标都在冷却时暂停快速分页，独立设备心跳继续；每个目标约15秒复查一次策略，避免后台改策略或绑定后一直睡到原截止。混合APP仍检查其他目标，单纯冷却页不使用200ms快速轮询。换号用内存代次使等待失效，不逐候选读SQLite。

上述省查询需主APK和后端同步更新；旧后端无提示或提示缺失/冲突时保守回到原RuntimeConfig检查，不猜测任务目标。额外的领取前本地复查缩小额度变化与HTTP认领之间的窗口，不宣称本机计量与服务端数据库跨进程原子。隔离回归入口：`app/tests/run_task_cooldown_gate.py`、`run_task_discovery_hints.py`、`run_task_cooldown_integration.py`。

```bat
:: 构建（三个产物，含联调测试 App）
gradlew.bat assembleDebug
::  app/build/outputs/apk/debug/app-debug.apk      执行器 APP
::  xposed/build/outputs/apk/debug/xposed-debug.apk  HOOK 伴生模块（Vector 等现代 libxposed 框架用）
::  hook-fixture/build/outputs/apk/debug/hook-fixture-debug.apk  联调测试 App
```

构建前置：JDK 17 + Android SDK（`local.properties` 配 sdk.dir，已 gitignore）+
构建机 CPython（Chaquopy buildPython，`app/build.gradle.kts` 里按机器改）。
工程路径含中文时已用 `android.overridePathCheck=true` 放行（gradle.properties）。

## 执行器 APP 安装与配置

1. 安装 `app-debug.apk`，打开进入「配置」页：
   - 服务器地址（如 `http://192.168.1.10:8080`）
   - 账号/密码（**一机一号**：账号名默认即设备名；建议给每台设备建专用账号）
   - 设备名称（可空，缺省使用账号名；多台设备必须使用不同名称）
2. 「测试连接」→「保存配置」。默认在配置完整时直接启动前台服务并自动登录/注册在线，再独立准备无障碍、ROOT与Python；以后打开 APP，以及手机开机后首次解锁时，都会自动上线，无需再点状态页「启动执行器」。
3. 脚本项目在 /ui/ 脚本管理绑定业务；草稿不会下发，发布后执行器启动预加载或定时检查时更新。新项目包含 `init.py`、`app.py` 与 `pages/`，没有初始化文件的旧包仍兼容。
4. 手机连接后自动注册并保持在线。在云端「业务管理 → 绑定设备」选择执行设备；支持多对多绑定，并动态授予设备账号对应业务的执行权限，无需逐任务授权。手机不再订阅任务编号，旧配置里的任务编号不参与执行。未绑定时在线等待；绑定后领取该业务已启用、到期且依赖就绪的任务。解绑后当前一轮继续，下一轮停止；不同业务的子任务按自身业务绑定分配。绑定不会强制重跑已完成任务。

在线与可执行状态分开展示：只有登录且DeviceHeartbeat注册/心跳成功才显示在线，前台服务启动或登录成功本身不算在线。独立心跳约15秒一次，使用原会话，仅保活不扫描任务；待办发现单独使用DeviceSync。心跳不因ROOT、Python或长任务阻塞；临时网络故障保留会话重试，401后重新登录，明确拒绝时撤销旧规则。停止后取消在途心跳，迟到响应不能恢复在线。脚本所需能力未就绪时在认领前等待，不消耗任务执行轮次；运行中修改服务器/账号/密码/设备名会等待旧循环退出后重新连接。

「测试连接」使用 `Auth.CheckCredentials` 校验账号，不创建或踢掉运行中的会话；需同步更新后端。旧后端缺少此接口时明确报错，不回退调用 Login。单个候选任务的脚本缺失、停用或初始化错误会记录原因并继续检查其他任务；网络故障、会话失效和执行取消仍结束本批检查。

上线后另起后台线程扫描可启动应用，向平台同步应用名称和包名，之后约每60秒更新。在业务管理编辑业务，点击「从手机选择 APP」，选设备、搜索名称/包名后自动填入目标包名。使用现有MAIN/LAUNCHER可见范围，不新增QUERY_ALL_PACKAGES；无桌面入口的隐藏或系统应用可能不在列表内，包名仍可手动填写。扫描/上报失败不改变在线状态、不阻塞任务或心跳，设备停止后不再提交迟到扫描；仅上传名称/包名，不读取应用内部数据。

## 脚本启动初始化

`init.py` 与任务入口分开。初始化不依赖某个任务正在执行，适合声明常驻 URL 监听规则：

```python
HOOK = {
    "package": "com.xingin.xhs",
    "rules": [
        {"host": "", "path": "/api/sns/v10/search/notes", "maxBodyBytes": 2 * 1024 * 1024},
    ],
}

def initialize(ctx):
    ctx.log("启动配置已加载：" + ctx.getBizCode())
```

- `HOOK` 可省略或设为 `None`，保留旧版全流量模式；声明对象时脚本能力必须勾选 `hook`。`rules=[]` 明确关闭该目标的采集。
- `host` 空表示任意主机，非空时精确匹配（忽略大小写）；`path` 精确匹配 URL 的原始路径，区分大小写，不包含查询参数。单个目标合并后最多256条规则，`maxBodyBytes` 是1~20971520的整数（原始响应最多20 MiB）。未显式提高的规则仍沿用原值。
- `initialize(ctx)` 可省略，按当前执行器进程、业务与包版本执行；`ctx` 只提供 `log`、`getBizCode`。它不能执行抓取循环，15 秒未返回会阻止继续运行任务，直到旧初始化线程实际退出。
- `app.py` 继续导出 `TaskClass`，`BaseTask.setup/run/teardown` 仍按每次任务执行。

执行器每次轮询调用 `Task.DeviceSync`，注册/保活设备并获取绑定的已启用业务与该账号可执行的到期任务，不认领或修改任务状态。首次需要联网下载并初始化；之后重启先使用本地缓存，网络暂故保留已知规则，明确解绑或停用业务会撤销规则；包版本约每60秒检查，新增绑定立即初始化。监听缓存区分服务器、账号及设备名，升级时不会恢复旧订阅的监听；既有脚本和 `captures/` 不删除。后端的 `Task.Pull` 与 WS 调度均再次校验绑定，且同设备只执行一项任务。

规则保存在执行器私有目录，也通过回环通道同步到目标 APP 中的伴生模块；模块只在目标 APP 私有目录缓存规则，不把镜像或请求凭据写入这个缓存。目标 APP 重启可先加载自己的缓存，再约每 2 秒同步并回报规则版本。

使用新契约需同时更新执行器 APK 和 HOOK 伴生模块 APK，并发布包含 `init.py` 的完整脚本包。仓库示例变化不会直接改写云端已发布版本。初始化脚本指定目标时，`self.ui.launch_app(...)` 会在启动目标后等待模块确认规则，随后再继续页面操作；等待最多 15 秒，确认失败会报告原因。

APP 使用浅色控制台界面，底部提供设备概览、运行日志和执行配置。概览区分接收端监听、目标规则确认和最近流量；日志可搜索/筛选，支持清空当前显示及导出最近7天文件，配置按连接、执行轮询与保活分组，密码默认隐藏。

任务云端日志记录环境准备、上传开始/队列确认、每20个详情操作的统计及执行汇总；Python运行等待期间每15秒记录一次已耗时、剩余时间、已确认批次、详情数量及最近业务日志间隔。定时日志只说明等待线程仍在工作，不保证目标APP已取得新数据；确认批次按本轮recordKey去重。诊断回调不会延长原任务超时或改变成功/失败结果。

云端日志由每轮独立后台线程发送，业务回调只拆分入队；待发与在途共最多500行，保持单行2000字符、JSON8000字符、每批50行预算。失败保留重试并退避，每批发送最多2秒，任务收尾最多等待1.5秒；未送达/溢出写入本地诊断，不改变真实任务结果。收尾后晚到日志只留文件，不进入下一轮。

本地文件日志写入 APP 私有目录 `files/logs/executor-YYYY-MM-DD.log`，UTF-8、毫秒时间和线程信息，任务日志含 taskId/runCount。按设备本地日期每天一个文件，启动、跨日写入及导出时清理，仅保留当天和之前6个自然日；不清理采集文件或其他文件。运行日志页可通过系统文件选择器将最近7天打包保存为ZIP，不需要ROOT或存储权限。「清空显示」只清内存中的300条显示记录，后续日志继续出现，文件和云端任务日志保留。

文件后台串行写入，完整记录 Python/JVM 异常及导致异常的 cause 链；Python等待已超时后才返回的错误也会记录。未捕获异常先尝试落盘再交给原系统异常处理器。常见凭据字段脱敏，不主动记录任务参数、请求正文或完整深链。应用命令补充启动受理、前台确认、HOOK就绪、实际错误码和耗时，帮助区分深链失败原因。

云端日志仍只保留Python异常末尾16000字符，逐行上报；结果摘要仍采用最后非空行。单个云端日志事件最多保留约32000字符，超长事件明确标记并保留开头/末尾，按单行2000字符及HTTP JSON字段8000字符拆批。本地正常写盘不依赖云端日志成功，但文件日志未写队列最多4096条，磁盘慢或满时可能丢失，界面会提示写入异常，恢复后记录丢失数量；进程被系统直接杀死时队列末尾也可能未写完。已有历史中丢失的内容无法追补。

「配置」页提供五个默认开启的选项，升级前未保存过这些选项的设备也按开启处理：

- **打开 APP 自动启动执行器**：每个 APP 进程首次打开，或保存配置后，配置完整才启动。关闭后不再由打开 APP 或保存配置触发启动，仍可在状态页手动启动。服务运行或正在准备时不会重复启动；状态页「停止」也可取消准备，Activity 重建不会撤销用户的停止操作。
- **手机开机后自动启动执行器**：手机开机后首次解锁收到 `BOOT_COMPLETED` 时，读取配置并启动执行器。配置保存在解锁后才能访问的应用私有目录，锁屏未解锁期间不会执行任务。此选项独立于“打开 APP 自动启动执行器”。
- **ROOT 自动开启无障碍**：登录在线后独立检查无障碍，未连接时申请ROOT恢复服务。ROOT拒绝不影响在线与心跳；需要无障碍的业务在能力就绪前等待，纯HTTP任务仍可执行。没有ROOT或已手动授权时可关闭。
- **显示全局悬浮窗**：执行器运行时显示状态悬浮窗；首次使用需在状态页点击「授权悬浮窗」，在系统设置允许显示在其他应用上层。关闭并保存后隐藏，运行中修改也会生效。
- **ROOT 进程守护**：执行器启动后用已授权的 ROOT 启动独立守护，约每 2 秒检查执行器进程。进程意外退出后尝试恢复；关闭该选项并保存，或点击「停止」，都会关闭守护。状态页展示守护启动或授权失败的状态。

配置可先保存后补齐；缺少服务器地址或账号时，状态页会提示补充配置，不会自动启动。无需任务编号，未绑定业务也可启动并注册在线。
开机启动前需至少打开 APP 一次并保存配置；使用ROOT能力需另完成首次ROOT授权，但不阻止设备上线。在HyperOS等系统中，还需在系统应用设置允许本APP后台自启动，并按需要放行后台运行限制。系统“强行停止”APP后不会再向它发送开机广播，需先手动打开一次才能恢复。
服务器地址应填写手机可访问的局域网地址；`adb reverse` 依赖 USB 调试连接，断开 USB 或手机重启后映射会消失，`http://127.0.0.1:8080` 无法用于独立开机运行。
自动启动只会启动执行器；小红书由实际任务脚本按需打开。

### 全局悬浮窗与进程恢复

悬浮窗默认显示小气泡，展示阶段和本轮解析数量；点击展开详情，拖动气泡或标题后自动吸附左右边缘。详情区可滚动，标题及「打开 APP / 停止采集」按钮固定，横竖屏切换后自动调整到可用区域。停止操作同时关闭进程守护。悬浮窗权限被拒绝时，仍可从 APP 内启动和停止执行器。悬浮窗选项独立于 ROOT 守护。

展开详情显示任务编号、轮次、级别、业务和脚本版本、运行耗时、阶段、最近有效进展、滑动/解析次数、确认上传/已采复用批次及详情新增/复用数量。最近有效进展只随计数增长或确认回执更新，普通日志和阶段变化不会刷新它；「状态确认窗口」是任务进度 WS 的已确认时限，不是任务完成倒计时。没有可靠总量时不推算完成百分比。

能力状态每2秒在后台采样，显示无障碍、ROOT、HOOK接收与目标规则、缓冲/丢弃数、云端日志待发数、文件日志状态及当前账号当日请求额度/冷却原因。目标变化或采样超过10秒时显示待刷新；未知值不当作0或就绪。最近日志和最近异常分别保留简短脱敏摘要，后续普通日志不会覆盖异常；「清空显示」同时清除这两项摘要，完整文件日志继续保留。成功/失败总计仅指本次进程启动。

ROOT 守护用于恢复进程意外退出，需要 ROOT 管理器允许执行器运行 `su`。它按约 2 秒间隔检查，实际恢复时间还包含系统启动服务及恢复无障碍所需时间。手动停止表示不再恢复，需重新启动执行器才开启守护；关闭守护选项也会停止恢复。未授权 ROOT 或守护启动失败时，前台服务仍使用 Android 的 `START_STICKY` 机制请求系统恢复，恢复时机由系统决定，无法保证立即重启。

守护同时检测主进程 PID 变化，避免无障碍先重建进程、任务服务仍在等待系统恢复时漏报。连续崩溃采用 2/4/8/16/30 秒退避。服务恢复后继续领取到期任务；进程终止时内存中的 Python 脚本不能续跑，已认领任务仍由云端超时规则处理。

已在小米 13 / Android 16 / KernelSU 真机上验证：强行停止 APP 后，独立 ROOT 守护在约 1.6 秒内重新拉起前台服务，无障碍和 HOOK 接收通道恢复；主动停止后守护退出，再结束 APP 也不重启。这个时间是该设备当次实测结果。

系统设置中的「强行停止」、撤销权限和厂商后台清理与普通进程退出行为不同，可能影响自启动、无障碍及后台启动权限，不能保证自动恢复；必要时手动打开 APP 并检查状态页。ROOT 守护不会替代开机广播，手机重启后的启动仍由「手机开机后自动启动执行器」选项控制。

Android 14 及以上按持续自动化执行器用途声明并明确启用 `specialUse` 前台服务，较旧系统使用 `dataSync`。
Android 15 禁止开机广播启动 `dataSync` 服务，因此开机启动时不能沿用默认的混合服务类型；参考 [Android 官方开机服务限制](https://developer.android.com/about/versions/15/behavior-changes-15#fgs-boot-completed) 与 [specialUse 类型要求](https://developer.android.com/develop/background-work/services/fgs/service-types#special-use)。

首次由执行器启动小红书时，HyperOS 可能弹出“爬虫执行器想要打开小红书”的系统提示；需在设备上选择允许，脚本才能继续打开目标页面。
后台任务还需要该系统的“后台弹出界面”权限；仅允许首次打开 App，仍可能导致后续笔记/用户 deeplink 被系统拦截，表现为启动调用已返回但页面没有切换。应在执行器的应用权限设置中允许后台打开界面，再确认目标页面实际出现。
如果为排错强制停止执行器 APP，本设备的系统可能清除其无障碍服务启用状态；重新打开 APP 后，默认自动尝试用 ROOT 恢复。以“无障碍服务已连接”为准，不只看系统设置中的开关状态。

## 能力服务（脚本包按需声明）

| capabilities | 能力 | 设备要求 | 脚本用法 |
|---|---|---|---|
| （空） | 纯 HTTP | 无 | `requests`（已内置 pip 包） |
| `accessibility` | 无障碍 UI 自动化 | 启动前默认用 ROOT 开启；也可在系统设置手动开启，或点击状态页「ROOT 开启无障碍」 | `self.ui.click_text("登录")` 等 |
| `hook` | OkHttp 流量镜像 | root + Zygisk + Vector，安装伴生模块并勾选目标 App（见下） | `json.loads(self.hook.wait("api.xxx.com", "/login", 30))` |

脚本包声明了能力而设备不就绪 → 任务判失败并写明原因；脚本内访问未就绪能力对象会抛可读错误。

已 ROOT 的设备默认在启动执行器前自动开启无障碍，也可在状态页单独点击「ROOT 开启无障碍」。首次使用需在 Magisk/KernelSU 等 ROOT 管理器的授权弹窗中允许本 APP；程序无法替代首次 ROOT 授权。
该操作在后台申请 `su`，读取本 APP 所在 Android 用户的无障碍服务列表，保留其他服务后加入本 APP，
再开启无障碍总开关；不会给 APP 永久授予 `WRITE_SECURE_SETTINGS`。
ROOT 请求最多等待 20 秒，设置写入并核对后再等待 10 秒实际连接；只有服务真正连接才显示成功。
ROOT 命令还会在写设置前检查请求有效期，超时后才放行的授权不会继续修改设置。
授权拒绝、授权超时、设置写入失败和设置已写入但服务未连接会分别在状态页和日志显示原因。后者仍需检查系统无障碍设置及厂商限制。
自动开启无障碍失败时，本次不会启动执行器；手动授权后可重试，或关闭「启动前用 ROOT 自动开启无障碍」后运行无需该能力的任务。

**UiBridge（`self.ui`）**：`click_text / click_id / click_desc`、`tap(x, y)`（屏幕像素坐标）、`set_text_by_id / set_text_by_text`、
`wait_text / wait_gone_text`、`scroll_down / scroll_up`、`back / home`、`dump()`（可见节点 JSON）、
`screenshot()`（PNG 落盘，Android 11+，返回路径）；另有 `launch_app(package_name)` 启动已安装应用的桌面入口、
`open_xhs_deeplink(url)` 打开小红书笔记或用户主页、`foreground_package()` 读取当前无障碍活动窗口的包名。
例如 `self.ui.launch_app("com.xingin.xhs")` 和
`self.ui.open_xhs_deeplink("xhsdiscover://item/0123456789abcdef")`。Deep Link 实际传入时 ID 仅允许英文字母、数字、`_`、`-`，
长度不超过 128；只允许 `item` 与 `user` 两种路径，且 Intent 被限定到 `com.xingin.xhs`。
前两个方法在找不到可启动页面或目标 App 拒绝时返回 `false`，调用成功仅表示系统接受启动请求；
脚本仍应通过 `foreground_package()` 和页面节点确认真正到达目标页。窗口切换期间包名可能为空。

**HookBridge（`self.hook`）**：`wait(host, path, timeout_seconds)`（阻塞等一条匹配镜像，消费掉）、
`latest()`（只看不清）、`clear()`（任务开始丢弃旧流量）、`stats()`、`await_ready(timeout_seconds=15)`。
声明初始化目标后，读取/清理仅针对该目标，不会清掉其他 APP 的缓冲；`wait` 会确认当前规则版本。
`stats` 包含目标规则确认、丢弃计数等诊断；声明目标 APP 后，`buffered` / `dropped` 与 `poll` / `clear` 使用同一目标范围，其他 APP 的残留流量不影响本任务结束判断。未声明目标的旧包维持原有全局缓冲访问和统计方式。
镜像 JSON：`{app, ts, request:{method,url,headers,body}, response:{status,headers,body}}`。

**派生下级任务**：跟任务或一级任务的脚本中调用
`self.spawn_child("详情页", params={"url": url})`，返回云端新任务 id；可用
`biz_code="other"` 选择其他业务，`interval_seconds=10` 设置周期。执行器会继续轮询
一级和二级子任务；二级任务不能再派生。`params` 必须是 Python `dict`。

### 任务查询、详情任务与消息队列（`self.tasks`）

这些内置接口只在任务有效期间提供，不需要额外 capabilities。账号、设备、当前任务编号和执行轮次由原生执行器固定，
业务脚本不会获得平台 token 或 HTTP 客户端。`init.py` 仍没有任务云接口；页面类可使用 `self.task.tasks`。

```python
# 按业务查询当前账号有权执行的任务；level=None 为全部级别，0/1/2 分别筛选。
page = self.tasks.list(biz_code="xhs_sofa", level=1, status="pending", cursor=0, limit=100)
for row in self.tasks.iter(biz_code="xhs_sofa", level=2):
    self.log("任务编号：" + str(row.get("taskId", row.get("id"))))

# 当前任务为一级时，可直接创建其二级详情任务；后端自动写入 params.detail_id。
detail = self.tasks.create_detail("note-123", params={"url": "https://example.com/note-123"}, source_word="沙发")

# 所有层级都能上传；record_key 必须由业务生成并在重试时保持稳定。
receipt = self.tasks.upload({"id": "note-123", "title": "示例"},
    resource_id="note-123", record_key="note-123:revision-1", source_word="沙发",
    source_url="https://api.example.com/v1/note/detail?id=note-123")
```

如果直接上传 HOOK 正文，改用下面的写法：按同一次拦截事件的 URL 分队列，并只上传它的 JSON 响应正文。

```python
capture = self.hook.poll("api.example.com", "/v1/note/detail", timeout=3)
if capture is not None:
    receipt = self.tasks.upload_capture(capture,
        resource_id="note-123", record_key="note-123:revision-1", source_word="沙发")
```

| 方法 | 返回值与约束 |
|---|---|
| `list(biz_code="", level=None, status="", cursor=0, limit=100)` | 一页 `{items,nextCursor,hasMore}`；空业务编码使用当前业务，`status` 支持空/pending/running/success/fail；每页 1~100 条 |
| `iter(...)` | 使用与 `list` 相同的筛选参数，逐页 yield 各任务；检测游标停滞，不能用“空列表成功”掩盖接口错误 |
| `create_detail(detail_id, parent_id=None, biz_code="", name="", params=None, source_word="")` | 返回 `taskId/created/duplicate/detailId/level/requestedLevel/parentTaskId/collected/scheduled`；空业务编码继承上级业务，跟任务默认创建直属一级，一级默认创建自己的二级；跟任务显式指定自己的一级子任务仍兼容二级创建；新任务等待来源轮次成功，二级不能再创建；按业务配置复用资源并增加来源，或同父级/业务/详情 ID 幂等 |
| `upload(data, *, record_key, resource_id="", source_word="", source_url="")` | 按业务原样提交 `dict/list`，由后端发布到 RabbitMQ 并确认；业务的资源去重策略决定是否要求 `resource_id`。URL 队列模式要求本条记录的来源 URL，固定模式的旧调用可省略；`record_key` 必填且重试不能更换 |
| `upload_capture(capture, *, record_key, resource_id="", source_word="", source_url="")` | 从同一次 HOOK 事件取 `request.url` 和 JSON `response.body`；只上传正文对象/数组，不把请求头或响应头一起发送。省略、截断或非 JSON 正文会报错；显式来源 URL 与事件的规范接口地址不一致会报错 |

`params` 必须是字典，与后端自动写入的 `detail_id` 合并后的 JSON 不超过 4000 字；`params.detail_id` 若显式提供必须与方法参数一致。
`requestedLevel` 固定为 2；新建任务的 `level` 为 2。若资源已由根任务或一级任务采集，返回原任务的实际 `level=0/1`，
以及 `collected=True/duplicate=True/scheduled=False`，不会重新创建详情任务。原任务已删除时，采集标记仍保留，返回的历史 `taskId` 不保证仍可查询。
上传 JSON 的 UTF-8 大小最多20 MiB（20,971,520字节），拒绝 NaN/Infinity 和不可 JSON 序列化的对象。只有上传接口的表单传输预算扩大到64 MiB，为URL编码预留余量，不能因此上传64 MiB业务数据。`source_word` 是业务传入的来源词，
不会由执行器猜测或从账号配置中提取。`BaseTask` 同时提供初始元数据 `run_count/level/parent_task_id`；改变 Python 属性不会改变原生绑定的执行身份。
旧后端缺少 `runCount` 时新写接口会明确失败，不会猜测执行轮次为 1。

`source_url` 对应 HTTP 字段 `sourceUrl`，最多4096字、仅限 HTTP(S) 且不允许控制字符。来源冲突检查比较小写域名、非默认端口和原始路径，忽略协议、查询参数及片段，不解码百分号编码。自定义处理数据时，应传该条结果对应的来源；优先保存 `poll` 返回的同一个事件并调用 `upload_capture`，不要上传时重新读取 `latest()` 猜 URL。`upload` 按传入数据原样发送；要只发响应正文时使用 `upload_capture`。

管理员可在「采集调度」选择固定路由（默认 `queueMode=fixed`），或按 APP / 接口自动命名（`queueMode=url`）。新自动投递从业务 `targetApp` 包名生成持久 direct 交换机，从接口 URL 生成持久、非独占、非自动删除的队列，以队列名为 binding key 绑定并发布；忽略原固定 exchange/routingKey。包名的特殊字符同样转成 `_`，如 `com.xingin.xhs` → `com_xingin_xhs`。业务必须配置 targetApp，RabbitMQ 账号需有交换机和队列声明、绑定及发布权限；声明、绑定或确认失败会报错。连接测试只检查认证和确认通道，不创建或绑定对象。

默认空环境前缀的结构示例：

```text
APP com.xingin.xhs
└─ Exchange com_xingin_xhs（durable direct）
   └─ binding key = api_example_com_v1_detail
      └─ Queue api_example_com_v1_detail（durable）
```

队列不拼 APP 包名：同一接口共用队列，多个 APP 交换机都可绑定到该队列，消息中的 `targetApp` 标识来源 APP。

URL 队列名由小写域名、非默认端口及原始路径生成，忽略协议、查询参数和片段；`. /` 等非字母数字字符转成 `_`，连续 `_` 合并、首尾 `_` 删除，百分号编码不解码。可选全局环境前缀最多64位 ASCII 字母、数字或 `_`，只影响接口队列，不影响 APP 交换机，自动以 `_` 分隔。例如 `https://api.example.com/v1/detail?id=123` 对应 `api_example_com_v1_detail`，环境前缀 `prod` 或 `prod_` 对应 `prod_api_example_com_v1_detail`；前缀归一化发生在超长摘要计算前，长名也一致。超过255位时截短并附16位哈希；普通名称不自动附哈希，`a-b` 与 `a/b` 等来源可能归一成同名并共用队列，可用消息中的 `sourceEndpoint` 区分，协议/查询参数不同也会共用队列。同一配置不能为不同来源单独设置前缀；这不会改变资源 ID 去重规则。

RabbitMQ 未配置、连接失败或未获确认时上传抛错，执行器不会把未确认的数据报告为成功，也不会自动重试创建/上传。
超时或断连不能证明后端没有完成副作用，业务重试应保留同一个 `record_key` 并遵循后端去重策略。
生产者收到 broker 确认不代表消费者已经处理完成；这些方法不承诺端到端恰好一次。
返回 `confirmed=True` 表示该记录已确认；资源已采集时可能返回 `duplicate=True/skipped=True/reason="already_collected"`，
这表示只关联来源，没有发布新消息，不能当成本次产生了新的 MQ 确认。
回执另有 `exchangeName`、`queueName` 表示此次或既有投递的交换机与目的队列；默认交换机名为空，固定非默认 exchange 无法推断队列名、或没有历史投递的复用结果也可能为空。回执不返回原始来源 URL；MQ 消息只附规范后的 `sourceEndpoint` 和不含凭据的完整路由快照。同 recordKey 重试沿用原交换机/队列/绑定；旧快照走默认交换机时继续原路线，不自动迁移到新 APP 交换机。

任务云请求使用当前任务剩余时间限制连接/读取，取消时断开连接，并在返回前再次检查任务生命周期。
任务运行中原生命令遇到请求冷却时，脚本工作线程分片等待后继续检查；休息计入原任务总超时，停止或超时会退出等待。
Android 主线程回调仅拒绝当前受限动作，不在主线程休息。日额度用尽、未选择真实账号或计数未可靠同步会结束本轮任务。
任务列表只返回后端核验授权后的任务。原有 `spawn_child` 契约继续兼容。

脚本超时后执行器会回报失败，并等待旧 Python 线程自行退出才领取下一任务。
Chaquopy 线程不能安全强杀，长循环应定期检查 `self.timeout_reached()` 并及时结束。

### 内置应用命令（`self.app`）

应用命令由执行器中的 Java `AppCommands` 实现，Python 通过 `BaseTask.app` 调用，无需在脚本中拼接 shell 命令，
也不需要额外声明 capabilities。该对象只提供给正在执行的任务，`init.py` 初始化上下文仍只有 `getBizCode/log`。
可在页面类通过 `self.task.app` 使用同一个对象。缓存 `self.app` 不会延长权限：每次原生调用仍检查任务是否已取消或超时。

```python
from base_task import BaseTask

class AppTask(BaseTask):
    def run(self):
        package = "com.xingin.xhs"
        if not self.app.is_installed(package):
            raise RuntimeError("尚未安装小红书")
        result = self.app.open(package, timeout=15)
        if not result["foregroundConfirmed"]:
            raise RuntimeError("打开请求已接受，但尚未确认小红书进入前台")
        self.log(self.app.info(package))
        return {"package": self.app.foreground_package()}

TaskClass = AppTask
```

| Python 方法 | 默认超时 | 返回值与行为 |
|---|---|---|
| `open(package_name, timeout=15)` | 15 秒 | 自动选择 ROOT 命令或普通 Intent 打开桌面入口；返回状态字典，包括 `launchMethod`、`requestAccepted`、`foregroundConfirmed`、`hookReady` |
| `stop(package_name, timeout=10)` | 10 秒 | ROOT 强停指定应用；成功返回 `stoppedConfirmed` 和 `evidence="packageStoppedFlag"`；保留应用数据 |
| `restart(package_name, timeout=20)` | 20 秒 | 在同一个总超时内先强停，再打开；返回前台和 HOOK 确认状态 |
| `is_installed(package_name)` | — | 返回当前 Android 用户下是否已安装的布尔值 |
| `foreground_package()` | — | 返回无障碍活动窗口包名；未连接或窗口不确定时返回空字符串 |
| `wait_foreground(package_name, timeout=15)` | 15 秒 | 等待指定应用进入无障碍活动窗口，超时返回 `False` |
| `info(package_name)` | — | 返回应用信息字典；未安装时正常返回 `installed=False` |

`open/stop/restart/info` 返回的字典都包含 `ok/code/message/package`。
有超时参数的方法接受 1~120 秒；重启的停止和打开共用同一个总预算。
原生返回 `ok=False` 时 Python 会抛出包含错误码与原因的 `RuntimeError`，不可把它当作成功字典继续执行。
原生异常与任务取消同样会向脚本传播。

APP 进程启动时在后台检查一次 ROOT（最多20秒），把结果记为本进程的 ROOT/普通模式；
打开应用、深链和重启的打开阶段直接读取这个标记，不再逐次执行 ROOT 检查。进程退出后重新启动才重新判断，
屏幕旋转或 Activity 重建不重查；已有 ROOT 开启无障碍的真实授权成功也会更新标记。
ROOT 模式运行固定的 `am start -W`；普通模式沿用原来的无障碍服务/Context Intent 启动，无需修改 Python 脚本。
执行器在领任务前等待启动检查完成；ROOT 不可用、拒绝或检查超时只决定普通模式，不额外阻止任务启动。
兼容入口 `self.ui.launch_app` 和 `self.ui.open_xhs_deeplink` 也使用相同策略并继续返回布尔值。
结果新增 `launchMethod="ROOT"/"INTENT"`；普通启动附 `rootFallbackReason` 原因码，不记录链接或命令原始输出。
ROOT 启动须返回明确接受状态，之后仍独立确认前台和 HOOK；命令发出后若失败或超时，不再补发 Intent，避免重复启动。
启动检查没有操作应用的副作用；应用命令继续服从任务取消及总超时，启动授权过期后守卫拒绝新命令。
ROOT 管理器首次授权仍需用户允许；普通启动仍可能受厂商后台拉起限制，ROOT 也不自动授予无障碍、截图或目标应用权限。

`requestAccepted=True` 表示 Android 已接受启动请求；只有 `foregroundConfirmed=True` 才说明无障碍活动窗口确认了目标包名，
这仍不能代替页面节点检查。前台确认需要无障碍已连接；厂商后台打开界面限制仍会影响实际结果。
初始化配置了 HOOK 目标时，打开该目标还会等待规则确认，并通过 `hookReady` 报告；未配置相应目标时该字段为 `None`。
规则确认不是目标接口已收到实际镜像的证据。

`stop/restart` 需要 ROOT 授权，且保护执行器自身与关键系统包。
`stoppedConfirmed=True` 的证据是系统记录的强停标志，不保证共享 UID 或厂商系统行为下所有相关 PID 都永久消失。
该接口只接受应用包名，不提供任意 shell 命令入口。原有 `self.ui.launch_app(...)` 等方法继续兼容。

APP 内部的 Java 代码也可使用同一原生对象，例如在任务的后台线程中调用：

```java
AppCommands commands = (AppCommands) runContext.getApp();
String resultJson = commands.openApp("com.xingin.xhs", 15);
// commands.stopApp(packageName, 10);
// commands.restartApp(packageName, 20);
```

Python 脚本入口仍是 `TaskClass`；上述 Java 示例供 APP 源码调用。停止成功会使旧进程的 HOOK 确认失效，
重启后须重新收到确认；初始化拦截规则不受影响。重启前会检查桌面入口，不会先停止已知无法启动的应用。

`self.app.open_url(package_name, url, timeout=15)` 对应 Java `openUrl`，用指定包处理 HTTP(S) 或自定义深链；
不支持 file/content/intent/javascript 等入口，不接受 URL 凭据或控制字符。结果仍区分请求接受、前台与 HOOK 确认，
`businessPageConfirmed=False`：进入前台不等于已经打开正确笔记/用户页，业务脚本须检查目标页面。

ROOT/Intent 自动选择的本地回归：`python -X utf8 app/tests/run_app_commands.py`（在 client-android/ 执行）。
已授权 ROOT 的真机可用 Instrumentation 参数 `-e requireRootLaunch true` 额外检查各次打开确实选择 ROOT；
该测试会停止并重新打开指定目标，只在确认当前没有运行任务后使用。

### Python 与原生无障碍的分工

业务流程、条件判断、数据解析和页面组合都可以写在 Python；不需要为每条流程编译 APP。
Android 的无障碍服务必须由 APP 注册和运行，截图、触屏、控件树等系统调用由 Java/Kotlin 桥接，Python 使用 `self.ui` 调用。
脚本包仍需声明 `accessibility`，并确保系统服务实际已连接。Python 不能靠导入一个普通包替代 Android 服务授权和生命周期。

### 控件选择器与真实触屏

```python
field = self.ui.wait_for({"editable": True, "enabled": True}, timeout=10)
if field is None:
    raise RuntimeError("输入框未出现")
self.ui.set_text({"editable": True, "enabled": True}, "沙发")
self.ui.click_center({"text": "搜索", "enabled": True}, jitter_px=3)
self.sleep(0.5)  # 原生分段等待，任务取消/超时立即退出
```

| 新方法 | 行为 |
|---|---|
| `ui.find_all(selector)` | 返回匹配节点字典列表，含文字、ID、描述、类型、editable/enabled/selected/visible 与数字 bounds |
| `ui.wait_for(selector, timeout=10)` | 等待第一个匹配节点；超时返回 None，0 秒立即查询一次，范围 0~120 秒 |
| `ui.set_text(selector, value, index=0)` | 向选中的可编辑控件输入；不误选同 ID 的普通按钮 |
| `ui.click_center(selector, index=0, jitter_px=3)` | 在控件实际可见区域中点附近注入触屏手势 |
| `ui.tap(x, y, jitter_px=3)` | 坐标点击；基础坐标越界返回 False |
| `ui.swipe(x1, y1, x2, y2, duration_ms=300, jitter_px=3)` | 注入滑动，起终点及中间控制点小幅随机变化，裁剪到屏幕内 |
| `ui.long_press(x, y, duration_ms=600, jitter_px=3)` | 注入静止的长按，不额外拖动 |
| `ui.scroll_down(jitter_px=3)` / `scroll_up(jitter_px=3)` | 选择可见纵向容器后用真实滑动，无法定位容器时在屏幕中部滑动 |
| `self.sleep(seconds)` | 0~3600 秒可中断等待；不超过任务自身有效期 |
| `hook.poll(host="", path="", timeout=3)` | 返回解析后的镜像字典，正常超时返回 None；0 秒即时尝试，原 `wait` 的 JSON 字符串/超时抛错语义不变 |

选择器字段为 `text`、`text_contains`、`id`、`desc`、`desc_contains`、`class_name`、
`editable`、`enabled`、`selected`、`clickable`、`visible`，多条件按 AND 匹配；未知字段或类型错误会报错。
字符串字段精确匹配，只有 `*_contains` 为包含；布尔字段传 Python True/False。
节点 `bounds` 是 `{left,top,right,bottom}`，右/下边界不包含；原 `dump()` 仍为 JSON 字符串、旧 bounds 文本兼容，并增加 `bounds_px`。
查询有界为最多 2000 节点、25 层、400 个结果，不承诺导出无限长列表的所有内容。

旧 `click_text/id/desc`、`tap`、上下滚动也已切换到 `dispatchGesture`，不再直接调用控件 ACTION_CLICK/ACTION_SCROLL。
这里的真实点击指系统注入的触屏事件，不是物理手指；完成回调只说明手势完成，脚本仍须检查页面结果。
默认偏移半径 3 像素，可在有 `jitter_px` 的方法中设为 0；滑动此时为直线。半径范围 0~64 像素，时长 1~10000 毫秒。
控件点击会与屏幕及可见祖先区域相交，偏移不会越过这个矩形范围；输入仍使用无障碍 ACTION_SET_TEXT。
UI/HOOK 对象即便被脚本缓存，也在每次调用/等待检查任务有效期。已交给 Android 的单次手势可能完成，取消后不再发送后续动作。
这些原生方法须在后台任务线程调用，也可由 Java 直接调用公开方法；UiBridge 保留现有 snake_case 名称和旧重载。

### 本地识图与中文 OCR（`self.vision`）

```python
hit = self.vision.find_image("images/search.json", threshold=0.95)
if hit:
    self.vision.click_image("images/search.json", threshold=0.95, jitter_px=3)
words = self.vision.ocr()
label = self.vision.find_text("搜索", contains=False)
self.vision.click_text("搜索", contains=False, jitter_px=3)
```

| 方法 | 返回/行为 |
|---|---|
| `find_image(template, threshold=0.9, region=None, screenshot_path=None)` | 同尺寸模板匹配；匹配返回 x/y、bounds、score、完整图像 width/height；未找到返回 None |
| `click_image(template, threshold=0.9, region=None, jitter_px=3)` | 新截屏找图后，在匹配区域内真实点击；未命中不点击并返回 False |
| `ocr(screenshot_path=None, region=None)` | 离线识别中文与 Latin；返回全文、完整图像尺寸和 blocks/lines/elements 文字框 |
| `find_text(text, contains=False, index=0, region=None, screenshot_path=None)` | OCR 找文字，优先词框，返回 text/x/y/bounds 或 None；跳过无坐标结果 |
| `click_text(text, contains=False, index=0, region=None, jitter_px=3)` | 新截屏 OCR 后在对应文字框内真实点击，未命中不点击 |

OCR 使用随 APK 打包的 [ML Kit 中文模型](https://developers.google.com/ml-kit/vision/text-recognition/v2/android)，
官方中文识别器同时支持 [Chinese 与 Latin](https://developers.google.com/android/reference/com/google/mlkit/vision/text/chinese/ChineseTextRecognizerOptions)。
设备识别不调用云端、不使用账号 Key；首次初始化与设备负载影响耗时，单次识图/OCR 总预算 15 秒。
本能力没有新增脚本 capability：识别已有私有图片不需无障碍；省略 screenshot_path 自动截屏或点击时，需要 `accessibility` 且服务已连接。
自动生成的截图会清理；显式传入的图片不删除。图片路径可为设备绝对路径，或相对当前任务版本目录。

模板匹配当前为单尺度 RGB 像素相似度，支持 PNG 透明遮罩；分数是相似度，不是识别置信概率。
应使用包含主体边缘/纹理的紧凑模板，纯色/低信息模板会被拒绝；主题、DPI、缩放变化需重新裁剪或调整模板。
算法以探针筛选候选后验证全部有效像素，近似匹配可能因筛选漏检，不保证找到所有阈值以上候选。
`region` 为完整图像坐标内 `{left,top,right,bottom}`；截屏最多 800 万像素、模板最多 100 万像素、单文件最多 32 MiB，
超出时间或比较预算会明确报错，建议缩小 region。OCR 文字及框有误差，应优先用无障碍控件，无法取节点时再用视觉定位。

当前云端脚本仓库只下发 UTF-8 文件，不直接上传二进制 PNG。可将模板作为 `images/search.json`：

```json
{"image_base64":"PNG文件字节的标准Base64字符串"}
```

JSON 文件不超过仓库单文件 512 KiB；`find_image` 自动解码 PNG 并按内容指纹缓存到本任务版本目录 `.vision-templates/`。
也支持直接传已经落在手机上的 PNG 路径。图像/OCR结果只返回给当前脚本，是否保存或上报由脚本决定。

## HOOK 伴生模块（:xposed）部署

模块用 libxposed API 102（编译依赖 `io.github.libxposed:api:102.0.0`），需支持该 API 的框架（如 Vector）；旧版 LSPosed 1.x 不作为兼容目标。
hook 点为目标 App 的 `okhttp3.OkHttpClient$Builder.build()`——注入镜像拦截器，
把经此构建器发出的 OkHttp3/4 请求/响应镜像到执行器回环通道（127.0.0.1:9517）。

镜像和报活的 `app` 固定为进程首个包的 `ApplicationInfo.packageName`；后续加载的共享包（例如 MIUI 内容识别服务）不会改写来源。子进程名中的 `:suffix` 保留在模块诊断日志，来源包仍是所属 App。无设备回归可在本目录运行 `python -X utf8 xposed/tests/run_host_identity.py`，验证共享包加载后来源、报活和小红书定向正文规则保持一致；该检查使用本机 Gradle 缓存的 `org.json` JAR，不下载依赖，也不替代 Vector 实际注入验证。

1. 目标设备安装 Magisk 或 KernelSU，启用 Zygisk 环境，并从 [Vector 官方仓库](https://github.com/JingMatrix/Vector)安装系统模块后重启
2. 安装 `xposed-debug.apk` → Vector 管理器启用本模块 → 作用域勾选目标 App → 重启目标 App
3. 执行器 APP 保持运行（HOOK 通道随之启动）；目标 App 发起 OkHttp 请求后，在脚本 `self.hook` 验证是否收到镜像

限制：Cronet、裸 socket、混淆改名后的 OkHttp 不在覆盖范围；只挂载加载时发现的构建器，动态类加载或挂载前已创建的客户端仍可能漏抓。规则确认说明构建器 hook 已注册且规则版本一致，实际正文仍须按镜像内容验证。

有初始化规则时，在读取 headers/body 前按 host/path 过滤，并按规则大小镜像；仅命中的 JSON 响应允许读取未知长度正文。未声明规则的旧包仍保留原来 64 KiB 默认上限，以及小红书六条 JSON 接口的 2 MiB 兼容规则。超限或读取不完整以 `bodyOmitted/bodyOmittedReason` 标记，不能当完整 JSON 解析。请求体只读取确认可重复使用的内存类型。

发送在后台有界排队，每条失败最多尝试 3 次，使用固定 id 在接收侧去重；短暂重启可重试，长时间停机、队列满或超出字节预算仍可能丢弃，不承诺零丢失。没有把原始镜像持久化到磁盘。响应快照仍位于目标请求链路中，遵循原请求超时，缓慢响应可能延迟目标 APP，需按版本实测。

### 没有 root 环境时怎么调试脚本？

用 adb 反向端口模拟模块推流量（执行器 APP 运行中）：

```bash
adb -s <设备序列号> forward tcp:19517 tcp:9517
curl -X POST http://127.0.0.1:19517/hook -H "Content-Type: application/json" \
  --data-raw '{"type":"req","app":"com.demo","ts":1,\
"request":{"method":"POST","url":"https://api.example.com/v1/login","headers":{},"body":"{}"},\
"response":{"status":200,"message":"OK","headers":{},"body":"{\"token\":\"abc\"}"}}'
```

### 测试 App 联调真实注入

`hook-fixture` 是独立测试 APK，包名 `com.crawler.hookfixture`。它通过 OkHttp 4.12.0
请求电脑上的本地服务，并完整读取响应体，方便验证从 Vector 注入到执行器收到镜像的
全链路。该 APK 不需要云端账号。

1. 在电脑运行 `python hook-fixture/tools/probe_server.py`，提供只监听 `127.0.0.1:8099` 的测试响应。
2. 对 **MuMu 实例 `127.0.0.1:16384`** 建立端口映射：
   `adb -s 127.0.0.1:16384 reverse tcp:8099 tcp:8099`；可用
   `adb -s 127.0.0.1:16384 reverse --list` 确认。设备重连后要重新检查映射。
3. 在 `client-android` 目录执行 `gradlew.bat :hook-fixture:assembleDebug`，再用
   `adb -s 127.0.0.1:16384 install -r hook-fixture/build/outputs/apk/debug/hook-fixture-debug.apk`
   只向该实例安装。
4. 安装执行器和 `xposed-debug.apk`，启动执行器的 HOOK 通道；在 Vector 管理器
   给 HOOK 伴生模块勾选 `com.crawler.hookfixture` 作用域，随后强制停止并重新打开测试 App。
5. 点“发送 GET（adb reverse）”，访问 `http://127.0.0.1:8099/probe`。若 MuMu
   的 reverse 不可用，再点“备用：发送 GET（10.0.2.2）”；本机 MuMu 也已验证该宿主机别名可达。
   测试 App 应显示 `HTTP 200` 和 `你好 Vector`；
   `adb -s 127.0.0.1:16384 logcat -s CxHook HookFixture` 应显示注入/请求日志，执行器的 HOOK 统计或
   `self.hook.latest()` 应出现 `app=com.crawler.hookfixture`、`/probe` 的镜像。

只看到测试 App 的 `HTTP 200` 证明网络和 OkHttp 可用；只有执行器收到同一次请求
的镜像，才证明 Vector 注入和本模块转发成功。

## 目录

- `app/` 执行器主模块：Compose 界面（状态/日志/配置）、`CloudClient`（拉模式 API）、
  `ScriptStore`（脚本包落盘与热更新）、`PyRunner`（Chaquopy 动态加载）、`TaskLoopService`
  （前台服务主循环）、`AccessibilityBridge`+`UiBridge`（无障碍桥）、`HookReceiver`+`HookBridge`（HOOK 通道）
- `app/src/main/assets/python/` 内置运行时：`base_task.py`（脚本基类契约）、`pyrunner.py`（加载器）
- `xposed/` HOOK 伴生模块（独立 APK）：`OkHookModule`（libxposed 入口）、`MirrorInterceptor`（OkHttp 镜像）

## 已知问题与排错

- 构建报 "not a valid Python 3.x command"：buildPython 与 `chaquopy.version` 大版本必须一致
- HOOK 通道未运行：确认执行器已「启动」（通道随前台服务启动）；上面的端口法只验证接收通道，不能证明 Vector 已注入目标 App
- 无障碍已开启但任务报未就绪：开关一次服务或重启 APP（`enabledInSettings` 与进程内连接状态不同步时）
- 接收端监听但目标未确认规则：同时更新两个 APK，确认 Vector 作用域并重启目标 APP；规则握手不能替代本轮目标接口正文的真实验证
- 悬浮窗未显示：确认「显示全局悬浮窗」已开启并保存、系统已允许悬浮窗权限，且执行器正在运行；部分系统还会单独限制后台弹出界面
- 进程退出后没有恢复：查看状态页的「ROOT 守护」及日志，确认 ROOT 授权；手动停止、关闭守护选项或系统「强行停止」后的行为不可等同于进程意外退出

### 离线回归

在 `client-android/` 运行：

```powershell
python -X utf8 -m unittest discover -s app/tests -p test_script_init.py -v
python -X utf8 -m unittest discover -s app/tests -p test_native_tasks.py -v
python -X utf8 app/tests/run_task_cloud.py
python -X utf8 app/tests/run_hook_channel.py
python -X utf8 app/tests/run_script_bootstrap.py
python -X utf8 app/tests/run_startup.py
python -X utf8 xposed/tests/run_host_identity.py
```

测试使用生产 Python/Kotlin/Java 加载与通道代码、临时目录及本机回环 socket，不接设备或真实账号；JVM 桩不模拟 Vector 注入、Android 服务/文件系统全部语义或实际界面。真实 UI、冷启动目标接口和执行器重启窗口仍须真机验证。

### 目标账号与本地请求计量

后台按目标 APP 包名配置唯一策略：每 N 次请求休息 T 秒、单账号每日 Q 次及统计时区（默认 `Asia/Shanghai`）；0 关闭相应限制。不同业务共用本机 SQLite 中的 APP/账号计数，重启不清零。启动已取得 ROOT 时，小红书自动读取固定本地登录缓存，用稳定用户 ID 绑定计数，并在状态页展示昵称、小红书号和只读用户 ID。普通模式和其它目标 APP 仍手动选择稳定账号 ID，修改前应先停止任务并确认实际登录账号。系统不替用户登录或切换目标账号；换回原账号保留原账号当天计数。

`TargetAccountDetector` 复用启动时 ROOT 决策，约每3秒读取当前 Android 用户的 `login_user_info_kv` 和 `com.xingin.xhs` MMKV 及各自校验文件。`XhsAccountStorage` 只解析有效区、最后写入值和指定键，校验 CRC/元数据稳定性，核对 `login_user_id_key`、`login_account_info_key.userId/isRealLogin` 与 `key_desc_userinfo.userid`（兼容已声明旧字段别名）。未知格式、损坏、身份冲突或未登录均暂停新自动化；成功证明超过12秒失效，进程重启需重新校验。这里确认的是本地缓存，不能证明服务端会话有效。SQLite v3 仅新增公开账号展示资料表，不清除原有计数和绑定，不保存原始缓存或登录凭据。

固定 ROOT 读取命令使用 `su -M` 的全局挂载视图，解决 Android 调用方数据目录隔离；只影响该短命读取进程，不修改设备隔离设置。当前已在 KernelSU 真机验证；ROOT 实现若不支持此选项或不能读取固定文件，会暂停自动化。文件、总输出和执行时间均有界，诊断日志只记录静态状态码，不附缓存或异常正文。

领任务前固定本轮账号绑定，动作、上传/派生和执行结束时再次检查身份；观察到变化或身份不可用会停止本轮，即使脚本捕获异常也不能报成功。同账号额度到限仍允许最后结果上传，账号变化后拒绝新上传/派生。已开始的系统动作、已确认的消息不能撤回；轮询有观察延迟，不保证手动换号瞬间所有在途请求都能原子归到真实账号。换号后还需新绑定的计量通道就绪。

计数在已接入的 OkHttp 网络拦截器派发原请求前，按当前已注册业务合并的 HOOK 规则匹配域名和精确路径；域名忽略大小写，query不参与匹配，空host按原规则匹配任意主机。仅命中的网络交换消耗日额度和周期计数，范围外的心跳、图片等请求不计数、不触发冷却。命中范围的重试、重定向各次实际交换分别计数，纯缓存命中不产生网络计数。空规则或legacy全流量镜像不作为已声明的计量范围，通道不会报告范围计量已就绪。

每满N次触发的冷却采用持久化绝对截止；冷却内发生的范围内请求继续计入日额度，但不累计下一周期、不延长当前截止。停止期间照常计时，重新启动只等待原剩余时间，截止已过则不重新休息；迟到事件按发生时间处理，不按重放接收时间重开冷却。已过期截止保留为历史边界，迟到的冷却内事件不会污染已开始的新周期。

目标 UID 只持久化事件 ID、时间及不含账号凭据的绑定标记，收到执行器持久化确认后删除待发事件。离线、待发队列未清空、计数通道未同步时，执行器保守暂停新自动化动作和任务领取。首次启用需手动打开目标 APP，待已接入进程同步；计量同步由独立 HOOK 通道完成，不依赖领取任务。范围计量需同时更新主APP与伴生HOOK，并重新加载目标进程；旧全流量伴生模块的报活不能证明新范围计量可靠。既有计数和待发事件没有保存URL，升级不清空或声称能精确重算历史范围；新范围仅对新版模块生效后的请求起作用。

如果目标侧发现计量事件丢失，会保存原绑定及丢失发生时间，待连接恢复后把原账号的对应统计日永久标记为不可靠；重新同步、重启或 A→B→A 切回都不会解除原账号当日停抓。用户可手动换到另一个真实账号，或等待统计时区进入次日并完成同步后继续；已知计数保留，没有清零入口。迟到的上日丢失报告不会把今日误标为丢失日。

计量只覆盖成功注入并已同步的活跃进程和已接入 OkHttp 客户端。各目标进程每次记录前读取共享绑定，减少休眠进程沿用旧账号标记；小红书以外的 APP 尚无自动身份适配，也无法发现未报活进程或未接入协议。Cronet、裸 socket、漏挂载/混淆客户端、挂载前创建的客户端不在完整覆盖承诺内。这里限制自动化的新动作和领取任务，不阻止用户手动流量，也不撤销已经发出的请求；并发在途请求仍可能越过阈值，不能用此计数证明目标 APP 全部协议的严格网络限额。

无设备回归：`python -X utf8 app/tests/run_request_limiter.py` 和 `python -X utf8 xposed/tests/run_request_counter.py`。它们验证生产代码的账号/日期隔离、计数去重、丢失状态持久化、目标侧元数据 outbox 与派发顺序；不替代 Android SQLite、多进程或 Vector 真机验证。


## 2026-10-27 账号重试、日志级别与滚动落点

任务中的账号识别仅对 ACCOUNT_DETECTING / ACCOUNT_UNAVAILABLE 最多等待8秒；等待同时受原任务、WS租期和原生应用命令的更短截止限制。等待期间不执行页面操作、上传或派生；每次重新检查原账号绑定。确认换号、资料冲突、未登录、日额度和冷却继续按原守卫处理，主线程回调立即拒绝，不在主线程等待。

运行日志优先使用 INFO / PROGRESS / SUCCESS / WARN / ERROR / FATAL 显式级别。普通任务开始行的“超时600s”表示预算，不再标红；真正连接超时及中断仍归入异常。

纵向手势保持可见容器内40%的移动距离，将上下端点移至容器高度20%和60%，避免无障碍将列表范围报到固定底栏后面时，手势起点被底栏拦截。手势完成仍不代表页面变化，脚本必须核对页面、记录和结束信号。
