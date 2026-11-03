import { parser } from '@lezer/python';
import { COMMANDS } from './scriptCommands.js';

export const VISUAL_PREFIX = '_visual/';
export const visualPath = (path) => `${VISUAL_PREFIX}${path}.json`;
export const isPairedVisualFile = (file, files) => file.path.startsWith(VISUAL_PREFIX) && file.path.endsWith('.json')
  && files.some((source) => source.path === file.path.slice(VISUAL_PREFIX.length, -5));
export const sdkBlockType = (command) => `sdk_${command.group}_${command.name}`;
export const VISUAL_COMMANDS = COMMANDS.filter((command) => !['task.setup', 'task.run', 'task.teardown', 'task.ctx'].includes(command.id));
const sdkTypes = new Map(VISUAL_COMMANDS.map((command) => [sdkBlockType(command), command]));
const children = (node) => { const out = []; for (let child = node.firstChild; child; child = child.nextSibling) out.push(child); return out; };
const text = (source, node) => source.slice(node.from, node.to);
const identifier = /^[A-Za-z_]\w*$/;
const keywords = new Set('False None True and as assert async await break class continue def del elif else except finally for from global if import in is lambda nonlocal not or pass raise return try while with yield'.split(' '));
const nameValid = (value) => typeof value === 'string' && identifier.test(value) && !keywords.has(value);
function fail(message) { throw new Error(message); }
function checkedTree(source) {
  const tree = parser.parse(source);
  let error = false;
  tree.iterate({ enter(node) { if (node.type.isError) error = true; } });
  if (error) fail('代码存在语法错误或当前解析器不支持的语法，请先在代码视图检查。源码已保留。');
  return tree.topNode;
}

export function expressionCode(value) {
  const code = String(value ?? '').trim();
  if (!code || /[\r\n]/.test(code)) fail('表达式须填写一行有效 Python；多行表达式请在代码视图编辑。');
  const nodes = children(checkedTree(code));
  if (nodes.length !== 1 || nodes[0].name !== 'ExpressionStatement' || children(nodes[0]).length !== 1)
    fail(`不是单个 Python 表达式：${code.slice(0, 60)}`);
  const cursor = nodes[0].cursor();
  do { if (/^(AwaitExpression|YieldExpression)$/.test(cursor.name)) fail('await / yield 暂不支持普通视图转换，请继续代码编辑。'); } while (cursor.next());
  return code;
}

function targetName(value) {
  const target = String(value).trim();
  const node = children(checkedTree(`${target} = None`))[0];
  if (node?.name !== 'AssignStatement' || children(node).filter((child) => child.name === 'AssignOp').length !== 1)
    fail('赋值目标无效，请使用变量名、对象属性或下标。');
  const first = node.firstChild;
  if (!['VariableName', 'MemberExpression', 'TupleExpression', 'ArrayExpression'].includes(first?.name)) fail('赋值目标无效。');
  return target;
}

export function listPythonTargets(source) {
  const root = checkedTree(source), targets = [];
  function visit(container, className = '', classSource = '') {
    for (const node of children(container)) {
      if (node.name === 'ClassDefinition') {
        const body = children(node).find((child) => child.name === 'Body');
        visit(body, text(source, children(node).find((child) => child.name === 'VariableName')), text(source, node));
      } else if (node.name === 'DecoratedStatement') {
        // Decorators stay in the surrounding source; only a function's body is edited.
        visit(node, className, classSource);
      } else if (node.name === 'FunctionDefinition') {
        const name = text(source, children(node).find((child) => child.name === 'VariableName'));
        const body = children(node).find((child) => child.name === 'Body');
        const headerEnd = source.indexOf('\n', body.from);
        if (headerEnd < 0 || headerEnd >= body.to || source.slice(body.from + 1, headerEnd).trim()) continue;
        const start = headerEnd + 1;
        let end = body.to;
        if (source[end - 1] === '\r' && source[end] === '\n') end++;
        const bodyText = source.slice(start, end);
        const firstCode = bodyText.split('\n').find((line) => line.trim());
        const indent = firstCode?.match(/^[ \t]*/)[0] || '';
        if (!indent || indent.includes('\t')) continue;
        const params = text(source, children(node).find((child) => child.name === 'ParamList'));
        const receiver = name === 'initialize' && /\bctx\b/.test(params) ? 'ctx'
          : className ? (/\bBaseTask\b/.test(classSource.slice(0, classSource.indexOf('\n'))) ? 'self' : 'self.task') : 'task';
        const id = className ? `${className}.${name}` : name;
        const occurrence = targets.filter((target) => target.baseId === id).length;
        targets.push({ id: occurrence ? `${id}#${occurrence + 1}` : id, baseId: id, name, className, start, end,
          indent, receiver, body: bodyText, node: body });
      }
    }
  }
  visit(root);
  return targets;
}

