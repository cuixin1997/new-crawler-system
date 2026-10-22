# 执行器 Python 内置命令

由 shared/script-sdk.json 自动生成，勿单独修改。
目录版本：`60b09dd41d13b91f60dc90265b316e09c18b1b586c3aac7291f40bfd2d2317ab`。此版本标识文档，不代表目标手机 APK 已同步。

优先用 MCP 的 script_commands_list / script_command_get 查询服务端当前目录；离线时按组查阅本文件。
方法需在正确的任务或初始化上下文中使用；此文档不授予发布、运行任务或操作设备的权限。

## 基础任务 (task)

任务有效期内可用

### task.log

```python
self.log(msg)
```

写入执行器日志及当前任务日志。

- `msg`（位置或关键字参数）：日志内容，会转为字符串。

返回：None

示例：

```python
self.log("消息")
```

### task.sleep

```python
self.sleep(seconds)
```

分段等待；取消或超时会中断等待。

- `seconds`（位置或关键字参数）：0~3600 的秒数，可以是小数。

返回：None

示例：

```python
self.sleep(1)
```

### task.timeout_reached

```python
self.timeout_reached()
```

检查任务是否取消或已经超时。

返回：bool

示例：

```python
self.timeout_reached()
```

### task.remaining_seconds

```python
self.remaining_seconds()
```

取得任务剩余秒数。

返回：int

示例：

```python
self.remaining_seconds()
```

### task.progress

```python
self.progress(stage, scrolls=0, records=0)
```

上报真实业务进度。

- `stage`（位置或关键字参数）：当前阶段：preparing / search / note / user / parsing / uploading / details / cooldown / finishing。
- `scrolls=0`（位置或关键字参数）：本轮累计真实滑动次数，0~1000000000。
- `records=0`（位置或关键字参数）：本轮累计采集记录数，0~1000000000。

返回：None

计数按本轮累计最大值记录；相同计数、阶段变化、日志或心跳不会延长租期。旧运行上下文未提供 reportProgress 时不执行上报。

示例：

```python
self.progress("search", scrolls=0, records=0)
```

### task.spawn_child

```python
self.spawn_child(name="", params=None, biz_code="", interval_seconds=0)
```

申报相邻下一级任务，最多到二级。

- `name=""`（位置或关键字参数）：子任务名称。
- `params=None`（位置或关键字参数）：子任务参数 dict；None 使用空对象。
- `biz_code=""`（位置或关键字参数）：业务编码；空字符串的默认含义见命令说明。
- `interval_seconds=0`（位置或关键字参数）：重复执行间隔秒数；0 为一次性任务。

返回：int：新任务 ID

通用派生接口；不会自动添加“来源任务成功后才可执行”的依赖。需要资源去重与来源成功依赖时使用 tasks.create_detail。

示例：

```python
self.spawn_child(name="子任务", params={"action": "detail"})
```

### task.setup

```python
self.setup()
```

可选：重写此方法，完成每次任务的准备。

返回：None

由运行器在 run 前调用；进程 / 包版本初始化写在 init.py。

示例：

```python
self.setup()
```

### task.run

```python
self.run()
```

任务主体，业务类必须重写。

返回：任意可序列化的任务结果

结束返回值会转为结果摘要；原生上报只保留有限长度，不用于上传完整采集数据。

示例：

```python
self.run()
```

### task.teardown

```python
self.teardown(error=None)
```

可选：重写此方法，清理单次任务。

- `error=None`（位置或关键字参数）：兼容保留参数；当前运行器调用 teardown()，不会自动传入异常。

返回：None

setup / run 抛错也会进入 teardown。

示例：

```python
self.teardown()
```

### task.params

```python
self.params
```

当前任务参数。

返回：dict

示例：

```python
keyword = self.params.get("keyword", "")
```

### task.task_id

```python
self.task_id
```

当前任务编号。

返回：int

示例：

```python
self.task_id
```

### task.run_count

```python
self.run_count
```

当前执行轮次；缺失或为 0 时上传与详情创建会被拒绝。

返回：int

示例：

```python
self.run_count
```

### task.level

```python
self.level
```

0 跟任务、1 一级、2 二级；未知为 -1。

返回：int

示例：

```python
self.level
```

### task.parent_task_id

```python
self.parent_task_id
```

上级任务编号；跟任务为 0。

返回：int

