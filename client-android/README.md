# client-android · 爬虫执行器 APP

自研安卓执行器：内嵌 Python（Chaquopy），登录云端 → 轮询拉任务（拉模式）→ 按业务码自动
下载/热更新脚本包 → 按脚本包声明的能力（capabilities）启用无障碍 / HOOK 服务 → 执行 →
日志/结果回报。**脚本在 /ui/ 脚本管理发布，设备下次领任务自动生效，无需碰设备。**

```bat
:: 构建（两个产物）
gradlew.bat assembleDebug
::  app/build/outputs/apk/debug/app-debug.apk      执行器 APP
::  xposed/build/outputs/apk/debug/xposed-debug.apk  HOOK 伴生模块（LSPosed 用）
```

构建前置：JDK 17 + Android SDK（`local.properties` 配 sdk.dir，已 gitignore）+
构建机 CPython（Chaquopy buildPython，`app/build.gradle.kts` 里按机器改）。
工程路径含中文时已用 `android.overridePathCheck=true` 放行（gradle.properties）。

## 执行器 APP 安装与配置

1. 安装 `app-debug.apk`，打开进入「配置」页：
   - 服务器地址（如 `http://192.168.1.10:8080`）
   - 账号/密码（**一机一号**：账号名默认即设备名；建议给每台设备建专用账号）
   - 关注的跟任务编号（逗号分隔，执行器只轮询这些跟任务及其下级任务）
2. 「测试连接」→「保存配置」→ 状态页「启动执行器」（前台服务常驻，通知栏可见）。
3. 脚本项目在 /ui/ 脚本管理绑定业务；草稿编辑不会下发，发布完整版本后执行器领到任务时自动比对版本并热更新。新项目默认 `app.py` 入口与 `pages/` 页面文件，旧 `main.py` 包继续可用。

## 能力服务（脚本包按需声明）

| capabilities | 能力 | 设备要求 | 脚本用法 |
|---|---|---|---|
| （空） | 纯 HTTP | 无 | `requests`（已内置 pip 包） |
| `accessibility` | 无障碍 UI 自动化 | 在系统设置开启本 APP 无障碍服务 | `self.ui.click_text("登录")` 等 |
| `hook` | OkHttp 流量镜像 | root + LSPosed 装伴生模块（见下） | `json.loads(self.hook.wait("api.xxx.com", "/login", 30))` |

脚本包声明了能力而设备不就绪 → 任务判失败并写明原因；脚本内访问未就绪能力对象会抛可读错误。

**UiBridge（`self.ui`）**：`click_text / click_id / click_desc`、`set_text_by_id / set_text_by_text`、
`wait_text / wait_gone_text`、`scroll_down / scroll_up`、`back / home`、`dump()`（可见节点 JSON）、
`screenshot()`（PNG 落盘，Android 11+，返回路径）。

**HookBridge（`self.hook`）**：`wait(host, path, timeout_seconds)`（阻塞等一条匹配镜像，消费掉）、
`latest()`（只看不清）、`clear()`（任务开始丢弃旧流量）、`stats()`。
镜像 JSON：`{app, ts, request:{method,url,headers,body}, response:{status,headers,body}}`。

## HOOK 伴生模块（:xposed）部署

模块用 libxposed v100 API（Maven Central `io.github.libxposed:api` 同源），LSPosed 兼容；
hook 点为目标 App 的 `okhttp3.OkHttpClient$Builder.build()`——注入镜像拦截器，
把该 App 全部 OkHttp3/4 请求/响应镜像到执行器回环通道（127.0.0.1:9517）。

1. 目标设备 root 并装 LSPosed
2. 安装 `xposed-debug.apk` → LSPosed 管理器启用本模块 → 作用域勾选目标 App → 重启目标 App
3. 执行器 APP 保持运行（HOOK 通道随之启动）；目标 App 发起 OkHttp 请求即在脚本 `self.hook` 可见

限制（如实说明）：Cronet/裸 socket/混淆改名后的 OkHttp 不在覆盖范围；需要 root。

### 没有 root 环境时怎么调试脚本？

用 adb 反向端口模拟模块推流量（执行器 APP 运行中）：

```bash
adb forward tcp:19517 tcp:9517
curl -X POST http://127.0.0.1:19517/hook -H "Content-Type: application/json" \
  --data-raw '{"type":"req","app":"com.demo","ts":1,\
"request":{"method":"POST","url":"https://api.example.com/v1/login","headers":{},"body":"{}"},\
"response":{"status":200,"message":"OK","headers":{},"body":"{\"token\":\"abc\"}"}}'
```

## 目录

- `app/` 执行器主模块：Compose 界面（状态/日志/配置）、`CloudClient`（拉模式 API）、
  `ScriptStore`（脚本包落盘与热更新）、`PyRunner`（Chaquopy 动态加载）、`TaskLoopService`
  （前台服务主循环）、`AccessibilityBridge`+`UiBridge`（无障碍桥）、`HookReceiver`+`HookBridge`（HOOK 通道）
- `app/src/main/assets/python/` 内置运行时：`base_task.py`（脚本基类契约）、`pyrunner.py`（加载器）
- `xposed/` HOOK 伴生模块（独立 APK）：`OkHookModule`（libxposed 入口）、`MirrorInterceptor`（OkHttp 镜像）

## 已知问题与排错

- 构建报 "not a valid Python 3.x command"：buildPython 与 `chaquopy.version` 大版本必须一致
- HOOK 通道未运行：确认执行器已「启动」（通道随前台服务启动）；模拟器验证可用上面的反向端口法
- 无障碍已开启但任务报未就绪：开关一次服务或重启 APP（`enabledInSettings` 与进程内连接状态不同步时）
