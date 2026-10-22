// The supported Python SDK, shared by the reference panel and Monaco providers.
// Parameter names follow the Python wrappers; forwarded JVM methods use positional examples.
export const COMMAND_GROUPS = [
  { id: 'task', title: '基础任务', receiver: 'self', capability: '任务有效期内可用' },
  { id: 'app', title: '应用操作', receiver: 'self.app', capability: '停止 / 重启需要 ROOT' },
  { id: 'ui', title: '无障碍', receiver: 'self.ui', capability: '需要 accessibility 能力及已连接的无障碍服务' },
  { id: 'hook', title: 'HOOK 镜像', receiver: 'self.hook', capability: '需要 hook 能力及目标 APP 注入、规则确认' },
  { id: 'vision', title: '识图 / OCR', receiver: 'self.vision', capability: '自动截屏、点击需要 accessibility；识别已有图片无需此能力' },
  { id: 'tasks', title: '任务与上传', receiver: 'self.tasks', capability: '使用当前执行器身份和任务权限' },
  { id: 'init', title: '启动初始化', receiver: 'ctx', capability: '仅 init.py 的 initialize(ctx)；没有任务和界面操作能力' },
];

const p = (label, description) => ({ label, name: label.replace(/^\*+/, '').split('=')[0], description });
const groupOf = (id) => COMMAND_GROUPS.find((group) => group.id === id);
function method(group, name, parameters, returns, description, snippet, notes = '') {
  const receiver = groupOf(group).receiver;
  const args = parameters.map((parameter) => parameter.label);
  if (group === 'tasks' && ['upload', 'upload_capture'].includes(name)) args.splice(1, 0, '*');
  const signature = `${receiver}.${name}(${args.join(', ')})`;
  return { id: `${group}.${name}`, group, name, kind: 'method', parameters, returns, description, notes,
    signature, snippet, example: `${receiver}.${snippet.replace(/\$\{\d+:([^}]*)\}/g, '$1')}` };
}
function field(name, returns, description, example = `self.${name}`) {
  return { id: `task.${name}`, group: 'task', name, kind: 'property', parameters: [], returns,
    description, notes: '', signature: `self.${name}`, snippet: name, example };
}
const text = p('text', '待匹配或输入的字符串。');
const index = p('index=0', '同类匹配的序号，从 0 开始。');
const contains = p('contains=False', 'True 表示包含匹配，False 表示精确匹配。');
const jitter = p('jitter_px=3', '点击 / 手势的像素扰动半径，0 关闭；无障碍手势范围为 0~64。');
const selector = p('selector', '控件选择器 dict，可组合 text / text_contains / id / desc / desc_contains / class_name，以及 editable / enabled / selected / clickable / visible 布尔条件。');
const packageName = p('package_name', '已安装应用的完整包名，如 com.example.app。');
const timeout = (value = 15, name = 'timeout') => p(`${name}=${value}`, '等待秒数；同时受当前任务剩余时间限制。');
const region = p('region=None', '可选截图像素区域 dict：left / top / right / bottom；right、bottom 为排他边界。');
const screenshot = p('screenshot_path=None', '已有图片路径；None 自动截屏。相对路径以当前脚本版本目录为基准。');
const template = p('template', '模板图片路径，也支持含 image_base64 的 PNG 模板 JSON；相对当前脚本版本目录。');
const threshold = p('threshold=0.9', '模板匹配阈值，0~1；要求相同像素尺寸，不自动缩放。');
const biz = p('biz_code=""', '业务编码；空字符串的默认含义见命令说明。');
const level = p('level=None', 'None 表示全部级别；0 跟任务、1 一级、2 二级。');
const status = p('status=""', 'pending / running / success / fail；空字符串不限状态。');
const cursor = p('cursor=0', '上一页返回的 nextCursor，首次从 0 开始。');
const limit = p('limit=100', '每页数量，1~100。');
const sourceWord = p('source_word=""', '来源关键词，最长 256 字；由业务脚本明确提供。');
const uploadParams = [p('record_key', '必填的稳定幂等标识，最长 128 字；同一次任务轮次重试须保持原标识和原数据。'),
  p('resource_id=""', '资源 ID，最长 256 字；资源去重按后台业务配置执行。'), sourceWord,
  p('source_url=""', '来源 HTTP(S) URL，不含登录凭据；用于接口队列路由。完整 HOOK 事件可自动取 request.url，显式覆盖须为同端点。')];
