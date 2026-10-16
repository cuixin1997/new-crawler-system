# client-android · 爬虫执行器 APP

自研安卓执行器：内嵌 Python（Chaquopy），登录云端 → 轮询拉任务（拉模式）→ 按业务码自动
下载/热更新脚本包 → 按脚本包声明的能力（capabilities）启用无障碍 / HOOK 服务 → 执行 →
日志/结果回报。**脚本在 /ui/ 脚本管理发布，设备下次领任务自动生效，无需碰设备。**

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
   - 关注的跟任务编号（逗号分隔，执行器只轮询这些跟任务及其下级任务）
2. 「测试连接」→「保存配置」。默认在配置完整时自动准备无障碍并启动执行器（前台服务常驻，通知栏可见）；以后打开 APP，以及手机开机后首次解锁时，都会自动启动，无需再点状态页「启动执行器」。
3. 脚本项目在 /ui/ 脚本管理绑定业务；草稿编辑不会下发，发布完整版本后执行器领到任务时自动比对版本并热更新。新项目默认 `app.py` 入口与 `pages/` 页面文件，旧 `main.py` 包继续可用。

「配置」页提供五个默认开启的选项，升级前未保存过这些选项的设备也按开启处理：

- **打开 APP 自动启动执行器**：每个 APP 进程首次打开，或保存配置后，配置完整才启动。关闭后不再由打开 APP 或保存配置触发启动，仍可在状态页手动启动。服务运行或正在准备时不会重复启动；状态页「停止」也可取消准备，Activity 重建不会撤销用户的停止操作。
- **手机开机后自动启动执行器**：手机开机后首次解锁收到 `BOOT_COMPLETED` 时，读取配置并启动执行器。配置保存在解锁后才能访问的应用私有目录，锁屏未解锁期间不会执行任务。此选项独立于“打开 APP 自动启动执行器”。
- **启动前用 ROOT 自动开启无障碍**：开机启动、打开 APP 自动启动和手动启动前均先检查无障碍，未连接时申请 ROOT 恢复服务。没有 ROOT、已手动授权或只执行 HTTP 脚本时可关闭；关闭后仍可启动执行器。
- **显示全局悬浮窗**：执行器运行时显示状态悬浮窗；首次使用需在状态页点击「授权悬浮窗」，在系统设置允许显示在其他应用上层。关闭并保存后隐藏，运行中修改也会生效。
- **ROOT 进程守护**：执行器启动后用已授权的 ROOT 启动独立守护，约每 2 秒检查执行器进程。进程意外退出后尝试恢复；关闭该选项并保存，或点击「停止」，都会关闭守护。状态页展示守护启动或授权失败的状态。

配置可先保存后补齐；缺少服务器地址、账号或有效跟任务编号时，状态页会提示补充配置，不会自动启动。
开机启动前需至少打开 APP 一次并保存配置，完成首次 ROOT 授权；在 HyperOS 等系统中，还需在系统应用设置允许本 APP 后台自启动，并按需要放行后台运行限制。系统“强行停止”APP 后不会再向它发送开机广播，需先手动打开一次才能恢复。
服务器地址应填写手机可访问的局域网地址；`adb reverse` 依赖 USB 调试连接，断开 USB 或手机重启后映射会消失，`http://127.0.0.1:8080` 无法用于独立开机运行。
自动启动只会启动执行器；小红书由实际任务脚本按需打开。

### 全局悬浮窗与进程恢复

悬浮窗会出现在其他 APP 上方，可拖动调整位置，点击折叠或展开。展开后可查看执行器状态、打开执行器 APP，或停止执行器；停止操作同时关闭进程守护。悬浮窗权限被拒绝时，仍可从 APP 内启动和停止执行器。悬浮窗选项独立于 ROOT 守护。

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
`latest()`（只看不清）、`clear()`（任务开始丢弃旧流量）、`stats()`。
镜像 JSON：`{app, ts, request:{method,url,headers,body}, response:{status,headers,body}}`。

**派生下级任务**：跟任务或一级任务的脚本中调用
`self.spawn_child("详情页", params={"url": url})`，返回云端新任务 id；可用
`biz_code="other"` 选择其他业务，`interval_seconds=10` 设置周期。执行器会继续轮询
一级和二级子任务；二级任务不能再派生。`params` 必须是 Python `dict`。

脚本超时后执行器会回报失败，并等待旧 Python 线程自行退出才领取下一任务。
Chaquopy 线程不能安全强杀，长循环应定期检查 `self.timeout_reached()` 并及时结束。

## HOOK 伴生模块（:xposed）部署

模块用 libxposed API 102（编译依赖 `io.github.libxposed:api:102.0.0`），需支持该 API 的框架（如 Vector）；旧版 LSPosed 1.x 不作为兼容目标。
hook 点为目标 App 的 `okhttp3.OkHttpClient$Builder.build()`——注入镜像拦截器，
把经此构建器发出的 OkHttp3/4 请求/响应镜像到执行器回环通道（127.0.0.1:9517）。

镜像和报活的 `app` 固定为进程首个包的 `ApplicationInfo.packageName`；后续加载的共享包（例如 MIUI 内容识别服务）不会改写来源。子进程名中的 `:suffix` 保留在模块诊断日志，来源包仍是所属 App。无设备回归可在本目录运行 `python -X utf8 xposed/tests/run_host_identity.py`，验证共享包加载后来源、报活和小红书定向正文规则保持一致；该检查使用本机 Gradle 缓存的 `org.json` JAR，不下载依赖，也不替代 Vector 实际注入验证。

1. 目标设备安装 Magisk 或 KernelSU，启用 Zygisk 环境，并从 [Vector 官方仓库](https://github.com/JingMatrix/Vector)安装系统模块后重启
2. 安装 `xposed-debug.apk` → Vector 管理器启用本模块 → 作用域勾选目标 App → 重启目标 App
3. 执行器 APP 保持运行（HOOK 通道随之启动）；目标 App 发起 OkHttp 请求后，在脚本 `self.hook` 验证是否收到镜像

限制：Cronet、裸 socket、混淆改名后的 OkHttp 不在覆盖范围；一般响应体仅镜像长度已知且不超过 64 KiB 的内容。对包名精确为 `com.xingin.xhs`、路径精确为 `/api/sns/v1/note/detailfeed`、`/api/sns/v4/note/user/posted`、`/api/sns/v3/user/info`、`/api/sns/v5/note/comment/list`、`/api/sns/v1/note/imagefeed`、`/api/sns/v10/search/notes` 且响应头 Content-Type 是 JSON 的请求，允许镜像长度未知但完整且不超过 2 MiB 的正文。超限、读取失败或镜像封包超过上限时，`response.bodyOmitted=true`，`response.bodyOmittedReason` 给出省略类别；脚本不能把 `response.body` 当完整 JSON 解析。请求体仍只读取确认可重复使用的内存类型；镜像队列有字节上限，繁忙时可能丢弃镜像。需要 root。响应快照读取位于目标 App 的请求链路中，遵循目标请求原有的网络超时，不额外缩短其超时；缓慢或持续不断的响应仍可能延迟目标 App，使用前应先在测试 App 验证目标版本。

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
- 悬浮窗未显示：确认「显示全局悬浮窗」已开启并保存、系统已允许悬浮窗权限，且执行器正在运行；部分系统还会单独限制后台弹出界面
- 进程退出后没有恢复：查看状态页的「ROOT 守护」及日志，确认 ROOT 授权；手动停止、关闭守护选项或系统「强行停止」后的行为不可等同于进程意外退出
