import * as BlocklyModule from 'blockly/core';
import * as Zh from 'blockly/msg/zh-hans';
import { COMMAND_GROUPS } from './scriptCommands.js';
import { VISUAL_COMMANDS, sdkBlockType } from './visualPython.js';

const unwrap = (module) => Reflect.get(module, 'default') || module;
const Blockly = unwrap(BlocklyModule);
Blockly.setLocale(unwrap(Zh));
export { Blockly };
const colors = { task: 210, app: 230, ui: 180, hook: 290, vision: 315, tasks: 35, init: 90 };
const labels = {
  log: '记录日志', sleep: '等待秒数', timeout_reached: '任务已超时', remaining_seconds: '剩余秒数', spawn_child: '创建子任务',
  params: '任务参数字典', task_id: '任务编号', run_count: '执行轮次', level: '任务级别', parent_task_id: '父任务编号', biz_code: '业务编码',
  timeout_seconds: '超时秒数', name: '任务名称', ui: '无障碍对象', hook: 'HOOK 对象', app: '应用对象', vision: '识别对象', tasks: '任务接口对象',
  open: '打开应用', stop: '停止应用', restart: '重启应用', open_url: '打开链接', is_installed: '是否已安装', foreground_package: '前台应用包名', wait_foreground: '等待应用前台', info: '查询应用信息',
  find_all: '查找控件', wait_for: '等待控件', set_text: '输入文本', click_center: '点击控件中心', tap: '点击坐标', swipe: '滑动', long_press: '长按', click_text: '点击文本', click_id: '按 ID 点击', click_desc: '按描述点击',
  set_text_by_id: '按 ID 输入', set_text_by_text: '按原文本输入', wait_text: '等待文本出现', wait_gone_text: '等待文本消失', scroll_down: '向下滑动', scroll_up: '向上滑动', back: '返回', home: '回到桌面', dump: '读取界面节点', screenshot: '截屏', launch_app: '启动应用（兼容）', open_xhs_deeplink: '小红书页面跳转',
  poll: '读取一条镜像', wait: '等待镜像（JSON）', latest: '查看最新镜像', clear: '清空旧镜像', stats: '镜像通道统计', await_ready: '等待 HOOK 就绪',
  find_image: '模板找图', click_image: '找图并点击', ocr: '识别屏幕文字', find_text: 'OCR 查找文字',
  list: '查询一页任务', iter: '遍历授权任务', create_detail: '创建下级详情任务', upload: '上传 JSON', upload_capture: '上传镜像响应', getBizCode: '初始化业务编码',
};
const labelFor = (command) => command.id === 'vision.click_text' ? 'OCR 文字点击' : labels[command.name] || command.name;
const textField = (value) => new Blockly.FieldTextInput(value);
const option = (values) => new Blockly.FieldDropdown(values.map((value) => Array.isArray(value) ? value : [value, value]));
const link = (block) => ({ block });
const raw = (code) => ({ type: 'py_expression', fields: { CODE: code } });
function dataShadow(code) {
  if (/^"[^"\\]*"$/.test(code)) return { type: 'py_string', fields: { TEXT: code.slice(1, -1) } };
  if (/^-?\d+$/.test(code) && Number.isSafeInteger(Number(code))) return { type: 'py_number', fields: { NUM: Number(code) } };
  if (code === 'True' || code === 'False') return { type: 'py_boolean', fields: { VALUE: code === 'True' ? 'TRUE' : 'FALSE' } };
  if (code === 'None') return { type: 'py_none' };
  if (code.startsWith('{')) return { type: 'py_dict', fields: { CODE: code } };
  if (code.startsWith('[')) return { type: 'py_list', fields: { CODE: code } };
  if (/^[A-Za-z_]\w*$/.test(code)) return { type: 'py_variable', fields: { NAME: code } };
  return raw(code);
}

function defaultCode(parameter) {
  if (parameter.label.includes('=')) return parameter.label.slice(parameter.label.indexOf('=') + 1);
  const name = parameter.name;
  if (['selector', 'data', 'params'].includes(name)) return name === 'selector' ? '{"text": "搜索"}' : '{}';
  if (name === 'capture') return 'capture';
  if (/^(x|y|x1|x2|y1|y2|seconds|duration_ms)$/.test(name)) return '1';
  if (name === 'package_name') return '"com.example.app"';
  if (name === 'url') return '"https://example.com/"';
  if (name === 'record_key') return '"record-001"';
  return '""';
}

