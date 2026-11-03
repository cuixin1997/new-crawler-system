import { COMMAND_GROUPS } from './scriptCommands.js';
import { labelFor, defaultCode, parameterLabels } from './scriptCommandLabels.js';
import { VISUAL_COMMANDS, sdkBlockType, validateWorkspace, workspaceToPython, expressionCode } from './visualPython.js';

export { labelFor };
const sdk = new Map(VISUAL_COMMANDS.map((command) => [sdkBlockType(command), command]));
export const FLOW_COMMANDS = [
  ['py_if', '条件判断'], ['py_for', '遍历循环'], ['py_repeat', '重复指定次数'], ['py_while', '条件循环'],
  ['py_assign', '设置变量'], ['py_update', '更新变量'], ['py_return', '结束函数并返回'], ['py_comment', '注释'],
  ['py_try', '异常处理'], ['py_raise', '抛出异常'], ['py_break', '结束当前循环'], ['py_continue', '进入下一轮'],
  ['py_execute', 'Python 表达式'], ['py_pass', '占位'],
  ['py_call', '函数 / 方法调用'], ['py_docstring', '函数说明'],
].map(([id, title]) => ({ id, title, group: 'flow' }));
export function commandLibrary(receiver) {
  return [{ id: 'flow', title: '流程与变量', commands: FLOW_COMMANDS }, ...COMMAND_GROUPS
    .filter((group) => receiver === 'ctx' ? group.id === 'init' : group.id !== 'init')
    .map((group) => ({ ...group, commands: VISUAL_COMMANDS.filter((item) => item.group === group.id)
      .map((item) => ({ ...item, title: labelFor(item) })) }))];
}
const link = (block) => ({ block });
export const rawExpression = (code) => ({ type: 'py_expression', fields: { CODE: code } });
export function valueCode(block) {
  if (!block) return '';
  return workspaceToPython({ blocks: { blocks: [{ type: 'py_start', inputs: { DO: link({ type: 'py_execute', inputs: { VALUE: link(block) } }) } }] } }).trim();
}
export function inputBlock(block, key) { return block.inputs?.[key]?.block || block.inputs?.[key]?.shadow; }
export function setInput(block, key, value) {
  block.inputs ||= {};
  if (value) block.inputs[key] = link(value); else delete block.inputs[key];
}
export function expressionDraft(block) {
  if (block?.type === 'py_string') return { mode: 'text', value: block.fields?.TEXT || '' };
  if (block?.type === 'py_number') return { mode: 'number', value: String(block.fields?.NUM ?? 0) };
  if (block?.type === 'py_boolean') return { mode: 'boolean', value: block.fields?.VALUE === 'TRUE' ? 'True' : 'False' };
  if (block?.type === 'py_none') return { mode: 'none', value: '' };
  return { mode: 'expression', value: valueCode(block) };
}
export function expressionBlock(mode, value) {
  if (mode === 'text') return { type: 'py_string', fields: { TEXT: value } };
  if (mode === 'none') return { type: 'py_none' };
  if (mode === 'boolean') return { type: 'py_boolean', fields: { VALUE: value === 'True' ? 'TRUE' : 'FALSE' } };
  const code = expressionCode(value);
  if (mode === 'number' && !/^-?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$/.test(code)) throw new Error('请填写有效数字。');
  if (mode === 'number') return { type: 'py_number', fields: { NUM: code } };
  return rawExpression(code);
}
export function defaultValue(parameter) {
  const code = defaultCode(parameter);
  if (/^"[^"\\]*"$/.test(code)) return { type: 'py_string', fields: { TEXT: code.slice(1, -1) } };
  if (code === 'True' || code === 'False') return expressionBlock('boolean', code);
  if (code === 'None') return expressionBlock('none', '');
  if (/^-?\d+(\.\d+)?$/.test(code)) return { type: 'py_number', fields: { NUM: Number(code) } };
  return rawExpression(code);
}
export function createCommand(id, receiver = 'self') {
  const command = VISUAL_COMMANDS.find((item) => item.id === id);
  if (command) return { type: 'py_execute', inputs: { VALUE: link({ type: sdkBlockType(command), fields: { RECEIVER: receiver },
    inputs: Object.fromEntries(command.parameters.filter((p) => !p.label.includes('='))
      .map((p) => [`ARG${command.parameters.indexOf(p)}`, link(defaultValue(p))])) }) } };
  if (id === 'py_call') return { type: 'py_execute', inputs: { VALUE: link({ type: 'py_call', fields: { COUNT: 0 },
    inputs: { CALLEE: link({ type: 'py_variable', fields: { NAME: 'work' } }) } }) } };
  if (id === 'py_docstring') return { type: 'py_execute', inputs: { VALUE: link({ type: 'py_docstring', fields: { CODE: '"""函数说明"""' } }) } };
  const block = { type: id, fields: {}, inputs: {} };
  const input = (key, code) => setInput(block, key, rawExpression(code));
  if (id === 'py_repeat') return { type: 'py_for', fields: { NAME: '_repeat_index' }, inputs: { ITER: link(rawExpression('range(10)')) } };
  if (id === 'py_if') input('TEST', 'True');
  if (id === 'py_while') input('TEST', receiver === 'ctx' ? 'False' : `not ${receiver}.timeout_reached()`);
  if (id === 'py_for') { block.fields.NAME = 'item'; input('ITER', '[]'); }
  if (id === 'py_assign' || id === 'py_update') { block.fields.NAME = 'result'; input('VALUE', id === 'py_assign' ? 'None' : '1'); if (id === 'py_update') block.fields.OP = '+='; }
  if (id === 'py_execute') input('VALUE', 'None');
  if (id === 'py_raise') input('VALUE', 'RuntimeError("执行失败")');
  if (id === 'py_comment') block.fields.TEXT = '说明';
  if (id === 'py_try') Object.assign(block.fields, { CATCH: 'TRUE', TYPE: 'Exception', NAME: 'error' });
  return block;
}
const methodTitles = { get: '读取键值', append: '追加元素', extend: '合并元素', join: '连接文本',
  split: '拆分文本', strip: '去除首尾空白', replace: '替换内容', items: '读取键值对', keys: '读取键', values: '读取值',
  add: '添加元素', update: '更新内容', pop: '取出元素', setdefault: '读取或设置默认值' };