示例：

```python
self.parent_task_id
```

### task.biz_code

```python
self.biz_code
```

当前业务编码。

返回：str

示例：

```python
self.biz_code
```

### task.timeout_seconds

```python
self.timeout_seconds
```

本次任务超时秒数。

返回：int

示例：

```python
self.timeout_seconds
```

### task.name

```python
self.name
```

业务任务类的名称，可在子类中覆盖。

返回：str

示例：

```python
self.name
```

### task.ctx

```python
self.ctx
```

底层运行上下文；日常脚本优先使用 BaseTask 和各能力门面。

返回：RunContext

示例：

```python
self.ctx
```

### task.ui

```python
self.ui
```

需要 accessibility 能力及已连接的无障碍服务

返回：能力对象

示例：

```python
self.ui
```

### task.hook

```python
self.hook
```

需要 hook 能力及目标 APP 注入、规则确认

返回：能力对象

示例：

```python
self.hook
```

### task.app

```python
self.app
```

停止 / 重启需要 ROOT

返回：能力对象

示例：

```python
self.app
```

### task.vision

```python
self.vision
```

自动截屏、点击需要 accessibility；识别已有图片无需此能力

返回：能力对象

示例：

```python
self.vision
```

### task.tasks

```python
self.tasks
```

使用当前执行器身份和任务权限

返回：能力对象

示例：

```python
self.tasks
```

## 应用操作 (app)

停止 / 重启需要 ROOT

### app.open

```python
self.app.open(package_name, timeout=15)
```

请求打开应用并返回前台 / HOOK 确认状态。

- `package_name`（位置或关键字参数）：已安装应用的完整包名，如 com.example.app。
- `timeout=15`（位置或关键字参数）：等待秒数；同时受当前任务剩余时间限制。

返回：dict

- `ok`：bool：Python 门面成功返回时为 True；原生失败结果会转为 RuntimeError。
- `code`：str：原生命令结果码，例如 OPENED 或 REQUESTED；失败码由 RuntimeError 报告。
- `message`：str：原生命令的结果说明。
- `package`：str：本次请求的目标应用包名。
- `requestAccepted`：bool：启动或深链请求已发出，不表示目标业务页面已经就绪。
- `foregroundConfirmed`：bool：True 表示已确认目标应用在前台；False 表示未确认，不表示业务页面状态。
- `hookReady`：bool | None：True 表示目标 HOOK 已确认；False 是原生未就绪的失败结果，Python 门面会抛 RuntimeError；None 表示本次未检查目标 HOOK，不能当作已就绪。

检查 foregroundConfirmed 和 hookReady 等返回字段；请求被接受不等于业务页就绪。失败抛 RuntimeError。 hookReady 为 True 表示目标 HOOK 已确认，None 表示本次未检查；原生 False 属于失败结果，Python 门面会抛 RuntimeError。

示例：

```python
self.app.open("com.example.app")
```

### app.stop

```python
self.app.stop(package_name, timeout=10)
```

通过 ROOT 强停应用，检查系统强停标志，不清除应用数据。

- `package_name`（位置或关键字参数）：已安装应用的完整包名，如 com.example.app。
- `timeout=10`（位置或关键字参数）：等待秒数；同时受当前任务剩余时间限制。

返回：dict

示例：

```python
self.app.stop("com.example.app")
```

### app.restart

```python
self.app.restart(package_name, timeout=20)
```

在同一次总超时内强停再打开应用。

- `package_name`（位置或关键字参数）：已安装应用的完整包名，如 com.example.app。
- `timeout=20`（位置或关键字参数）：等待秒数；同时受当前任务剩余时间限制。

返回：dict

- `ok`：bool：Python 门面成功返回时为 True；原生失败结果会转为 RuntimeError。
- `code`：str：原生命令结果码，例如 OPENED 或 REQUESTED；失败码由 RuntimeError 报告。
- `message`：str：原生命令的结果说明。
- `package`：str：本次请求的目标应用包名。
- `requestAccepted`：bool：启动或深链请求已发出，不表示目标业务页面已经就绪。
- `foregroundConfirmed`：bool：True 表示已确认目标应用在前台；False 表示未确认，不表示业务页面状态。
- `hookReady`：bool | None：True 表示目标 HOOK 已确认；False 是原生未就绪的失败结果，Python 门面会抛 RuntimeError；None 表示本次未检查目标 HOOK，不能当作已就绪。
- `stoppedConfirmed`：bool：成功重启结果为 True，已在打开应用前确认系统强停标志。
- `stopEvidence`：str：成功重启的停止证据为 packageStoppedFlag。

