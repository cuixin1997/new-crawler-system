# 安卓执行器回归

## 抓取恢复、异步日志与领取前准备

```powershell
python -X utf8 client-android/app/tests/run_app_commands.py
python -X utf8 client-android/app/tests/run_request_limiter.py
python -X utf8 client-android/app/tests/run_ui_commands.py
python -X utf8 client-android/app/tests/run_task_cloud.py
python -X utf8 client-android/app/tests/run_script_bootstrap.py
python -X utf8 client-android/app/tests/run_target_app_preparation.py
python -X utf8 client-android/app/tests/run_async_task_log.py
python -X utf8 client-android/app/tests/run_script_response_budget.py
python -X utf8 -m unittest discover -s backend/examples/scripts/xhs_sofa/tests -p test_*.py -q
```

这些测试使用临时文件、合成账号/Android桩与本机回环HTTP，不认领真实任务。覆盖启动准备的身份/额度/丢失限制、取消和命令截止；脚本初始化失败前置及跨业务缓存失效；慢网下日志生产者不等待、有界收尾和轮次隔离；脚本拉取合法转义大包与任务原有4MiB响应限制。评论恢复覆盖手势失败后新到底、迟到内容、补滚恢复、持续卡住和总尝试保护。不能替代安装后的Vector/Android/网络及真实采集验收。

## 本地文件日志与清空显示

在仓库根目录运行：

```powershell
python -X utf8 client-android/app/tests/run_daily_log.py
python -X utf8 client-android/app/tests/run_executor_state.py
python -X utf8 -m unittest discover -s client-android/app/tests -p test_script_init.py -v
```

直接编译生产 DailyLogStore/ExecutorFileLog/ExecutorState，使用临时目录及 Android 最小桩，覆盖跨日和7个自然日（含DST）、并发文件写入、完整堆栈、常见凭据脱敏、ZIP导出、文件保护、磁盘失败和崩溃处理器委派。状态回归覆盖并发日志与清空竞争、300条显示上限及任务轮次前缀。Python检查通过真实临时脚本包验证超过原截断长度的异常完整保留。均不连接真实云端或手机；系统保存文件界面及安装后真实日志落盘仍需设备验收。

## 本地账号识别与任务身份

在 `client-android/` 运行：

```powershell
python -X utf8 app/tests/run_xhs_account.py
python -X utf8 app/tests/run_request_limiter.py
python -X utf8 app/tests/run_task_cloud.py
```

账号解码直接编译生产 `XhsAccountStorage.java`，54项合成检查覆盖 MMKV 有效区、CRC、元数据变化、
最后写入与删除、实际 `userid` 字段/旧别名/字段冲突、未登录、未知格式、有界读取输入和凭据不外泄。
限流回归验证同 UID 绑定稳定、昵称变化不换桶、账号往返保留额度、旧事件归属、重启重新校验和身份丢失暂停；
同时由真实 SQLite 执行生产建表/升级语句。TaskCloud 回归直接编译生产 RunContext，检查身份变化后上传/派生被拒绝，
同账号额度耗尽保留最后上传。使用虚构账号和 JVM 桩，不读取手机数据；不能替代 Android ROOT 读取、SQLite 升级及界面真机校验。

## 内置应用命令

在 `client-android/` 运行：

```powershell
python -X utf8 -m unittest discover -s app/tests -p test_native_app.py -v
python -X utf8 app/tests/run_app_commands.py
```

Python 测试验证门面转发、异常和缓存；JVM 测试直接编译生产 `AppCommands.java` 与
`NativeCommandRunner.java`，验证包名/受保护应用、前台确认、超时、任务取消、ROOT 迟到授权撤销、
当前用户及重启预检。内部 ROOT 固定命令还在本机 POSIX shell 中执行守卫检查，但将 `id/am` 替换为测试输出，
不会停止电脑或手机进程。以上不等于真机 ROOT 或无障碍验证。

实体手机可另行构建 `:app:assembleDebug :app:assembleDebugAndroidTest`，安装两个 APK 后运行：

```powershell
adb -s DEVICE_SERIAL shell am instrument -w -e targetPackage com.xingin.xhs -e requireAccessibility true com.crawler.executor.test/com.crawler.executor.NativeCommandSmokeRunner
adb -s DEVICE_SERIAL exec-out run-as com.crawler.executor cat files/native-command-smoke.json
```

必须先确认目标设备和没有执行中的云端任务。该检查会在执行器 UID 下通过真实 Chaquopy/BaseTask 调用全部应用方法，
停止并重新打开指定目标，不清除数据、不创建平台任务；Instrumentation 会重启执行器进程，检查后应重新打开正常执行器。
以 JSON 报告的 `passed` 和各项证据为准，不能只看 shell 退出码；没有无障碍确认时 `REQUESTED` 不代表目标已经进入前台。
`requireAccessibility=true` 要求测试时无障碍已连接，且打开/重启必须取得前台确认；仅验证未连接的降级行为时才省略该参数。
Runner 使用不抑制其他无障碍服务的 UiAutomation 标志；若系统因替换 APK 或测试重启将服务标为 crashed，
应恢复执行器原有的无障碍连接后再测，并在测试结束后确认正常服务恢复。

## 控件、触屏与视觉

在 `client-android/` 运行：

