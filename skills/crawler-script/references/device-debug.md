# 设备诊断与 UI 调试

远端 MCP 资源：`crawler://skills/crawler-script/device-debug`。只操作当前授权目标，使用实际发现的工具及 inputSchema。能看到设备列表或执行业务不代表有读取屏幕权限；当前设备调试属于管理员能力。

## 观察当前页面

用户要求查看、排障或只读诊断时，按需执行：

1. `device_list` 确认目标设备，`device_capabilities` 核实控制连接、无障碍、截图、ROOT、HOOK 与当前任务状态。采集心跳在线不等于控制通道已连通，旧 APK 可能只有心跳。
2. 优先 `device_snapshot` 同时取得图与树，必要时使用 `device_screenshot/device_ui_tree/device_ui_query/device_app_state`。截图与树先后采集，检查 `stable/truncated/reasons`、前台包和旋转，不能承诺同一帧。
3. 控件树遗漏自绘文本时结合截图和 `device_ocr`。HOOK 只读诊断用 `device_hook_status`，不消费或清空镜像，不返回原始请求凭据。

观察型快照可在任务运行中取得，页面可能随任务变化。只读请求不取得调试占用，不点击、输入、滚动、打开/停止 App，也不替用户开启远程调试服务或修改设备配置。未连接、能力不足或 401/403 时说明实际限制，不能靠改 Token、换账号或调用写动作来解决。

## 有授权的交互

用户已授权需要的 UI/App 调试时，空闲设备先 `device_debug_acquire` 取得租约，再调用对应交互工具。正在采集时会拒绝接管；不能通过 `task_pause` 宣称当前轮次已停止，不擅自强停任务或执行器。已有授权允许等待当前轮次结束后再调试，但不允许中断它。

- `device_ui_action` 提供点击、长按、输入、滑动、滚动、返回和主页。优先选择器或当前 `snapshotId+nodeId`，核对前台包和现场，操作后重新取得快照。
- `device_app_open/stop/restart` 沿用包名、ROOT 和系统应用限制。结果区分受理、前台确认和 HOOK 就绪；打开深链不证明到达正确业务页。
- `device_template_register` 需要调试占用和真实模板数据；模板最多 32 KiB，设备内有数量限制并约 10 分钟过期。`device_find_image` 使用当前环境的 `snapshotId/templateId`，不传手机绝对路径。不能把识别结果自动视为点击授权。
- 调试完成或遇到无法继续的失败后，释放本次取得的租约。断线、到期或撤权后旧租约不再有效，重新接管仍须符合当前授权。

设备工具的租约、字段名和毫秒参数只用于 MCP 控制面；写脚本时重新查询 `self.ui/app/vision` 的 Python SDK，不能直接复用设备工具参数。

## 坐标、暂存对象与回执

UI 树 `bounds_px`、OCR 和识图 `region={left,top,right,bottom}` 使用显示器物理像素，不是缩放截图显示尺寸。查看 `display/image/rotation` 等实际坐标信息，先换算再操作。高分辨率模板搜索超过预算时可按已有授权缩小只读 region；不取消预算、不自动点击。

节点只在当前快照有效，快照、模板和图片还有设备、连接代次和短时 TTL 约束。截图受 Android 11+、无障碍、受保护窗口及系统限频影响；树中密码文字和已识别区域会遮盖，但不保证覆盖所有自绘敏感内容。现场数据只用于本次任务，不写进长期示例或日志。

写命令用新的唯一 `idempotencyKey`，同键绑定相同设备及原参数。提交返回 `accepted/running` 时，保存原 `operationId`，用 `device_operation_get` 查最终结果；`waitMs` 最多 25000。`unknown`、断线或超时可能已经执行，先查原回执并重新观察现场，不换键自动重复点击、输入或 App 控制。结果已过期也不会自动重做原动作。

MCP 调试只支持已公开能力，不提供任意 shell/Python 执行。调试成功、获取图树、定位或点击正确都只是局部证据，不能代替候选包的实际采集验收。