hookReady 为 True 表示目标 HOOK 已确认，None 表示本次未检查；原生 False 属于失败结果，Python 门面会抛 RuntimeError。

示例：

```python
self.app.restart("com.example.app")
```

### app.open_url

```python
self.app.open_url(package_name, url, timeout=15)
```

通过指定应用打开链接。

- `package_name`（位置或关键字参数）：已安装应用的完整包名，如 com.example.app。
- `url`（位置或关键字参数）：交给指定应用处理的链接。
- `timeout=15`（位置或关键字参数）：等待秒数；同时受当前任务剩余时间限制。

返回：dict

- `ok`：bool：Python 门面成功返回时为 True；原生失败结果会转为 RuntimeError。
- `code`：str：原生命令结果码，例如 OPENED 或 REQUESTED；失败码由 RuntimeError 报告。
- `message`：str：原生命令的结果说明。
- `package`：str：本次请求的目标应用包名。
- `requestAccepted`：bool：启动或深链请求已发出，不表示目标业务页面已经就绪。
- `foregroundConfirmed`：bool：True 表示已确认目标应用在前台；False 表示未确认，不表示业务页面状态。
- `hookReady`：bool | None：True 表示目标 HOOK 已确认；False 是原生未就绪的失败结果，Python 门面会抛 RuntimeError；None 表示本次未检查目标 HOOK，不能当作已就绪。
- `businessPageConfirmed`：bool：固定为 False；启动和前台确认不证明已经进入目标业务页面。

仍须自行判断是否进入目标业务页面。 hookReady 为 True 表示目标 HOOK 已确认，None 表示本次未检查；原生 False 属于失败结果，Python 门面会抛 RuntimeError。

示例：

```python
self.app.open_url("com.example.app", "scheme://path")
```

### app.is_installed

```python
self.app.is_installed(package_name)
```

查询当前 Android 用户是否安装应用。

- `package_name`（位置或关键字参数）：已安装应用的完整包名，如 com.example.app。

返回：bool

示例：

```python
self.app.is_installed("com.example.app")
```

### app.foreground_package

```python
self.app.foreground_package()
```

读取无障碍活动窗口包名，无法确认或未连接时为空字符串。

返回：str

示例：

```python
self.app.foreground_package()
```

### app.wait_foreground

```python
self.app.wait_foreground(package_name, timeout=15)
```

等待指定应用成为无障碍活动窗口；超时返回 False。

- `package_name`（位置或关键字参数）：已安装应用的完整包名，如 com.example.app。
- `timeout=15`（位置或关键字参数）：等待秒数；同时受当前任务剩余时间限制。

返回：bool

示例：

```python
self.app.wait_foreground("com.example.app")
```

### app.info

```python
self.app.info(package_name)
```

查询应用信息，未安装时 installed=False。

- `package_name`（位置或关键字参数）：已安装应用的完整包名，如 com.example.app。

返回：dict

示例：

```python
self.app.info("com.example.app")
```

## 无障碍 (ui)

需要 accessibility 能力及已连接的无障碍服务

### ui.find_all

```python
self.ui.find_all(selector)
```

返回匹配控件列表。

- `selector`（位置或关键字参数）：控件选择器 dict，可组合 text / text_contains / id / desc / desc_contains / class_name，以及 editable / enabled / selected / clickable / visible 布尔条件。

返回：list[dict]

示例：

```python
self.ui.find_all({"text": "文本"})
```

### ui.wait_for

```python
self.ui.wait_for(selector, timeout=10)
```

等待匹配控件；超时返回 None。

- `selector`（位置或关键字参数）：控件选择器 dict，可组合 text / text_contains / id / desc / desc_contains / class_name，以及 editable / enabled / selected / clickable / visible 布尔条件。
- `timeout=10`（位置或关键字参数）：等待秒数；同时受当前任务剩余时间限制。

返回：dict | None

示例：

```python
self.ui.wait_for({"text": "文本"}, timeout=10)
```

### ui.set_text

```python
self.ui.set_text(selector, value, index=0)
```

给匹配的可编辑控件输入文本。