const functionTitles = { str: '转为文本', int: '转为整数', float: '转为小数', bool: '转为布尔值', len: '获取长度',
  list: '转为列表', dict: '转为字典', set: '转为集合', tuple: '转为元组', sorted: '排序', range: '生成范围',
  isinstance: '判断类型', min: '取最小值', max: '取最大值', sum: '求和', enumerate: '遍历序号与元素' };
export function expressionTitle(block) {
  if (!block) return '';
  if (block.type === 'py_group') return expressionTitle(inputBlock(block, 'VALUE'));
  if (sdk.has(block.type)) return labelFor(sdk.get(block.type));
  if (block.type === 'py_call') {
    const callee = inputBlock(block, 'CALLEE');
    if (callee?.type === 'py_member') return methodTitles[callee.fields?.NAME] || `调用方法 ${callee.fields?.NAME || ''}`;
    if (callee?.type === 'py_variable') return functionTitles[callee.fields?.NAME] || `调用函数 ${callee.fields?.NAME || ''}`;
    return '函数 / 方法调用';
  }
  return { py_docstring: '函数说明', py_member: '读取属性', py_subscript: '按下标读取', py_unary: '一元运算',
    py_compare: '条件比较', py_logic: '逻辑判断', py_binary: '计算表达式', py_conditional: '按条件取值' }[block.type] || '';
}
export function describeCommand(block) {
  const call = ['py_execute', 'py_assign'].includes(block.type) ? inputBlock(block, 'VALUE') : null;
  const command = sdk.get(call?.type);
  const flowTitle = FLOW_COMMANDS.find((item) => item.id === block.type)?.title || block.type;
  const nestedTitle = expressionTitle(call || inputBlock(block, ['py_if', 'py_while'].includes(block.type) ? 'TEST' : 'VALUE'));
  return { command, call, title: command ? labelFor(command) : nestedTitle
    ? block.type === 'py_execute' ? nestedTitle : `${flowTitle} · ${nestedTitle}` : flowTitle,
    result: block.type === 'py_assign' && command ? block.fields?.NAME || '' : '' };
}
export function commandSummary(block) {
  try {
    const { command, call, result } = describeCommand(block);
    if (command) return `${result ? `${result} ← ` : ''}${command.parameters.map((p, index) => {
      const value = inputBlock(call, `ARG${index}`); return value ? `${parameterLabels[p.name] || p.name}: ${valueCode(value)}` : '';
    }).filter(Boolean).join('  ')}`;
    const fields = Object.values(block.fields || {}).join(' ');
    const values = Object.entries(block.inputs || {}).filter(([key]) => !BRANCH_KEYS.includes(key))
      .map(([key]) => valueCode(inputBlock(block, key))).join(' ');
    return `${fields} ${values}`.trim();
  } catch { return '参数待完善'; }
}
export const BRANCH_KEYS = ['DO', 'ELSE', 'EXCEPT', 'FINALLY'];
export function branchKeys(block) {
  if (block.type === 'py_if') return ['DO', 'ELSE'];
  if (['py_for', 'py_while'].includes(block.type)) return ['DO'];
  if (block.type === 'py_try') return ['DO', ...((block.fields?.CATCH === 'TRUE' || block.fields?.CATCH === true) ? ['EXCEPT'] : []), 'FINALLY'];
  return [];
}
let sequence = 0;
const freshId = () => `line-${++sequence}`;
function decodeChain(first) {
  const list = [];
  for (let block = first; block; block = block.next?.block) {
    const item = { id: freshId(), block: structuredClone(block), branches: {} };
    delete item.block.next;
    for (const key of BRANCH_KEYS) {
      if (block.inputs?.[key]?.block) item.branches[key] = decodeChain(block.inputs[key].block);
      if (item.block.inputs) delete item.block.inputs[key];
    }
    list.push(item);
  }
  return list;
}
export function workspaceToList(state) {
  validateWorkspace(state);
  if (state.blocks.blocks.length !== 1) throw new Error('旧图形草稿含有未连接的内容，请保留代码并清除草稿，或先导出备份。');
  const root = state.blocks.blocks[0];
  if (root.next) throw new Error('旧图形入口连接无效，请先检查原草稿。');
  return decodeChain(root.inputs?.DO?.block);
}
function encodeChain(items) {
  let first = null, previous;
  for (const item of items) {
    const block = structuredClone(item.block); delete block.next;
    for (const [key, children] of Object.entries(item.branches)) {
      const child = encodeChain(children); if (child) setInput(block, key, child);
    }
    if (previous) previous.next = link(block); else first = block;
    previous = block;
  }
  return first;
}
export function listToWorkspace(items) {
  const first = encodeChain(items);
  return { blocks: { languageVersion: 0, blocks: [{ type: 'py_start', inputs: first ? { DO: link(first) } : {} }] } };
}
export function findLine(items, id) {
  for (let index = 0; index < items.length; index++) {
    const item = items[index]; if (item.id === id) return { item, siblings: items, index };
    for (const children of Object.values(item.branches)) { const found = findLine(children, id); if (found) return found; }
  }
  return null;
}
export function editList(items, action) {
  const next = structuredClone(items), found = findLine(next, action.id);
  if (action.type === 'insert') {
    const item = { id: freshId(), block: structuredClone(action.block), branches: {} };
    if (action.branch && found) { found.item.branches[action.branch] ||= []; found.item.branches[action.branch].push(item); }
    else if (found) found.siblings.splice(found.index + 1, 0, item); else next.push(item);
    return { items: next, id: item.id };
  }
  if (!found) throw new Error('请选择一条命令。');
  if (action.type === 'update') found.item.block = structuredClone(action.block);
  if (action.type === 'delete') found.siblings.splice(found.index, 1);
  if (action.type === 'move') {
    const index = found.index + action.offset;
    if (index >= 0 && index < found.siblings.length) {
      found.siblings.splice(found.index, 1); found.siblings.splice(index, 0, found.item);
    }
  }
  if (action.type === 'duplicate') {
    const copy = structuredClone(found.item);
    const renew = (item) => { item.id = freshId(); Object.values(item.branches).flat().forEach(renew); }; renew(copy);
    found.siblings.splice(found.index + 1, 0, copy); return { items: next, id: copy.id };
  }
  return { items: next, id: action.type === 'delete' ? '' : action.id };
}
