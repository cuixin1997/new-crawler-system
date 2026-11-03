import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { commandLibrary, createCommand, workspaceToList, listToWorkspace, editList, findLine,
  inputBlock, setInput, rawExpression, expressionBlock, expressionDraft, describeCommand, branchKeys } from '../src/pages/admin/scriptCommandList.js';
import { pythonToWorkspace, workspaceToPython, readVisualMetadata, visualPath, pendingVisualFiles, replaceTargetBody } from '../src/pages/admin/visualPython.js';

const source = 'from base_task import BaseTask\nclass Demo(BaseTask):\n    def run(self):\n        self.log("开始")\n        for item in [1, 2]:\n            if item > 1:\n                self.sleep(1)\n            else:\n                self.log("skip")\n        return {"ok": True}\nTaskClass = Demo\n';
const initial = () => workspaceToList(pythonToWorkspace(source, 'Demo.run').workspace);
const code = (items) => workspaceToPython(listToWorkspace(items));

test('insert before/after context, duplicate subtree and reorder never detach nested commands', () => {
  let items = initial(); const loopId = items[1].id;
  const added = editList(items, { type: 'insert', id: loopId, branch: 'DO', block: createCommand('task.log') });
  items = added.items; assert.equal(findLine(items, loopId).item.branches.DO.length, 2);
  const duplicate = editList(items, { type: 'duplicate', id: loopId }); items = duplicate.items;
  assert.notEqual(duplicate.id, loopId); assert.equal(items[2].branches.DO.length, 2);
  assert.notEqual(items[1].branches.DO[0].id, items[2].branches.DO[0].id);
  items = editList(items, { type: 'move', id: loopId, offset: -1 }).items;
  assert.equal(items[0].id, loopId); assert.match(code(items), /^for item/);
  items = editList(items, { type: 'delete', id: loopId }).items;
  assert.equal(findLine(items, loopId), null); assert.equal(initial().length, 3);
});

test('typed fields distinguish text from variables and preserve booleans, numeric precision and omitted defaults', () => {
  assert.equal(expressionDraft(expressionBlock('text', '搜索')).value, '搜索');
  assert.equal(expressionBlock('number', '9007199254740993').fields.NUM, '9007199254740993');
  assert.throws(() => expressionBlock('number', 'work()'));
  const block = createCommand('ui.click_text');
  const call = describeCommand(block).call;
  assert.equal(inputBlock(call, 'ARG1'), undefined);
  setInput(call, 'ARG0', expressionBlock('text', '搜索'));
  let items = editList([], { type: 'insert', block }).items;
  assert.equal(code(items), 'self.ui.click_text("搜索")\n');
  setInput(call, 'ARG1', expressionBlock('boolean', 'True'));
  items = editList([], { type: 'insert', block }).items;
  assert.equal(code(items), 'self.ui.click_text("搜索", True)\n');
});