- `selector`（位置或关键字参数）：控件选择器 dict，可组合 text / text_contains / id / desc / desc_contains / class_name，以及 editable / enabled / selected / clickable / visible 布尔条件。
- `value`（位置或关键字参数）：输入内容，转成字符串。
- `index=0`（位置或关键字参数）：同类匹配的序号，从 0 开始。

返回：bool

示例：

```python
self.ui.set_text({"editable": True}, "内容")
```

### ui.click_center

```python
self.ui.click_center(selector, index=0, jitter_px=3)
```

在匹配控件中心附近执行真实触屏点击。

- `selector`（位置或关键字参数）：控件选择器 dict，可组合 text / text_contains / id / desc / desc_contains / class_name，以及 editable / enabled / selected / clickable / visible 布尔条件。
- `index=0`（位置或关键字参数）：同类匹配的序号，从 0 开始。
- `jitter_px=3`（位置或关键字参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

任务取消、超时、账号变化或额度限制可能阻止动作并抛错；动作返回成功不代表业务页面已加载或采集已到底。

示例：

```python
self.ui.click_center({"text": "文本"})
```

### ui.tap

```python
self.ui.tap(x, y, jitter_px=3)
```

按屏幕像素坐标点击。

- `x`（位置或关键字参数）：屏幕像素横坐标。
- `y`（位置或关键字参数）：屏幕像素纵坐标。
- `jitter_px=3`（位置或关键字参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

任务取消、超时、账号变化或额度限制可能阻止动作并抛错；动作返回成功不代表业务页面已加载或采集已到底。

示例：

```python
self.ui.tap(100, 200)
```

### ui.swipe

```python
self.ui.swipe(x1, y1, x2, y2, duration_ms=300, jitter_px=3)
```

执行真实滑动并等待手势完成。

- `x1`（位置或关键字参数）：起点横坐标。
- `y1`（位置或关键字参数）：起点纵坐标。
- `x2`（位置或关键字参数）：终点横坐标。
- `y2`（位置或关键字参数）：终点纵坐标。
- `duration_ms=300`（位置或关键字参数）：手势持续毫秒数。
- `jitter_px=3`（位置或关键字参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

任务取消、超时、账号变化或额度限制可能阻止动作并抛错；动作返回成功不代表业务页面已加载或采集已到底。

示例：

```python
self.ui.swipe(500, 1500, 500, 500)
```

### ui.long_press

```python
self.ui.long_press(x, y, duration_ms=600, jitter_px=3)
```

执行真实触屏长按。

- `x`（位置或关键字参数）：屏幕像素横坐标。
- `y`（位置或关键字参数）：屏幕像素纵坐标。
- `duration_ms=600`（位置或关键字参数）：长按毫秒数。
- `jitter_px=3`（位置或关键字参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

示例：

```python
self.ui.long_press(100, 200)
```

### ui.click_text

```python
self.ui.click_text(text, contains=False, index=0, jitter_px=3, /)
```

按控件文本点击。

- `text`（仅位置参数）：待匹配或输入的字符串。
- `contains=False`（仅位置参数）：True 表示包含匹配，False 表示精确匹配。
- `index=0`（仅位置参数）：同类匹配的序号，从 0 开始。
- `jitter_px=3`（仅位置参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.ui.click_text("文本")
```

### ui.click_id

```python
self.ui.click_id(viewId, index=0, jitter_px=3, /)
```

按资源 ID 点击控件。

- `viewId`（仅位置参数）：完整资源 ID，如 com.example.app:id/search。
- `index=0`（仅位置参数）：同类匹配的序号，从 0 开始。
- `jitter_px=3`（仅位置参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.ui.click_id("com.example.app:id/search")
```

### ui.click_desc

```python
self.ui.click_desc(desc, contains=False, index=0, jitter_px=3, /)
```

按内容描述点击。

- `desc`（仅位置参数）：控件内容描述。
- `contains=False`（仅位置参数）：True 表示包含匹配，False 表示精确匹配。
- `index=0`（仅位置参数）：同类匹配的序号，从 0 开始。
- `jitter_px=3`（仅位置参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.ui.click_desc("描述")
```

### ui.set_text_by_id

```python
self.ui.set_text_by_id(viewId, value, index=0, /)
```

按资源 ID 输入。

- `viewId`（仅位置参数）：控件的完整资源 ID。
- `value`（仅位置参数）：待输入文本。
- `index=0`（仅位置参数）：同类匹配的序号，从 0 开始。

返回：bool

此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.ui.set_text_by_id("com.example.app:id/input", "内容")
```