let registered = false;
export function registerVisualBlocks() {
  if (registered) return;
  registered = true;
  const value = (block, name, title) => block.appendValueInput(name).appendField(title);
  const statement = (block) => { block.setPreviousStatement(true); block.setNextStatement(true); block.setColour(210); };
  const define = (name, init) => { Blockly.Blocks[name] = { init }; };
  define('py_start', function () { this.appendDummyInput().appendField('开始函数流程'); this.appendStatementInput('DO').appendField('执行'); this.setColour(210); this.setDeletable(false); });
  for (const command of VISUAL_COMMANDS) {
    define(sdkBlockType(command), function () {
      this.appendDummyInput().appendField(labelFor(command))
        .appendField(new Blockly.FieldDropdown(command.group === 'init' ? [['初始化 ctx', 'ctx']]
          : [['任务 self', 'self'], ['页面任务', 'self.task'], ['参数 task', 'task']]), 'RECEIVER');
      command.parameters.forEach((parameter, index) => {
        this.appendValueInput(`ARG${index}`).appendField(parameter.label);
      });
      this.setOutput(true); this.setColour(colors[command.group]); this.setTooltip(`${command.signature}\n${command.description}\n返回：${command.returns}`);
    });
  }
  define('py_expression', function () { this.appendDummyInput().appendField('Python 表达式').appendField(textField('None'), 'CODE'); this.setOutput(true); this.setColour(260); });
  define('py_string', function () { this.appendDummyInput().appendField('文本').appendField(textField('内容'), 'TEXT'); this.setOutput(true); this.setColour(160); });
  define('py_number', function () { this.appendDummyInput().appendField('数字').appendField(new Blockly.FieldNumber(0), 'NUM'); this.setOutput(true); this.setColour(230); });
  define('py_boolean', function () { this.appendDummyInput().appendField('布尔值').appendField(option([['真', 'TRUE'], ['假', 'FALSE']]), 'VALUE'); this.setOutput(true); this.setColour(210); });
  define('py_none', function () { this.appendDummyInput().appendField('空值 None'); this.setOutput(true); this.setColour(210); });
  define('py_variable', function () { this.appendDummyInput().appendField('读取变量').appendField(textField('item'), 'NAME'); this.setOutput(true); this.setColour(330); });
  define('py_param', function () {
    this.appendDummyInput().appendField('任务参数').appendField(textField('keyword'), 'KEY')
      .appendField(option([['当前任务', 'self'], ['页面任务', 'self.task'], ['参数 task', 'task']]), 'RECEIVER');
    value(this, 'DEFAULT', '默认值'); this.setOutput(true); this.setColour(330);
  });
  define('py_compare', function () { value(this, 'A', '比较'); this.appendDummyInput().appendField(option(['==', '!=', '<', '<=', '>', '>=', 'in', 'not in', 'is', 'is not']), 'OP'); value(this, 'B', '与'); this.setOutput(true); this.setColour(210); });
  define('py_logic', function () { value(this, 'A', '条件'); this.appendDummyInput().appendField(option([['并且', 'and'], ['或者', 'or']]), 'OP'); value(this, 'B', '条件'); this.setOutput(true); this.setColour(210); });
  for (const [type, title, code] of [['py_list', 'Python 列表', '[]'], ['py_dict', 'Python 字典', '{}']]) define(type, function () {
    this.appendDummyInput().appendField(title).appendField(textField(code), 'CODE'); this.setOutput(true); this.setColour(160);
    this.setTooltip('使用 Python 列表 / 字典语法；布尔值为 True / False，空值为 None。复杂表达式使用 Python 表达式积木。');
  });
  define('py_execute', function () { value(this, 'VALUE', '执行命令'); statement(this); });
  define('py_assign', function () { this.appendDummyInput().appendField('设置变量 / 属性').appendField(textField('result'), 'NAME'); value(this, 'VALUE', '为'); statement(this); this.setColour(330); });
  define('py_update', function () { this.appendDummyInput().appendField('更新变量').appendField(textField('count'), 'NAME').appendField(option(['+=', '-=', '*=', '/=', '//=', '%=']), 'OP'); value(this, 'VALUE', '值'); statement(this); this.setColour(330); });
  define('py_if', function () { value(this, 'TEST', '如果'); this.appendStatementInput('DO').appendField('那么'); this.appendStatementInput('ELSE').appendField('否则（可空）'); statement(this); });
  define('py_while', function () { value(this, 'TEST', '当条件成立时重复'); this.appendStatementInput('DO').appendField('执行'); statement(this); this.setColour(120); });
  define('py_for', function () { this.appendDummyInput().appendField('遍历，当前项命名为').appendField(textField('item'), 'NAME'); value(this, 'ITER', '数据'); this.appendStatementInput('DO').appendField('执行'); statement(this); this.setColour(120); });
  for (const [type, title] of [['py_return', '结束函数并返回（可空）'], ['py_raise', '抛出异常（可空）']]) define(type, function () { value(this, 'VALUE', title); statement(this); });
  define('py_try', function () {
    this.appendStatementInput('DO').appendField('尝试执行');
    this.appendDummyInput().appendField('捕获异常').appendField(new Blockly.FieldCheckbox('TRUE'), 'CATCH')
      .appendField('类型').appendField(textField('Exception'), 'TYPE').appendField('变量（可空）').appendField(textField('error'), 'NAME');
    this.appendStatementInput('EXCEPT').appendField('异常处理'); this.appendStatementInput('FINALLY').appendField('最后执行（可空）'); statement(this); this.setColour(25);
  });
  define('py_comment', function () { this.appendDummyInput().appendField('注释').appendField(textField('说明'), 'TEXT'); statement(this); this.setColour(60); });
  for (const [type, title] of [['py_pass', '占位 pass'], ['py_break', '结束当前循环'], ['py_continue', '继续下一轮循环']]) define(type, function () { this.appendDummyInput().appendField(title); statement(this); });
}

