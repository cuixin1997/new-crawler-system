const labels = {
  log: '记录日志', sleep: '等待秒数', timeout_reached: '任务已超时', remaining_seconds: '剩余秒数', progress: '上报业务进度', spawn_child: '创建子任务',
  params: '任务参数字典', task_id: '任务编号', run_count: '执行轮次', level: '任务级别', parent_task_id: '父任务编号', biz_code: '业务编码',
  timeout_seconds: '超时秒数', name: '任务名称', ui: '无障碍对象', hook: 'HOOK 对象', app: '应用对象', vision: '识别对象', tasks: '任务接口对象',
  open: '打开应用', stop: '停止应用', restart: '重启应用', open_url: '打开链接', is_installed: '是否已安装', foreground_package: '前台应用包名', wait_foreground: '等待应用前台', info: '查询应用信息',
  find_all: '查找控件', wait_for: '等待控件', set_text: '输入文本', click_center: '点击控件中心', tap: '点击坐标', swipe: '滑动', long_press: '长按', click_text: '点击文本', click_id: '按 ID 点击', click_desc: '按描述点击',
  set_text_by_id: '按 ID 输入', set_text_by_text: '按原文本输入', wait_text: '等待文本出现', wait_gone_text: '等待文本消失', scroll_down: '向下滑动', scroll_up: '向上滑动', back: '返回', home: '回到桌面', dump: '读取界面节点', screenshot: '截屏', launch_app: '启动应用（兼容）', open_xhs_deeplink: '小红书页面跳转',
  poll: '读取一条镜像', wait: '等待镜像（JSON）', latest: '查看最新镜像', clear: '清空旧镜像', stats: '镜像通道统计', await_ready: '等待 HOOK 就绪',
  find_image: '模板找图', click_image: '找图并点击', ocr: '识别屏幕文字', find_text: 'OCR 查找文字',
  list: '查询一页任务', iter: '遍历授权任务', create_detail: '创建下级详情任务', upload: '上传 JSON', upload_capture: '上传镜像响应', getBizCode: '初始化业务编码',
};
export const labelFor = (command) => command.id === 'vision.click_text' ? 'OCR 文字点击' : labels[command.name] || command.name;

export function defaultCode(parameter) {
  if (parameter.label.includes('=')) return parameter.label.slice(parameter.label.indexOf('=') + 1);
  const name = parameter.name;
  if (['selector', 'data', 'params'].includes(name)) return name === 'selector' ? '{"text": "搜索"}' : '{}';
  if (name === 'capture') return 'capture';
  if (/^(x|y|x1|x2|y1|y2|seconds|duration_ms)$/.test(name)) return '1';
  if (name === 'package_name') return '"com.example.app"';
  if (name === 'url') return '"https://example.com/"';
  if (name === 'record_key') return '"record-001"';
  if (name === 'stage') return '"search"';
  return '""';
}

export const parameterLabels = { text: '文本', msg: '日志内容', seconds: '秒数', package_name: '应用包名', selector: '控件选择器', value: '输入内容',
  stage: '业务阶段', scrolls: '累计滑动次数', records: '累计记录数',
  timeout: '超时秒数', timeoutSeconds: '超时秒数', index: '匹配序号', contains: '包含匹配', jitter_px: '点击扰动像素',
  x: '横坐标', y: '纵坐标', x1: '起点横坐标', y1: '起点纵坐标', x2: '终点横坐标', y2: '终点纵坐标', duration_ms: '持续毫秒数',
  data: '上传数据', capture: '镜像事件', record_key: '幂等标识', source_word: '来源关键词', source_url: '来源链接', resource_id: '资源 ID',
  biz_code: '业务编码', name: '名称', params: '任务参数', url: '链接', viewId: '控件资源 ID', desc: '控件描述' };