```powershell
python -X utf8 -m unittest discover -s app/tests -p test_*.py -v
python -X utf8 app/tests/run_ui_commands.py
python -X utf8 app/tests/run_template_matcher.py
python -X utf8 app/tests/run_hook_channel.py
```

UI 回归直接编译生产 AccessibilityBridge.kt 与 UiCommandSupport.java，验证真实手势 API 路径、选择器、
2 万次偏移裁剪、取消与节点回收；Android 桩不等于手机收到触摸事件。模板回归使用实际像素数组测试透明遮罩、
同尺寸定位、全像素相似度、低信息拒绝、候选筛选、预算和取消，不代表真实屏幕识别率。

实体设备安装主 APK 与测试 APK、确认没有云端任务运行后，可执行专用页面检查：

```powershell
adb -s DEVICE_SERIAL shell am instrument -w -e mode controls com.crawler.executor.test/com.crawler.executor.NativeCommandSmokeRunner
adb -s DEVICE_SERIAL exec-out run-as com.crawler.executor cat files/native-controls-smoke.json
```

此模式只打开主 APP debug 源集中的 NativeControlsFixtureActivity，不点击业务 APP；页面记录原始 MotionEvent，
检查触屏 down/up/long press/swipe、坐标偏移、输入、模板 PNG/JSON 分发、中文/Latin OCR 与 Python 链路。
页面与执行器同 UID 保持前台，避免 HyperOS 把纯后台测试进程冻结；Activity 不导出，release 构建不包含。
仍需在 Instrumentation 重启执行器后恢复原有无障碍绑定，并在结束后恢复正常 APP/服务。
读报告 passed/各项检查，不能只看 shell 退出码。测试不创建平台任务；临时图片和脚本按 UUID 目录中的已知文件清理。

## 启动流程离线回归

脚本包初始化另有 `python -X utf8 -m unittest discover -s app/tests -p test_script_init.py -v`，
缓存与预加载生命周期运行 `python -X utf8 app/tests/run_script_bootstrap.py`，
规则同步、接收端与重启缓存运行 `python -X utf8 app/tests/run_hook_channel.py`。
这些命令均在 `client-android/` 执行；JVM 测试直接编译生产代码，使用独立桩、临时目录，
HOOK 通道还使用本机真实回环 socket。它们不连接手机或真实账号，不模拟 Vector 注入。

`run_task_cloud.py` 也覆盖候选逐项异常隔离：缺脚本任务连续重现时后续健康任务仍被检查，取消、中断及账号级错误不被吞掉；
连接测试固定调用 `Auth.CheckCredentials`，成功、口令错误和旧后端不支持均不调用 `Auth.Login`，也不清理执行器现有 token。
`run_hook_channel.py` 核对指定 APP 的 `buffered`/`dropped` 与读取、清理使用相同范围，其他 APP 的镜像或丢弃不会污染本任务的完整性统计；
未指定目标的旧脚本仍取得全局统计。

在 `client-android` 目录运行 `python -X utf8 app/tests/run_startup.py`。
需要 JDK 17，以及当前 Android 工程已缓存的 Kotlin 编译器和编译器依赖；脚本不联网下载、不修改 Gradle 配置，也不连接设备。

测试直接编译生产代码 `ExecutorStartup.kt` 与 `BootReceiver.kt`，每个场景使用独立 JVM。
极小 Android 和执行器桩只提供配置、主线程回调队列、ROOT 完成闩锁和服务启动计数。
回归重点是重复启动、停止后的迟到 ROOT 结果、主线程排队期间取消、失败状态和 HTTP 模式。
开机入口还验证独立开关、缺少配置时不交接、无需打开 APP 即可交接服务，以及忽略无关广播。
这不验证真实 `su`、Android 无障碍绑定、前台服务生命周期或厂商后台限制；这些仍需设备实测。

## 登录与在线心跳

`python -X utf8 client-android/app/tests/run_task_cloud.py` 运行原任务协议回归及DevicePresence的17项真实本机回环HTTP检查：注册前不得显示在线、阻塞工作线程时持续心跳、复用会话、网络恢复、设备停用、401重登录、迟到401不清除新会话、停止后迟到响应及错误账号。仅使用本地测试服务，不连接云端或手机。

`python -X utf8 client-android/app/tests/run_startup.py` 验证打开/保存配置立即交接前台服务，ROOT拒绝与异常不关闭连接、手动恢复/取消、重复启动和开机广播等16场景；不代表Android系统与真机验证。

同一 `run_task_cloud.py` 入口另运行应用目录12项检查：实际枚举/上报生产代码、桌面应用桩和真实回环HTTP，覆盖包管理扫描阻塞时心跳继续、别名去重、Unicode名称、字段最小化、失败重试、60秒内不重复上传及停止后不提交迟到扫描。桩不代表Android包可见性或真机清单验证。


## 2026-10-27 故障回归

`run_task_cloud.py` 另外直接编译生产 IdentityRetry / ExecutorLogSeverity，覆盖同账号恢复、8秒上限、操作短截止、取消/中断、换号/未登录/额度拒绝、主线程不等待和超时预算/真实超时日志分类。RunContext 集成检查重试恢复不残留失败标记。`run_ui_commands.py` 使用真实故障的评论列表[0,1509,1080,2400]和固定底栏y=2116几何，验证上下手势均落在内容区；原随机像素、取消、节点回收检查继续保留。