### ui.set_text_by_text

```python
self.ui.set_text_by_text(text, value, contains=False, index=0, /)
```

按原有文本定位后输入。

- `text`（仅位置参数）：待匹配或输入的字符串。
- `value`（仅位置参数）：待输入文本。
- `contains=False`（仅位置参数）：True 表示包含匹配，False 表示精确匹配。
- `index=0`（仅位置参数）：同类匹配的序号，从 0 开始。

返回：bool

此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.ui.set_text_by_text("提示文本", "内容")
```

### ui.wait_text

```python
self.ui.wait_text(text, timeoutSeconds=10, /)
```

等待包含指定文本的控件出现；超时返回 False。

- `text`（仅位置参数）：待匹配或输入的字符串。
- `timeoutSeconds=10`（仅位置参数）：等待秒数；同时受当前任务剩余时间限制。

返回：bool

此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.ui.wait_text("文本", 10)
```

### ui.wait_gone_text

```python
self.ui.wait_gone_text(text, timeoutSeconds=10, /)
```

等待包含指定文本的控件消失；超时返回 False。

- `text`（仅位置参数）：待匹配或输入的字符串。
- `timeoutSeconds=10`（仅位置参数）：等待秒数；同时受当前任务剩余时间限制。

返回：bool

此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.ui.wait_gone_text("加载中", 10)
```

### ui.scroll_down

```python
self.ui.scroll_down(jitter_px=3)
```

在可见纵向容器内向下滑动；无法定位容器时使用屏幕中部。

- `jitter_px=3`（位置或关键字参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

返回 False 或界面不变都不能单独作为“采集到底”的证明。

示例：

```python
self.ui.scroll_down()
```

### ui.scroll_up

```python
self.ui.scroll_up(jitter_px=3)
```

在可见纵向容器内向上滑动。

- `jitter_px=3`（位置或关键字参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

示例：

```python
self.ui.scroll_up()
```

### ui.back

```python
self.ui.back()
```

执行系统返回键。

返回：None

示例：

```python
self.ui.back()
```

### ui.home

```python
self.ui.home()
```

回到桌面。

返回：None

示例：

```python
self.ui.home()
```

### ui.dump

```python
self.ui.dump()
```

导出可见节点，需要 json.loads 转换后遍历。

返回：str：JSON 数组

例如 nodes = json.loads(self.ui.dump())；文件顶部需 import json。

示例：

```python
self.ui.dump()
```

### ui.screenshot

```python
self.ui.screenshot(name="", /)
```

将 PNG 截图保存到应用私有目录并返回路径。

- `name=""`（仅位置参数）：可选截图名称；空字符串自动生成。

返回：str：图片路径

需要 Android 11+；系统截图频率限制会在 5 秒预算内重试。 此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.ui.screenshot()
```

### ui.launch_app

```python
self.ui.launch_app(package_name, /)
```

兼容接口：打开应用的桌面入口。

- `package_name`（仅位置参数）：已安装应用的完整包名，如 com.example.app。

返回：bool

新脚本也可以使用 self.app.open 取得更详细的状态。 此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.ui.launch_app("com.example.app")
```

### ui.open_xhs_deeplink

```python
self.ui.open_xhs_deeplink(url, /)
```

兼容接口：交给小红书打开笔记或用户页。

- `url`（仅位置参数）：仅支持 xhsdiscover://item/<id> 或 xhsdiscover://user/<id>。

返回：bool

此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.ui.open_xhs_deeplink("xhsdiscover://item/笔记ID")
```

### ui.foreground_package

```python
self.ui.foreground_package()
```

获取当前无障碍活动窗口包名；切换期间可能为空。

返回：str

示例：

```python
self.ui.foreground_package()
```

## HOOK 镜像 (hook)

需要 hook 能力及目标 APP 注入、规则确认

### hook.poll

```python
self.hook.poll(host="", path="", timeout=3)
```

消费一条匹配镜像；正常等待超时返回 None。

- `host=""`（位置或关键字参数）：主机过滤；空字符串不限。
- `path=""`（位置或关键字参数）：接口路径过滤；空字符串不限。
- `timeout=3`（位置或关键字参数）：等待秒数；同时受当前任务剩余时间限制。

