# 启动流程离线回归

脚本包初始化另有 `python -X utf8 -m unittest discover -s app/tests -p test_script_init.py -v`，
缓存与预加载生命周期运行 `python -X utf8 app/tests/run_script_bootstrap.py`，
规则同步、接收端与重启缓存运行 `python -X utf8 app/tests/run_hook_channel.py`。
这些命令均在 `client-android/` 执行；JVM 测试直接编译生产代码，使用独立桩、临时目录，
HOOK 通道还使用本机真实回环 socket。它们不连接手机或真实账号，不模拟 Vector 注入。

在 `client-android` 目录运行 `python -X utf8 app/tests/run_startup.py`。
需要 JDK 17，以及当前 Android 工程已缓存的 Kotlin 编译器和编译器依赖；脚本不联网下载、不修改 Gradle 配置，也不连接设备。

测试直接编译生产代码 `ExecutorStartup.kt` 与 `BootReceiver.kt`，每个场景使用独立 JVM。
极小 Android 和执行器桩只提供配置、主线程回调队列、ROOT 完成闩锁和服务启动计数。
回归重点是重复启动、停止后的迟到 ROOT 结果、主线程排队期间取消、失败状态和 HTTP 模式。
开机入口还验证独立开关、缺少配置时不交接、无需打开 APP 即可交接服务，以及忽略无关广播。
这不验证真实 `su`、Android 无障碍绑定、前台服务生命周期或厂商后台限制；这些仍需设备实测。