const uploadNotes = '一次调用提交一份 JSON（对象或数组），不会自动逐元素拆分或合并多次响应。UTF-8 正文最多 20 MiB；需要 MQ 明确确认或后端确认资源已采才接受结果。内置命令不自动重试，重试、批次和调用时机由脚本决定。';
const actionNotes = '任务取消、超时、账号变化或额度限制可能阻止动作并抛错；动作返回成功不代表业务页面已加载或采集已到底。';

export const COMMANDS = [
  method('task', 'log', [p('msg', '日志内容，会转为字符串。')], 'None', '写入执行器日志及当前任务日志。', 'log("${1:消息}")'),
  method('task', 'sleep', [p('seconds', '0~3600 的秒数，可以是小数。')], 'None', '分段等待；取消或超时会中断等待。', 'sleep(${1:1})'),
  method('task', 'timeout_reached', [], 'bool', '检查任务是否取消或已经超时。', 'timeout_reached()'),
  method('task', 'remaining_seconds', [], 'int', '取得任务剩余秒数。', 'remaining_seconds()'),
  method('task', 'progress', [p('stage', '当前阶段：preparing / search / note / user / parsing / uploading / details / cooldown / finishing。'),
    p('scrolls=0', '本轮累计真实滑动次数，0~1000000000。'), p('records=0', '本轮累计采集记录数，0~1000000000。')], 'None',
  '上报真实业务进度。', 'progress("${1:search}", scrolls=${2:0}, records=${3:0})', '计数按本轮累计最大值记录；相同计数、阶段变化、日志或心跳不会延长租期。旧运行上下文未提供 reportProgress 时不执行上报。'),
  method('task', 'spawn_child', [p('name=""', '子任务名称。'), p('params=None', '子任务参数 dict；None 使用空对象。'), biz,
    p('interval_seconds=0', '重复执行间隔秒数；0 为一次性任务。')], 'int：新任务 ID', '申报相邻下一级任务，最多到二级。',
  'spawn_child(name="${1:子任务}", params={"action": "${2:detail}"})', '通用派生接口；不会自动添加“来源任务成功后才可执行”的依赖。需要资源去重与来源成功依赖时使用 tasks.create_detail。'),
  method('task', 'setup', [], 'None', '可选：重写此方法，完成每次任务的准备。', 'setup()', '由运行器在 run 前调用；进程 / 包版本初始化写在 init.py。'),
  method('task', 'run', [], '任意可序列化的任务结果', '任务主体，业务类必须重写。', 'run()', '结束返回值会转为结果摘要；原生上报只保留有限长度，不用于上传完整采集数据。'),
  method('task', 'teardown', [p('error=None', '兼容保留参数；当前运行器调用 teardown()，不会自动传入异常。')], 'None', '可选：重写此方法，清理单次任务。', 'teardown()', 'setup / run 抛错也会进入 teardown。'),
  field('params', 'dict', '当前任务参数。', 'keyword = self.params.get("keyword", "")'),
  field('task_id', 'int', '当前任务编号。'), field('run_count', 'int', '当前执行轮次；缺失或为 0 时上传与详情创建会被拒绝。'),
  field('level', 'int', '0 跟任务、1 一级、2 二级；未知为 -1。'), field('parent_task_id', 'int', '上级任务编号；跟任务为 0。'),
  field('biz_code', 'str', '当前业务编码。'), field('timeout_seconds', 'int', '本次任务超时秒数。'), field('name', 'str', '业务任务类的名称，可在子类中覆盖。'),
  field('ctx', 'RunContext', '底层运行上下文；日常脚本优先使用 BaseTask 和各能力门面。'),
  ...['ui', 'hook', 'app', 'vision', 'tasks'].map((name) => field(name, '能力对象', groupOf(name).capability)),

  method('app', 'open', [packageName, timeout()], 'dict', '请求打开应用并返回前台 / HOOK 确认状态。', 'open("${1:com.example.app}")', '检查 foregroundConfirmed 和 hookConfirmed 等返回字段；请求被接受不等于业务页就绪。失败抛 RuntimeError。'),
  method('app', 'stop', [packageName, timeout(10)], 'dict', '通过 ROOT 强停应用，检查系统强停标志，不清除应用数据。', 'stop("${1:com.example.app}")'),
  method('app', 'restart', [packageName, timeout(20)], 'dict', '在同一次总超时内强停再打开应用。', 'restart("${1:com.example.app}")'),
  method('app', 'open_url', [packageName, p('url', '交给指定应用处理的链接。'), timeout()], 'dict', '通过指定应用打开链接。', 'open_url("${1:com.example.app}", "${2:scheme://path}")', '仍须自行判断是否进入目标业务页面。'),
  method('app', 'is_installed', [packageName], 'bool', '查询当前 Android 用户是否安装应用。', 'is_installed("${1:com.example.app}")'),
  method('app', 'foreground_package', [], 'str', '读取无障碍活动窗口包名，无法确认或未连接时为空字符串。', 'foreground_package()'),
  method('app', 'wait_foreground', [packageName, timeout()], 'bool', '等待指定应用成为无障碍活动窗口；超时返回 False。', 'wait_foreground("${1:com.example.app}")'),
  method('app', 'info', [packageName], 'dict', '查询应用信息，未安装时 installed=False。', 'info("${1:com.example.app}")'),

  method('ui', 'find_all', [selector], 'list[dict]', '返回匹配控件列表。', 'find_all({"text": "${1:文本}"})'),
  method('ui', 'wait_for', [selector, timeout(10)], 'dict | None', '等待匹配控件；超时返回 None。', 'wait_for({"text": "${1:文本}"}, timeout=${2:10})'),
  method('ui', 'set_text', [selector, p('value', '输入内容，转成字符串。'), index], 'bool', '给匹配的可编辑控件输入文本。', 'set_text({"editable": True}, "${1:内容}")'),
  method('ui', 'click_center', [selector, index, jitter], 'bool', '在匹配控件中心附近执行真实触屏点击。', 'click_center({"text": "${1:文本}"})', actionNotes),
  method('ui', 'tap', [p('x', '屏幕像素横坐标。'), p('y', '屏幕像素纵坐标。'), jitter], 'bool', '按屏幕像素坐标点击。', 'tap(${1:100}, ${2:200})', actionNotes),
  method('ui', 'swipe', [p('x1', '起点横坐标。'), p('y1', '起点纵坐标。'), p('x2', '终点横坐标。'), p('y2', '终点纵坐标。'), p('duration_ms=300', '手势持续毫秒数。'), jitter], 'bool', '执行真实滑动并等待手势完成。', 'swipe(${1:500}, ${2:1500}, ${3:500}, ${4:500})', actionNotes),
  method('ui', 'long_press', [p('x', '屏幕像素横坐标。'), p('y', '屏幕像素纵坐标。'), p('duration_ms=600', '长按毫秒数。'), jitter], 'bool', '执行真实触屏长按。', 'long_press(${1:100}, ${2:200})'),
  method('ui', 'click_text', [text, contains, index, jitter], 'bool', '按控件文本点击。', 'click_text("${1:文本}")'),
  method('ui', 'click_id', [p('viewId', '完整资源 ID，如 com.example.app:id/search。'), index, jitter], 'bool', '按资源 ID 点击控件。', 'click_id("${1:com.example.app:id/search}")'),
  method('ui', 'click_desc', [p('desc', '控件内容描述。'), contains, index, jitter], 'bool', '按内容描述点击。', 'click_desc("${1:描述}")'),
  method('ui', 'set_text_by_id', [p('viewId', '控件的完整资源 ID。'), p('value', '待输入文本。'), index], 'bool', '按资源 ID 输入。', 'set_text_by_id("${1:com.example.app:id/input}", "${2:内容}")'),
  method('ui', 'set_text_by_text', [text, p('value', '待输入文本。'), contains, index], 'bool', '按原有文本定位后输入。', 'set_text_by_text("${1:提示文本}", "${2:内容}")'),
  method('ui', 'wait_text', [text, timeout(10, 'timeoutSeconds')], 'bool', '等待包含指定文本的控件出现；超时返回 False。', 'wait_text("${1:文本}", ${2:10})'),
  method('ui', 'wait_gone_text', [text, timeout(10, 'timeoutSeconds')], 'bool', '等待包含指定文本的控件消失；超时返回 False。', 'wait_gone_text("${1:加载中}", ${2:10})'),
  method('ui', 'scroll_down', [jitter], 'bool', '在可见纵向容器内向下滑动；无法定位容器时使用屏幕中部。', 'scroll_down()', '返回 False 或界面不变都不能单独作为“采集到底”的证明。'),
  method('ui', 'scroll_up', [jitter], 'bool', '在可见纵向容器内向上滑动。', 'scroll_up()'),
  method('ui', 'back', [], 'None', '执行系统返回键。', 'back()'), method('ui', 'home', [], 'None', '回到桌面。', 'home()'),
  method('ui', 'dump', [], 'str：JSON 数组', '导出可见节点，需要 json.loads 转换后遍历。', 'dump()', '例如 nodes = json.loads(self.ui.dump())；文件顶部需 import json。'),
  method('ui', 'screenshot', [p('name=""', '可选截图名称；空字符串自动生成。')], 'str：图片路径', '将 PNG 截图保存到应用私有目录并返回路径。', 'screenshot()', '需要 Android 11+；系统截图频率限制会在 5 秒预算内重试。'),
  method('ui', 'launch_app', [packageName], 'bool', '兼容接口：打开应用的桌面入口。', 'launch_app("${1:com.example.app}")', '新脚本也可以使用 self.app.open 取得更详细的状态。'),
  method('ui', 'open_xhs_deeplink', [p('url', '仅支持 xhsdiscover://item/<id> 或 xhsdiscover://user/<id>。')], 'bool', '兼容接口：交给小红书打开笔记或用户页。', 'open_xhs_deeplink("xhsdiscover://item/${1:笔记ID}")'),
  method('ui', 'foreground_package', [], 'str', '获取当前无障碍活动窗口包名；切换期间可能为空。', 'foreground_package()'),

  method('hook', 'poll', [p('host=""', '主机过滤；空字符串不限。'), p('path=""', '接口路径过滤；空字符串不限。'), timeout(3)], 'dict | None', '消费一条匹配镜像；正常等待超时返回 None。', 'poll("${1:}", "${2:/api/items}", timeout=${3:3})'),
  method('hook', 'wait', [p('host=""', '主机过滤；空字符串不限。'), p('path=""', '路径过滤；空字符串不限。'), timeout(15, 'timeout_seconds')], 'str：JSON', '消费一条镜像并返回 JSON 字符串；超时抛错。', 'wait("${1:}", "${2:/api/items}", ${3:15})', '需要 json.loads 转换；通常优先使用 poll 直接取得 dict。'),
  method('hook', 'latest', [p('host=""', '主机过滤。'), p('path=""', '路径过滤。')], 'str：JSON | None', '查看最新一条镜像，不消费。', 'latest()'),
  method('hook', 'clear', [], 'None', '清空当前目标 APP 的旧镜像缓冲。', 'clear()'),
  method('hook', 'stats', [], 'str：JSON', '查看接收、规则就绪、缓冲及丢弃计数。', 'stats()', '可用 json.loads 转换；接收通道启动不代表真实采集成功。'),
  method('hook', 'await_ready', [timeout(15, 'timeout_seconds')], 'bool：成功为 True', '等待目标 APP 确认当前 HOOK 规则；未就绪超时会抛错。', 'await_ready(${1:15})'),

  method('vision', 'find_image', [template, threshold, region, screenshot], 'dict | None', '按模板在图片中查找，返回 bounds / x / y / score；未找到返回 None。', 'find_image("${1:images/button.png}", threshold=${2:0.9})'),
  method('vision', 'click_image', [template, threshold, region, jitter], 'bool', '在当前屏幕找图并点击匹配区域，未找到返回 False。', 'click_image("${1:images/button.png}", threshold=${2:0.9})'),
  method('vision', 'ocr', [screenshot, region], 'dict', '本地识别中文和拉丁文字，返回 text / blocks / width / height 等信息。', 'ocr()'),
  method('vision', 'find_text', [text, contains, index, region, screenshot], 'dict | None', '通过 OCR 查找文字及像素位置，未找到返回 None。', 'find_text("${1:文本}", contains=${2:False})'),
  method('vision', 'click_text', [text, contains, index, region, jitter], 'bool', '在当前屏幕 OCR 找到文字后点击；未找到返回 False。', 'click_text("${1:文本}", contains=${2:False})'),

  method('tasks', 'list', [biz, level, status, cursor, limit], 'dict：items / nextCursor / hasMore', '查询一页授权任务；空业务编码使用当前业务。', 'list(biz_code="${1:}", level=${2:None})'),
  method('tasks', 'iter', [biz, level, status, cursor, limit], '任务 dict 的迭代器', '逐页遍历匹配任务，自动检查游标是否前进。', 'iter(biz_code="${1:}", level=${2:None})'),
  method('tasks', 'create_detail', [p('detail_id', '必填详情资源 ID，最长 256 字。'), p('parent_id=None', '默认以当前任务为父；跟任务创建一级，一级创建二级。兼容跟任务指定其已启用一级子任务创建二级。'), biz,
    p('name=""', '任务名称，最长 128 字。'), p('params=None', '详情任务参数 dict，序列化后最长 4000 字（包含后端调度字段）。'), sourceWord],
  'dict：taskId / created / duplicate / collected / level / requestedLevel / parentTaskId', '创建相邻下一级详情任务；新任务等待来源任务成功。',
  'create_detail("${1:详情ID}", params={"action": "${2:detail}"}, source_word="${3:}")', '每次调用处理一个 ID；批量需在脚本中循环。资源去重可复用原任务的实际层级，不重置已采资源。空业务编码使用父任务业务。'),
  method('tasks', 'upload', [p('data', 'JSON 对象 dict 或数组 list。'), ...uploadParams], 'dict：confirmed / duplicate / skipped / messageId 等', '上传一份 JSON 到后端消息队列。',
  'upload(${1:data}, record_key="${2:record-001}", source_url="${3:https://api.example.com/items}")', uploadNotes),
  method('tasks', 'upload_capture', [p('capture', '同一条完整 HOOK 事件 dict，包含 request.url 与 response.body。'), ...uploadParams], 'dict：confirmed / duplicate / skipped / messageId 等', '上传 HOOK 事件的完整 JSON 响应体，不上传请求头和响应头。',
  'upload_capture(${1:capture}, record_key="${2:record-001}", resource_id="${3:资源ID}")', `${uploadNotes} 已截断、省略或非 JSON 的正文会被拒绝。`),

  method('init', 'getBizCode', [], 'str', '取得正在初始化的业务编码。', 'getBizCode()'),
  method('init', 'log', [p('line', '初始化日志内容。')], 'None', '写入执行器启动日志。', 'log("${1:初始化完成}")', 'initialize(ctx) 不能执行采集循环；超过 15 秒会阻止继续执行任务，等待初始化线程退出。'),
];

export const commandsFor = (group) => COMMANDS.filter((command) => command.group === group);
export function commandMarkdown(command) {
  const parameters = command.parameters.map((parameter) => `- \`${parameter.label}\`：${parameter.description}`).join('\n');
  return `\`\`\`python\n${command.signature}\n\`\`\`\n${command.description}\n\n${parameters}\n\n返回：${command.returns}\n\n${groupOf(command.group).capability}${command.notes ? `\n\n${command.notes}` : ''}`;
}