返回：dict | None

示例：

```python
self.hook.poll("", "/api/items", timeout=3)
```

### hook.wait

```python
self.hook.wait(host="", path="", timeout_seconds=15, /)
```

消费一条镜像并返回 JSON 字符串；超时抛错。

- `host=""`（仅位置参数）：主机过滤；空字符串不限。
- `path=""`（仅位置参数）：路径过滤；空字符串不限。
- `timeout_seconds=15`（仅位置参数）：等待秒数；同时受当前任务剩余时间限制。

返回：str：JSON

需要 json.loads 转换；通常优先使用 poll 直接取得 dict。 此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.hook.wait("", "/api/items", 15)
```

### hook.latest

```python
self.hook.latest(host="", path="", /)
```

查看最新一条镜像，不消费。

- `host=""`（仅位置参数）：主机过滤。
- `path=""`（仅位置参数）：路径过滤。

返回：str：JSON | None

此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.hook.latest()
```

### hook.clear

```python
self.hook.clear()
```

清空当前目标 APP 的旧镜像缓冲。

返回：None

示例：

```python
self.hook.clear()
```

### hook.stats

```python
self.hook.stats()
```

查看接收、规则就绪、缓冲及丢弃计数。

返回：str：JSON

可用 json.loads 转换；接收通道启动不代表真实采集成功。

示例：

```python
self.hook.stats()
```

### hook.await_ready

```python
self.hook.await_ready(timeout_seconds=15, /)
```

等待目标 APP 确认当前 HOOK 规则；未就绪超时会抛错。

- `timeout_seconds=15`（仅位置参数）：等待秒数；同时受当前任务剩余时间限制。

返回：bool：成功为 True