test('SDK result assignment can be used by later uploads, keyword-only arguments stay correct', () => {
  const block = createCommand('tasks.upload'), call = describeCommand(block).call;
  setInput(call, 'ARG0', rawExpression('{"items": [1, 2]}'));
  setInput(call, 'ARG1', expressionBlock('text', 'key-001'));
  block.type = 'py_assign'; block.fields = { NAME: 'receipt' };
  const generated = code(editList([], { type: 'insert', block }).items);
  assert.match(generated, /receipt = self.tasks.upload\(.*record_key="key-001"/);
  execFileSync('python', ['-X', 'utf8', '-c', 'import sys; compile(sys.stdin.read(),"generated","exec")'], { input: `def run(self):\n    ${generated}` });
});

test('branch insertion preserves scope and empty branches remain valid Python', () => {
  let added = editList([], { type: 'insert', block: createCommand('py_if') }); let items = added.items;
  assert.deepEqual(branchKeys(items[0].block), ['DO', 'ELSE']); assert.equal(code(items), 'if True:\n    pass\n');
  items = editList(items, { type: 'insert', id: added.id, branch: 'ELSE', block: createCommand('task.log') }).items;
  assert.match(code(items), /else:\n    self.log/);
  const loop = editList([], { type: 'insert', block: createCommand('py_repeat') });
  assert.match(code(loop.items), /for _repeat_index in range\(10\)/);
  assert.throws(() => code(editList([], { type: 'insert', block: createCommand('py_break') }).items), /循环/);
});

test('legacy JSON snapshots migrate to list without losing semantics or pending markers', () => {
  const { workspace, target } = pythonToWorkspace(source, 'Demo.run');
  workspace.blocks.blocks[0].x = 999;
  const meta = readVisualMetadata(''); meta.targets[target.id] = { workspace, baseBody: target.body, pending: true };
  const file = { path: visualPath('app.py'), content: JSON.stringify(meta) };
  assert.deepEqual(pendingVisualFiles([file]), [file.path]);
  const items = workspaceToList(readVisualMetadata(file.content).targets[target.id].workspace);
  assert.equal(code(items), workspaceToPython(workspace));
  const replaced = replaceTargetBody(source, target.id, target.body, code(items)); assert.match(replaced.code, /TaskClass = Demo/);
  assert.throws(() => replaceTargetBody(source.replace('开始', '新代码'), target.id, target.body, code(items)), /源码已变化/);
});

test('initialization and page helpers use their correct receiver; malformed or orphaned legacy state refuses conversion', () => {
  assert.deepEqual(commandLibrary('ctx').map((group) => group.id), ['flow', 'init']);
  assert(!commandLibrary('self.task').some((group) => group.id === 'init'));
  assert.match(code(editList([], { type: 'insert', block: createCommand('task.log', 'self.task') }).items), /self.task.log/);
  assert.match(code(editList([], { type: 'insert', block: createCommand('init.log', 'ctx') }).items), /ctx.log/);
  const state = pythonToWorkspace(source, 'Demo.run').workspace; state.blocks.blocks.push({ type: 'py_pass' });
  assert.throws(() => workspaceToList(state), /未连接/);
});

test('Python operations have specific row titles and nested condition and return labels', () => {
  const source = 'def demo(task):\n    """说明"""\n    details = []\n    details.append("item")\n    value = summary.get("key", None)\n    if task.timeout_reached():\n        return ";".join(details)\n';
  const items = workspaceToList(pythonToWorkspace(source, 'demo').workspace);
  assert.equal(describeCommand(items[0].block).title, '函数说明');
  assert.equal(describeCommand(items[2].block).title, '追加元素');
  assert.equal(describeCommand(items[3].block).title, '设置变量 · 读取键值');
  assert.equal(describeCommand(items[4].block).title, '条件判断 · 任务已超时');
  assert.equal(describeCommand(items[4].branches.DO[0].block).title, '结束函数并返回 · 连接文本');
  const reread = workspaceToList(pythonToWorkspace(`def demo(task):\n${code(items).split('\n').map((line) => line ? `    ${line}` : '').join('\n')}`, 'demo').workspace);
  assert.equal(describeCommand(reread[4].block).title, '条件判断 · 任务已超时');
});

test('generic calls and function descriptions can be inserted and arguments edited without losing order', () => {
  const block = createCommand('py_call'), call = inputBlock(block, 'VALUE');
  call.fields = { COUNT: 2, KIND0: 'keyword', NAME0: 'y', KIND1: 'keyword', NAME1: 'x' };
  setInput(call, 'CALLEE', rawExpression('ui.tap'));
  setInput(call, 'ARG0', rawExpression('first()'));
  setInput(call, 'ARG1', expressionBlock('number', '20'));
  const items = editList([], { type: 'insert', block }).items;
  assert.equal(code(items), 'ui.tap(y=first(), x=20)\n');
  const saved = workspaceToList(JSON.parse(JSON.stringify(listToWorkspace(items))));
  assert.equal(code(saved), code(items));
  assert.match(code(editList([], { type: 'insert', block: createCommand('py_docstring') }).items), /函数说明/);
});

test('edited call arguments reject Python-invalid ordering and duplicate keyword names', () => {
  for (const kinds of [['keyword', 'positional'], ['kwstar', 'positional'], ['kwstar', 'star'], ['keyword', 'keyword']]) {
    const block = createCommand('py_call'), call = inputBlock(block, 'VALUE');
    call.fields = { COUNT: 2, KIND0: kinds[0], NAME0: 'x', KIND1: kinds[1], NAME1: 'x' };
    setInput(call, 'ARG0', rawExpression('first'));
    setInput(call, 'ARG1', rawExpression('second'));
    assert.throws(() => code(editList([], { type: 'insert', block }).items), /参数|展开/);
  }
  const source = 'def demo(task):\n    work(x=1, *items, **options, y=2)\n';
  const items = workspaceToList(pythonToWorkspace(source, 'demo').workspace);
  execFileSync('python', ['-X', 'utf8', '-c', 'import sys; compile(sys.stdin.read(),"generated","exec")'],
    { input: `def demo(task):\n    ${code(items)}` });
});