const expr = (value, reason = '此表达式暂未提供专用编辑表单，已保留 Python 原文。') => ({ type: 'py_expression', fields: { CODE: value, REASON: reason } });
const input = (block) => ({ block });
const compareOps = new Set(['==', '!=', '<', '<=', '>', '>=', 'in', 'not in', 'is', 'is not']);
const binaryOps = new Set(['+', '-', '*', '/', '//', '%', '**', '@', '<<', '>>', '&', '|', '^']);
const unaryOps = new Set(['not', '+', '-', '~']);
const binaryOperator = (source, node) => children(node).slice(1, -1).map((part) => text(source, part)).join(' ');
function chain(blocks) {
  const items = blocks.filter(Boolean);
  for (let i = 0; i < items.length - 1; i++) items[i].next = input(items[i + 1]);
  return items[0] || null;
}
function commandForCall(value) {
  const match = value.match(/^(self\.task|self|task|ctx)(?:\.(ui|hook|app|vision|tasks))?\.(\w+)$/);
  if (!match || (match[1] === 'ctx' && match[2])) return null;
  const group = match[1] === 'ctx' ? 'init' : match[2] || 'task';
  const command = VISUAL_COMMANDS.find((item) => item.group === group && item.name === match[3]);
  return command ? { command, receiver: match[1] } : null;
}
function expressionState(source, node) {
  const original = text(source, node);
  if (node.name === 'String' && /^(?:[rRuU]{0,2})(?:"""|''')/.test(original)) {
    if (/[\r\n]/.test(original)) fail('多行文档说明请在 Python 代码视图编辑，避免修改字符串中的原有缩进。源码已保留。');
    return { type: 'py_docstring', fields: { CODE: original } };
  }
  const code = expressionCode(text(source, node));
  if (node.name === 'String' && /^("[^"\\]*"|'[^'\\]*')$/.test(code)) return { type: 'py_string', fields: { TEXT: code.slice(1, -1) } };
  if (node.name === 'Number' && /^\d+(?:\.\d+)?$/.test(code) && Number.isSafeInteger(Number(code))) return { type: 'py_number', fields: { NUM: Number(code) } };
  if (node.name === 'Boolean') return { type: 'py_boolean', fields: { VALUE: code === 'True' ? 'TRUE' : 'FALSE' } };
  if (code === 'None') return { type: 'py_none' };
  if (node.name === 'VariableName' && nameValid(code)) return { type: 'py_variable', fields: { NAME: code } };
  if (node.name === 'DictionaryExpression' || node.name === 'ArrayExpression') return { type: node.name === 'ArrayExpression' ? 'py_list' : 'py_dict', fields: { CODE: code } };
  if (node.name === 'ParenthesizedExpression') {
    const parts = children(node);
    if (parts.length === 3) {
      try { expressionCode(text(source, parts[1])); }
      catch { return expr(code, '括号中的生成器或特殊表达式暂按 Python 原文保留。'); }
      return { type: 'py_group', inputs: { VALUE: input(expressionState(source, parts[1])) } };
    }
  }
  if (node.name === 'CallExpression') {
    const parts = children(node), match = commandForCall(text(source, parts[0]));
    const args = children(parts.find((part) => part.name === 'ArgList')).slice(1, -1);
    const segments = []; let segment = [];
    for (const arg of args) { if (arg.name === ',') { segments.push(segment); segment = []; } else segment.push(arg); }
    if (segment.length) segments.push(segment);
    if (match?.command.kind === 'method') {
      const state = { type: sdkBlockType(match.command), fields: { RECEIVER: match.receiver }, inputs: {} };
      let position = 0, compatible = true; const used = new Set();
      for (const nodes of segments) {
        let index, valueNode;
        if (nodes.length === 3 && nodes[1].name === 'AssignOp' && text(source, nodes[1]) === '=') {
          index = match.command.parameters.findIndex((parameter) => parameter.name === text(source, nodes[0])); valueNode = nodes[2];
        } else if (nodes.length === 1 && nodes[0].name !== '*') { index = position++; valueNode = nodes[0]; }
        else { compatible = false; break; }
        if (index < 0 || index >= match.command.parameters.length || used.has(index)
          || (used.size && index < Math.max(...used))) { compatible = false; break; }
        if (valueNode.name === 'ComprehensionExpression') { compatible = false; break; }
        used.add(index); state.inputs[`ARG${index}`] = input(expressionState(source, valueNode));
      }
      // Omitted arguments must stay omitted, including optional arguments with observable defaults.
      if (compatible) return state;
    }
    const state = { type: 'py_call', fields: { COUNT: segments.length }, inputs: { CALLEE: input(expressionState(source, parts[0])) } };
    for (let index = 0; index < segments.length; index++) {
      const nodes = segments[index]; let kind = 'positional', valueNode;
      if (nodes.length === 3 && nodes[1].name === 'AssignOp' && text(source, nodes[1]) === '=') {
        kind = 'keyword'; state.fields[`NAME${index}`] = text(source, nodes[0]); valueNode = nodes[2];
      } else if (nodes.length === 2 && ['*', '**'].includes(nodes[0].name)) {
        kind = nodes[0].name === '*' ? 'star' : 'kwstar'; valueNode = nodes[1];
      } else if (nodes.length === 1) valueNode = nodes[0];
      else return expr(code, '此调用包含暂未支持的参数写法，已按原顺序保留 Python 原文。');
      if (valueNode.name === 'ComprehensionExpression') return expr(code, '生成器参数暂按 Python 原文保留，避免改变求值方式。');
      state.fields[`KIND${index}`] = kind;
      state.inputs[`ARG${index}`] = input(expressionState(source, valueNode));
    }
    return state;
  }
  if (node.name === 'MemberExpression') {
    const match = commandForCall(code);
    if (match?.command.kind === 'property') return { type: sdkBlockType(match.command), fields: { RECEIVER: match.receiver } };
    const parts = children(node);
    if (parts.length === 3 && parts[1].name === '.' && nameValid(text(source, parts[2])))
      return { type: 'py_member', fields: { NAME: text(source, parts[2]) }, inputs: { OBJECT: input(expressionState(source, parts[0])) } };
    if (parts.length === 4 && parts[1].name === '[' && parts[3].name === ']')
      return { type: 'py_subscript', inputs: { OBJECT: input(expressionState(source, parts[0])), INDEX: input(expressionState(source, parts[2])) } };
    return expr(code, '切片或多维下标暂按 Python 原文保留。');
  }
  if (node.name === 'UnaryExpression') {
    const parts = children(node), op = text(source, parts[0]);
    if (parts.length === 2 && unaryOps.has(op)) return { type: 'py_unary', fields: { OP: op }, inputs: { VALUE: input(expressionState(source, parts[1])) } };
  }
  if (node.name === 'BinaryExpression') {
    const parts = children(node), op = binaryOperator(source, node), left = parts[0], right = parts.at(-1);
    const comparisonChain = compareOps.has(op) && left.name === 'BinaryExpression' && compareOps.has(binaryOperator(source, left));
    const booleanChain = ['and', 'or'].includes(op) && [left, right].some((part) => part.name === 'BinaryExpression' && binaryOperator(source, part) === op);
    if (comparisonChain || booleanChain) return expr(code, '连续比较或连续逻辑运算暂保留原文，确保求值顺序和分组保持一致。');
    const type = compareOps.has(op) ? 'py_compare' : ['and', 'or'].includes(op) ? 'py_logic' : binaryOps.has(op) ? 'py_binary' : null;
    if (type) return { type, fields: { OP: op }, inputs: { A: input(expressionState(source, left)), B: input(expressionState(source, right)) } };
  }
  if (node.name === 'ConditionalExpression') {
    const parts = children(node);
    if (parts.length === 5 && parts[1].name === 'if' && parts[3].name === 'else') return { type: 'py_conditional', inputs: {
      THEN: input(expressionState(source, parts[0])), TEST: input(expressionState(source, parts[2])), ELSE: input(expressionState(source, parts[4])) } };
  }
  return expr(code);
}

export function parsePythonExpression(code) {
  const source = expressionCode(code), statement = children(checkedTree(source))[0];
  return expressionState(source, statement.firstChild);
}

function statements(source, body, loopDepth = 0) {
  const result = [];
  for (const node of children(body)) {
    const parts = children(node);
    if (node.name === ':') continue;
    if (node.name === 'Comment') { result.push({ type: 'py_comment', fields: { TEXT: text(source, node).replace(/^# ?/, '') } }); continue; }
    if (node.name === 'ExpressionStatement') {
      if (parts.length !== 1) fail('暂不支持分号合并的语句；请继续代码编辑。');
      result.push({ type: 'py_execute', inputs: { VALUE: input(expressionState(source, parts[0])) } });
    } else if (node.name === 'AssignStatement') {
      const op = parts.findIndex((part) => part.name === 'AssignOp');
      if (op !== 1 || parts.length !== 3 || text(source, parts[op]) !== '=') fail('暂不支持链式赋值或类型注解赋值；源码已保留。');
      result.push({ type: 'py_assign', fields: { NAME: targetName(text(source, parts[0])) }, inputs: { VALUE: input(expressionState(source, parts[2])) } });
    } else if (node.name === 'UpdateStatement') {
      if (parts.length !== 3) fail('不支持的更新语句。');
      result.push({ type: 'py_update', fields: { NAME: targetName(text(source, parts[0])), OP: text(source, parts[1]) }, inputs: { VALUE: input(expressionState(source, parts[2])) } });
    } else if (node.name === 'ReturnStatement' || node.name === 'RaiseStatement') {
      if (parts.length > 2) fail('暂不支持该 return / raise 语法。');
      result.push({ type: node.name === 'ReturnStatement' ? 'py_return' : 'py_raise', inputs: parts[1] ? { VALUE: input(expressionState(source, parts[1])) } : {} });
    } else if (['PassStatement', 'BreakStatement', 'ContinueStatement'].includes(node.name)) {
      if (node.name !== 'PassStatement' && !loopDepth) fail('break / continue 只能放在循环内。');
      result.push({ type: `py_${node.name.replace('Statement', '').toLowerCase()}` });
    } else if (node.name === 'IfStatement') {
      const branches = []; let elseBody = null;
      for (let i = 0; i < parts.length; i++) {
        if (parts[i].name === 'if' || parts[i].name === 'elif') branches.push({ condition: parts[i + 1], body: parts[i + 2] });
        if (parts[i].name === 'else') elseBody = statements(source, parts[i + 1], loopDepth);
      }
      for (const branch of branches.reverse()) {
        const branchBody = statements(source, branch.body, loopDepth);
        elseBody = { type: 'py_if', inputs: { TEST: input(expressionState(source, branch.condition)),
          ...(branchBody ? { DO: input(branchBody) } : {}),
          ...(elseBody ? { ELSE: input(elseBody) } : {}) } };
      }
      result.push(elseBody);
    } else if (node.name === 'WhileStatement' || node.name === 'ForStatement') {
      if (parts.some((part) => part.name === 'else' || part.name === 'async')) fail('循环 else / async for 暂不支持普通视图转换。');
      const isFor = node.name === 'ForStatement', bodyNode = parts.find((part) => part.name === 'Body');
      const loopBody = statements(source, bodyNode, loopDepth + 1);
      const inIndex = parts.findIndex((part) => part.name === 'in');
      result.push({ type: isFor ? 'py_for' : 'py_while', ...(isFor ? { fields: { NAME: targetName(source.slice(parts[1].from, parts[inIndex].from).trim()) } } : {}),
        inputs: { [isFor ? 'ITER' : 'TEST']: input(expressionState(source, isFor ? parts[inIndex + 1] : parts[1])), ...(loopBody ? { DO: input(loopBody) } : {}) } });
    } else if (node.name === 'TryStatement') {
      if (parts.filter((part) => part.name === 'except').length > 1 || parts.some((part) => part.name === 'else')) fail('第一版暂不转换多个 except 或 try-else；源码已保留。');
      const exceptIndex = parts.findIndex((part) => part.name === 'except'), finallyIndex = parts.findIndex((part) => part.name === 'finally');
      const exceptBody = exceptIndex >= 0 ? parts.slice(exceptIndex + 1).find((part) => part.name === 'Body') : null;
      const exceptType = exceptIndex >= 0 && parts[exceptIndex + 1].name !== 'Body' ? text(source, parts[exceptIndex + 1]) : '';
      const asIndex = parts.findIndex((part) => part.name === 'as');
      const tryBody = statements(source, parts[1], loopDepth), handler = exceptBody && statements(source, exceptBody, loopDepth);
      const final = finallyIndex >= 0 && statements(source, parts[finallyIndex + 1], loopDepth);
      result.push({ type: 'py_try', fields: { TYPE: exceptType, NAME: asIndex >= 0 ? text(source, parts[asIndex + 1]) : '', CATCH: exceptIndex >= 0 ? 'TRUE' : 'FALSE' },
        inputs: { ...(tryBody ? { DO: input(tryBody) } : {}), ...(handler ? { EXCEPT: input(handler) } : {}), ...(final ? { FINALLY: input(final) } : {}) } });
    } else fail(`暂不支持 ${node.name} 的普通视图转换（第 ${source.slice(0, node.from).split('\n').length} 行）；源码已保留，可继续代码编辑。`);
  }
  return chain(result);
}

export function pythonToWorkspace(source, targetId) {
  const target = listPythonTargets(source).find((item) => item.id === targetId);
  if (!target) fail('请选择多行定义的函数或方法；模块其它代码由代码视图编辑。');
  // A trailing inline comment must never be silently moved onto a different statement.
  for (const line of target.body.split('\n')) {
    const trimmed = line.trim();
    if (trimmed && !trimmed.startsWith('#') && line.match(/^[ \t]*/)[0].length < target.indent.length) fail('缩进或函数边界不支持普通视图转换。');
  }
  const flow = statements(source, target.node);
  return { target, workspace: { blocks: { languageVersion: 0, blocks: [{ type: 'py_start', x: 30, y: 30, inputs: flow ? { DO: input(flow) } : {} }] } } };
}

const coreTypes = new Set(['py_start', 'py_expression', 'py_string', 'py_number', 'py_boolean', 'py_none', 'py_variable', 'py_param', 'py_compare', 'py_logic',
  'py_call', 'py_member', 'py_subscript', 'py_unary', 'py_binary', 'py_conditional', 'py_docstring', 'py_group',
  'py_list', 'py_dict', 'py_execute', 'py_assign', 'py_update', 'py_if', 'py_for', 'py_while', 'py_return', 'py_raise', 'py_try', 'py_comment', 'py_pass', 'py_break', 'py_continue']);
export function validateWorkspace(state) {
  const blocks = state?.blocks?.blocks;
  if (!Array.isArray(blocks)) fail('命令数据缺少工作区。');
  let count = 0;
  function visit(block, depth = 0) {
    if (!block || depth > 120 || ++count > 1000) fail('命令列表超过 1000 个节点或嵌套过深。');
    if (!coreTypes.has(block.type) && !sdkTypes.has(block.type)) fail(`不能加载未知命令节点 ${block.type}。`);
    if (block.enabled === false || block.disabledReasons?.length) fail('暂不支持停用命令；请删除对应命令或在代码视图编辑。');
    for (const value of Object.values(block.fields || {})) if (!['string', 'number', 'boolean'].includes(typeof value)) fail('命令字段格式无效。');
    for (const link of [...Object.values(block.inputs || {}), ...(block.next ? [block.next] : [])]) {
      if (link?.block) visit(link.block, depth + 1);
      if (link?.shadow) visit(link.shadow, depth + 1);
    }
  }
  blocks.forEach((block) => visit(block));
  if (blocks.filter((block) => block.type === 'py_start').length !== 1) fail('工作区必须有一个流程入口。');
  return state;
}

export function workspaceToPython(state) {
  validateWorkspace(state);
  const roots = state.blocks.blocks;
  if (roots.length !== 1) fail('旧草稿含有游离内容，请检查草稿后重新转换。');
  const value = (block, key, fallback) => {
    const link = block.inputs?.[key], next = link?.block || link?.shadow;
    if (!next && fallback === undefined) fail(`请填写 ${block.type} 的 ${key} 输入。`);
    return next ? expression(next) : fallback;
  };
  function expression(block) {
    const fields = block.fields || {}, command = sdkTypes.get(block.type);
    if (command) {
      const receiver = fields.RECEIVER || (command.group === 'init' ? 'ctx' : 'self');
      if (!['self', 'self.task', 'task', 'ctx'].includes(receiver) || (command.group === 'init') !== (receiver === 'ctx')) fail('命令接收者无效。');
      const callee = `${receiver}${['task', 'init'].includes(command.group) ? '' : `.${command.group}`}.${command.name}`;
      if (command.kind === 'property') return callee;
      const supplied = command.parameters.map((parameter, index) => {
        const link = block.inputs?.[`ARG${index}`];
        const fallback = parameter.label.includes('=') ? parameter.label.slice(parameter.label.indexOf('=') + 1) : undefined;
        return { parameter, index, present: !!link?.block || !!link?.shadow, code: value(block, `ARG${index}`, fallback) };
      });
      const namedOnly = command.group === 'tasks' && ['upload', 'upload_capture'].includes(command.name);
      let last = supplied.findLastIndex((arg) => arg.present || !arg.parameter.label.includes('='));
      const args = supplied.slice(0, last + 1).map((arg) => namedOnly && arg.index > 0 ? `${arg.parameter.name}=${operand(arg.code)}` : operand(arg.code));
      return `${callee}(${args.join(', ')})`;
    }
    switch (block.type) {
      case 'py_expression': return expressionCode(fields.CODE);
      case 'py_docstring': {
        const code = expressionCode(fields.CODE);
        if (!/^(?:[rRuU]{0,2})(?:"""|''')/.test(code) || children(checkedTree(code))[0]?.firstChild?.name !== 'String') fail('函数说明须为单行三引号字符串。');
        return code;
      }
      case 'py_call': {
        const count = Number(fields.COUNT);
        if (!Number.isInteger(count) || count < 0 || count > 1000) fail('调用参数数量无效。');
        let hasKeyword = false, hasKeywordExpansion = false;
        const keywordNames = new Set();
        const args = Array.from({ length: count }, (_, index) => {
          const kind = fields[`KIND${index}`], code = operand(value(block, `ARG${index}`));
          if (kind === 'positional') {
            if (hasKeyword || hasKeywordExpansion) fail('位置参数必须放在关键字参数和 **展开之前。');
            return code;
          }
          if (kind === 'keyword') {
            const name = fields[`NAME${index}`];
            if (!nameValid(name)) fail('关键字参数名无效。');
            if (keywordNames.has(name)) fail(`关键字参数 ${name} 重复。`);
            keywordNames.add(name); hasKeyword = true;
            return `${name}=${code}`;
          }
          if (kind === 'star') {
            if (hasKeywordExpansion) fail('*展开必须放在 **展开之前。');
            return `*${code}`;
          }
          if (kind === 'kwstar') { hasKeywordExpansion = true; return `**${code}`; }
          fail('调用参数类型无效。');
        });
        return expressionCode(`${postfix(value(block, 'CALLEE'))}(${args.join(', ')})`);
      }
      case 'py_member': if (!nameValid(fields.NAME)) fail('属性名称无效。'); return `${postfix(value(block, 'OBJECT'))}.${fields.NAME}`;
      case 'py_subscript': return `${postfix(value(block, 'OBJECT'))}[${operand(value(block, 'INDEX'))}]`;
      case 'py_unary': if (!unaryOps.has(fields.OP)) fail('一元运算符无效。'); return `(${fields.OP}${fields.OP === 'not' ? ' ' : ''}${operand(value(block, 'VALUE'))})`;
      case 'py_binary': if (!binaryOps.has(fields.OP)) fail('算术运算符无效。'); return `(${operand(value(block, 'A'))} ${fields.OP} ${operand(value(block, 'B'))})`;
      case 'py_conditional': return `(${operand(value(block, 'THEN'))} if ${operand(value(block, 'TEST'))} else ${operand(value(block, 'ELSE'))})`;
      case 'py_group': {
        const code = value(block, 'VALUE');
        return children(checkedTree(code))[0]?.firstChild?.name === 'ParenthesizedExpression' ? code : `(${code})`;
      }
      case 'py_string': return JSON.stringify(String(fields.TEXT || ''));
      case 'py_number': return expressionCode(String(fields.NUM ?? '0'));
      case 'py_boolean': return fields.VALUE === 'TRUE' ? 'True' : 'False';
      case 'py_none': return 'None';
      case 'py_variable': if (!nameValid(fields.NAME)) fail('变量名无效。'); return fields.NAME;
      case 'py_param': if (!['self', 'self.task', 'task'].includes(fields.RECEIVER || 'self')) fail('任务参数接收者无效。');
        return `${fields.RECEIVER || 'self'}.params.get(${JSON.stringify(fields.KEY || '')}, ${value(block, 'DEFAULT', 'None')})`;
      case 'py_compare': if (!['==', '!=', '<', '<=', '>', '>=', 'in', 'not in', 'is', 'is not'].includes(fields.OP)) fail('比较符号无效。');
        return `(${operand(value(block, 'A'))} ${fields.OP} ${operand(value(block, 'B'))})`;
      case 'py_logic': if (!['and', 'or'].includes(fields.OP)) fail('逻辑符号无效。'); return `(${operand(value(block, 'A'))} ${fields.OP} ${operand(value(block, 'B'))})`;
      case 'py_list': { const code = expressionCode(fields.CODE); if (checkedTree(code).firstChild?.firstChild?.name !== 'ArrayExpression') fail('列表须使用 [...] 字面量；其它表达式使用 Python 表达式。'); return code; }
      case 'py_dict': { const code = expressionCode(fields.CODE); if (checkedTree(code).firstChild?.firstChild?.name !== 'DictionaryExpression') fail('字典须使用 {...} 字面量；其它表达式使用 Python 表达式。'); return code; }
      default: fail('此命令不是表达式。');
    }
  }
  function postfix(code) {
    const node = children(checkedTree(code))[0]?.firstChild;
    return ['VariableName', 'MemberExpression', 'CallExpression', 'ParenthesizedExpression', 'ArrayExpression', 'DictionaryExpression', 'String'].includes(node?.name) ? code : `(${code})`;
  }
  function operand(code) {
    const node = children(checkedTree(code))[0]?.firstChild;
    return ['VariableName', 'MemberExpression', 'CallExpression', 'ParenthesizedExpression', 'ArrayExpression', 'DictionaryExpression', 'String', 'FormatString', 'Number', 'Boolean', 'None'].includes(node?.name) ? code : `(${code})`;
  }
  function suite(block, key, depth) {
    const next = block.inputs?.[key]?.block;
    return next ? statementsCode(next, depth) : 'pass\n';
  }
  const indent = (code) => code.split('\n').map((line) => line ? `    ${line}` : '').join('\n');
  function statementsCode(first, loopDepth = 0) {
    let code = '';
    for (let block = first; block; block = block.next?.block) {
      const fields = block.fields || {};
      switch (block.type) {
        case 'py_execute': code += `${value(block, 'VALUE')}\n`; break;
        case 'py_assign': code += `${targetName(fields.NAME)} = ${value(block, 'VALUE')}\n`; break;
        case 'py_update': if (!['+=', '-=', '*=', '/=', '//=', '%='].includes(fields.OP)) fail('更新符号无效。'); code += `${targetName(fields.NAME)} ${fields.OP} ${value(block, 'VALUE')}\n`; break;
        case 'py_if': code += `if ${value(block, 'TEST')}:\n${indent(suite(block, 'DO', loopDepth))}`;
          if (block.inputs?.ELSE?.block) code += `else:\n${indent(suite(block, 'ELSE', loopDepth))}`; break;
        case 'py_while': code += `while ${value(block, 'TEST')}:\n${indent(suite(block, 'DO', loopDepth + 1))}`; break;
        case 'py_for': code += `for ${targetName(fields.NAME)} in ${value(block, 'ITER')}:\n${indent(suite(block, 'DO', loopDepth + 1))}`; break;
        case 'py_try': {
          const hasCatch = fields.CATCH === 'TRUE' || fields.CATCH === true, hasFinally = !!block.inputs?.FINALLY?.block;
          if (!hasCatch && block.inputs?.EXCEPT?.block) fail('未启用捕获异常，但异常处理区仍有命令，请先移出或删除。');
          if (!hasCatch && !hasFinally) fail('try 至少需要 except 或 finally。');
          code += `try:\n${indent(suite(block, 'DO', loopDepth))}`;
          if (hasCatch) {
            if (fields.NAME && !nameValid(fields.NAME)) fail('异常变量名无效。');
            if (fields.NAME && !fields.TYPE) fail('裸 except 不能指定异常变量。');
            code += `except${fields.TYPE ? ` ${expressionCode(fields.TYPE)}` : ''}${fields.NAME ? ` as ${fields.NAME}` : ''}:\n${indent(suite(block, 'EXCEPT', loopDepth))}`;
          }
          if (hasFinally) code += `finally:\n${indent(suite(block, 'FINALLY', loopDepth))}`;
          break;
        }
        case 'py_return': code += `return${block.inputs?.VALUE ? ` ${value(block, 'VALUE')}` : ''}\n`; break;
        case 'py_raise': code += `raise${block.inputs?.VALUE ? ` ${value(block, 'VALUE')}` : ''}\n`; break;
        case 'py_comment': code += `# ${String(fields.TEXT || '').replace(/[\r\n]/g, ' ')}\n`; break;
        case 'py_pass': code += 'pass\n'; break;
        case 'py_break': case 'py_continue': if (!loopDepth) fail('break / continue 只能在循环内使用。'); code += `${block.type.slice(3)}\n`; break;
        default: fail('流程中出现了不能执行的命令。');
      }
    }
    // A suite containing only comments still needs a Python statement.
    if (!code.split('\n').some((line) => line.trim() && !line.trim().startsWith('#'))) code += 'pass\n';
    return code;
  }
  const code = suite(roots[0], 'DO', 0);
  checkedTree(`def _visual_task():\n${indent(code)}`);
  return code;
}

export function replaceTargetBody(source, targetId, expectedBody, generated) {
  const target = listPythonTargets(source).find((item) => item.id === targetId);
  if (!target || target.body !== expectedBody) fail('函数源码已变化，旧命令列表不能覆盖新代码。请重新从当前代码转换。');
  const newline = source.includes('\r\n') ? '\r\n' : '\n';
  const body = generated.trimEnd().split('\n').map((line) => line ? target.indent + line : '').join(newline) + newline;
  const next = source.slice(0, target.start) + body + source.slice(target.end);
  checkedTree(next);
  return { code: next, body };
}

export function readVisualMetadata(content) {
  if (!content) return { format: 'crawler-visual', version: 1, targets: Object.create(null) };
  const meta = JSON.parse(content);
  if (meta?.format !== 'crawler-visual' || meta.version !== 1 || !meta.targets || typeof meta.targets !== 'object' || Array.isArray(meta.targets)) fail('命令元数据格式或版本不支持。');
  return { ...meta, targets: Object.assign(Object.create(null), meta.targets) };
}

export function pendingVisualFiles(files) {
  return files.filter((file) => file.path.startsWith(VISUAL_PREFIX) && file.path.endsWith('.json')).filter((file) => {
    try { return Object.values(readVisualMetadata(file.content).targets).some((target) => target.pending); }
    catch { return true; }
  }).map((file) => file.path);
}

export function validateProjectFiles(files) {
  const encoder = new TextEncoder();
  if (files.length > 100) fail('命令编辑数据也占一个项目文件，项目最多 100 个文件。');
  let total = 0; const names = new Set();
  for (const file of files) {
    if (file.path.length > 255 || !/^[A-Za-z0-9_\-./]+$/.test(file.path) || file.path.split('/').some((part) => !part || part === '.' || part === '..')) fail('命令编辑文件路径无效或过长。');
    if (names.has(file.path)) fail('命令编辑文件路径发生冲突。'); names.add(file.path);
    const size = encoder.encode(file.content).length;
    if (size > 512 * 1024) fail(`文件 ${file.path} 超过 512 KiB，尚未应用命令修改。`);
    total += size;
  }
  for (const name of names) for (let slash = name.indexOf('/'); slash >= 0; slash = name.indexOf('/', slash + 1))
    if (names.has(name.slice(0, slash))) fail('命令编辑文件与已有目录发生冲突。');
  if (total > 4 * 1024 * 1024) fail('项目超过 4 MiB，尚未应用命令修改。');
  return files;
}