此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
self.hook.await_ready(15)
```

## 识图 / OCR (vision)

自动截屏、点击需要 accessibility；识别已有图片无需此能力

### vision.find_image

```python
self.vision.find_image(template, threshold=0.9, region=None, screenshot_path=None)
```

按模板在图片中查找，返回 bounds / x / y / score；未找到返回 None。

- `template`（位置或关键字参数）：模板图片路径，也支持含 image_base64 的 PNG 模板 JSON；相对当前脚本版本目录。
- `threshold=0.9`（位置或关键字参数）：模板匹配阈值，0~1；要求相同像素尺寸，不自动缩放。
- `region=None`（位置或关键字参数）：可选截图像素区域 dict：left / top / right / bottom；right、bottom 为排他边界。
- `screenshot_path=None`（位置或关键字参数）：已有图片路径；None 自动截屏。相对路径以当前脚本版本目录为基准。

返回：dict | None

示例：

```python
self.vision.find_image("images/button.png", threshold=0.9)
```

### vision.click_image

```python
self.vision.click_image(template, threshold=0.9, region=None, jitter_px=3)
```

在当前屏幕找图并点击匹配区域，未找到返回 False。

- `template`（位置或关键字参数）：模板图片路径，也支持含 image_base64 的 PNG 模板 JSON；相对当前脚本版本目录。
- `threshold=0.9`（位置或关键字参数）：模板匹配阈值，0~1；要求相同像素尺寸，不自动缩放。
- `region=None`（位置或关键字参数）：可选截图像素区域 dict：left / top / right / bottom；right、bottom 为排他边界。
- `jitter_px=3`（位置或关键字参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

示例：

```python
self.vision.click_image("images/button.png", threshold=0.9)
```

### vision.ocr

```python
self.vision.ocr(screenshot_path=None, region=None)
```

本地识别中文和拉丁文字，返回 text / blocks / width / height 等信息。

- `screenshot_path=None`（位置或关键字参数）：已有图片路径；None 自动截屏。相对路径以当前脚本版本目录为基准。
- `region=None`（位置或关键字参数）：可选截图像素区域 dict：left / top / right / bottom；right、bottom 为排他边界。

返回：dict

示例：

```python
self.vision.ocr()
```

### vision.find_text

```python
self.vision.find_text(text, contains=False, index=0, region=None, screenshot_path=None)
```

通过 OCR 查找文字及像素位置，未找到返回 None。

- `text`（位置或关键字参数）：待匹配或输入的字符串。
- `contains=False`（位置或关键字参数）：True 表示包含匹配，False 表示精确匹配。
- `index=0`（位置或关键字参数）：同类匹配的序号，从 0 开始。
- `region=None`（位置或关键字参数）：可选截图像素区域 dict：left / top / right / bottom；right、bottom 为排他边界。
- `screenshot_path=None`（位置或关键字参数）：已有图片路径；None 自动截屏。相对路径以当前脚本版本目录为基准。

返回：dict | None

示例：

```python
self.vision.find_text("文本", contains=False)
```

### vision.click_text

```python
self.vision.click_text(text, contains=False, index=0, region=None, jitter_px=3)
```

在当前屏幕 OCR 找到文字后点击；未找到返回 False。

- `text`（位置或关键字参数）：待匹配或输入的字符串。
- `contains=False`（位置或关键字参数）：True 表示包含匹配，False 表示精确匹配。
- `index=0`（位置或关键字参数）：同类匹配的序号，从 0 开始。
- `region=None`（位置或关键字参数）：可选截图像素区域 dict：left / top / right / bottom；right、bottom 为排他边界。
- `jitter_px=3`（位置或关键字参数）：点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。

返回：bool

示例：

```python
self.vision.click_text("文本", contains=False)
```

## 任务与上传 (tasks)

使用当前执行器身份和任务权限

### tasks.list

```python
self.tasks.list(biz_code="", level=None, status="", cursor=0, limit=100)
```

查询一页授权任务；空业务编码使用当前业务。

- `biz_code=""`（位置或关键字参数）：业务编码；空字符串的默认含义见命令说明。
- `level=None`（位置或关键字参数）：None 表示全部级别；0 跟任务、1 一级、2 二级。
- `status=""`（位置或关键字参数）：pending / running / success / fail；空字符串不限状态。
- `cursor=0`（位置或关键字参数）：上一页返回的 nextCursor，首次从 0 开始。
- `limit=100`（位置或关键字参数）：每页数量，1~100。

返回：dict：items / nextCursor / hasMore

示例：

```python
self.tasks.list(biz_code="", level=None)
```

### tasks.iter

```python
self.tasks.iter(biz_code="", level=None, status="", cursor=0, limit=100)
```

逐页遍历匹配任务，自动检查游标是否前进。

- `biz_code=""`（位置或关键字参数）：业务编码；空字符串的默认含义见命令说明。
- `level=None`（位置或关键字参数）：None 表示全部级别；0 跟任务、1 一级、2 二级。
- `status=""`（位置或关键字参数）：pending / running / success / fail；空字符串不限状态。
- `cursor=0`（位置或关键字参数）：上一页返回的 nextCursor，首次从 0 开始。
- `limit=100`（位置或关键字参数）：每页数量，1~100。

返回：任务 dict 的迭代器

示例：

```python
self.tasks.iter(biz_code="", level=None)
```

### tasks.create_detail

```python
self.tasks.create_detail(detail_id, parent_id=None, biz_code="", name="", params=None, source_word="")
```

创建相邻下一级详情任务；新任务等待来源任务成功。

- `detail_id`（位置或关键字参数）：必填详情资源 ID，最长 256 字。
- `parent_id=None`（位置或关键字参数）：默认以当前任务为父；跟任务创建一级，一级创建二级。兼容跟任务指定其已启用一级子任务创建二级。
- `biz_code=""`（位置或关键字参数）：业务编码；空字符串的默认含义见命令说明。
- `name=""`（位置或关键字参数）：任务名称，最长 128 字。
- `params=None`（位置或关键字参数）：详情任务参数 dict，序列化后最长 4000 字（包含后端调度字段）。
- `source_word=""`（位置或关键字参数）：来源关键词，最长 256 字；由业务脚本明确提供。

返回：dict：taskId / created / duplicate / collected / level / requestedLevel / parentTaskId

每次调用处理一个 ID；批量需在脚本中循环。资源去重可复用原任务的实际层级，不重置已采资源。空业务编码使用父任务业务。

示例：

```python
self.tasks.create_detail("详情ID", params={"action": "detail"}, source_word="")
```

### tasks.upload

```python
self.tasks.upload(data, *, record_key, resource_id="", source_word="", source_url="")
```

上传一份 JSON 到后端消息队列。

- `data`（位置或关键字参数）：JSON 对象 dict 或数组 list。
- `record_key`（仅关键字参数）：必填的稳定幂等标识，最长 128 字；同一次任务轮次重试须保持原标识和原数据。
- `resource_id=""`（仅关键字参数）：资源 ID，最长 256 字；资源去重按后台业务配置执行。
- `source_word=""`（仅关键字参数）：来源关键词，最长 256 字；由业务脚本明确提供。
- `source_url=""`（仅关键字参数）：来源 HTTP(S) URL，不含登录凭据；用于接口队列路由。完整 HOOK 事件可自动取 request.url，显式覆盖须为同端点。

返回：dict：confirmed / duplicate / skipped / messageId 等

- `confirmed`：bool：消息队列已确认；同 record_key 的已确认投递重放仍为 True。
- `duplicate`：bool：可能是同键投递重放，也可能是资源已采跳过；不能仅凭此字段判断失败或新增。
- `skipped`：bool：True 且 reason=already_collected 表示资源已采，本次没有新上传。
- `reason`：str：资源已采跳过时为 already_collected，其余成功结果为空字符串。
- `published`：bool：本次新投递且获得确认时为 True；已确认重放与资源跳过为 False。
- `messageId`：str：投递标识。按同一逻辑批次和 record_key 计数一次，重试回执不能重复累加。

一次调用提交一份 JSON（对象或数组），不会自动逐元素拆分或合并多次响应。UTF-8 正文最多 20 MiB；需要 MQ 明确确认或后端确认资源已采才接受结果。内置命令不自动重试，重试、批次和调用时机由脚本决定。

示例：

```python
self.tasks.upload(data, record_key="record-001", source_url="https://api.example.com/items")
```

### tasks.upload_capture

```python
self.tasks.upload_capture(capture, *, record_key, resource_id="", source_word="", source_url="")
```

上传 HOOK 事件的完整 JSON 响应体，不上传请求头和响应头。

- `capture`（位置或关键字参数）：同一条完整 HOOK 事件 dict，包含 request.url 与 response.body。
- `record_key`（仅关键字参数）：必填的稳定幂等标识，最长 128 字；同一次任务轮次重试须保持原标识和原数据。
- `resource_id=""`（仅关键字参数）：资源 ID，最长 256 字；资源去重按后台业务配置执行。
- `source_word=""`（仅关键字参数）：来源关键词，最长 256 字；由业务脚本明确提供。
- `source_url=""`（仅关键字参数）：来源 HTTP(S) URL，不含登录凭据；用于接口队列路由。完整 HOOK 事件可自动取 request.url，显式覆盖须为同端点。

返回：dict：confirmed / duplicate / skipped / messageId 等

- `confirmed`：bool：消息队列已确认；同 record_key 的已确认投递重放仍为 True。
- `duplicate`：bool：可能是同键投递重放，也可能是资源已采跳过；不能仅凭此字段判断失败或新增。
- `skipped`：bool：True 且 reason=already_collected 表示资源已采，本次没有新上传。
- `reason`：str：资源已采跳过时为 already_collected，其余成功结果为空字符串。
- `published`：bool：本次新投递且获得确认时为 True；已确认重放与资源跳过为 False。
- `messageId`：str：投递标识。按同一逻辑批次和 record_key 计数一次，重试回执不能重复累加。

一次调用提交一份 JSON（对象或数组），不会自动逐元素拆分或合并多次响应。UTF-8 正文最多 20 MiB；需要 MQ 明确确认或后端确认资源已采才接受结果。内置命令不自动重试，重试、批次和调用时机由脚本决定。 已截断、省略或非 JSON 的正文会被拒绝。

示例：

```python
self.tasks.upload_capture(capture, record_key="record-001", resource_id="资源ID")
```

## 启动初始化 (init)

仅 init.py 的 initialize(ctx)；没有任务和界面操作能力

### init.getBizCode

```python
ctx.getBizCode()
```

取得正在初始化的业务编码。

返回：str

示例：

```python
ctx.getBizCode()
```

### init.log

```python
ctx.log(line, /)
```

写入执行器启动日志。

- `line`（仅位置参数）：初始化日志内容。

返回：None

initialize(ctx) 不能执行采集循环；超过 15 秒会阻止继续执行任务，等待初始化线程退出。 此方法直接调用 JVM，仅支持按顺序传入位置参数，不接受关键字参数。

示例：

```python
ctx.log("初始化完成")
```