export function visualToolbox(receiver = 'self') {
  const block = (type, fields = {}, inputs = {}) => ({ kind: 'block', type, fields, inputs });
  const rawInput = (code) => ({ shadow: dataShadow(code) });
  const commands = COMMAND_GROUPS.filter((group) => receiver === 'ctx' ? group.id === 'init' : group.id !== 'init').map((group) => ({
    kind: 'category', name: group.title, colour: String(colors[group.id]),
    contents: VISUAL_COMMANDS.filter((command) => command.group === group.id).map((command) => {
      const call = { type: sdkBlockType(command), fields: { RECEIVER: receiver }, inputs: Object.fromEntries(command.parameters
        .map((parameter, index) => [`ARG${index}`, rawInput(defaultCode(parameter))])) };
      return command.kind === 'method' ? block('py_execute', {}, { VALUE: link(call) }) : { kind: 'block', ...call };
    }),
  }));
  return { kind: 'categoryToolbox', contents: [
    { kind: 'category', name: '流程控制', colour: '120', contents: [
      block('py_execute', {}, { VALUE: rawInput('None') }), block('py_if', {}, { TEST: rawInput('True') }),
      block('py_while', {}, { TEST: rawInput(receiver === 'ctx' ? 'False' : `not ${receiver}.timeout_reached()`) }), block('py_for', {}, { ITER: rawInput('[]') }),
      block('py_try'), block('py_return'), block('py_raise', {}, { VALUE: rawInput('RuntimeError("执行失败")') }), block('py_break'), block('py_continue'), block('py_pass'), block('py_comment'),
    ] },
    { kind: 'category', name: '变量与数据', colour: '330', contents: [
      block('py_assign', {}, { VALUE: rawInput('None') }), block('py_update', {}, { VALUE: rawInput('1') }),
      block('py_variable'), ...(receiver !== 'ctx' ? [block('py_param', { RECEIVER: receiver }, { DEFAULT: rawInput('""') })] : []),
      block('py_string'), block('py_number'), block('py_boolean'), block('py_none'), block('py_list'), block('py_dict'),
      block('py_compare', {}, { A: rawInput('1'), B: rawInput('1') }), block('py_logic', {}, { A: rawInput('True'), B: rawInput('True') }), block('py_expression'),
    ] }, ...commands,
  ] };
}
