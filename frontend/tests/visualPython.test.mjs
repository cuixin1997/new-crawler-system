import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { Blockly, registerVisualBlocks, visualToolbox } from '../src/pages/admin/visualBlocks.js';
import { VISUAL_COMMANDS, sdkBlockType, listPythonTargets, pythonToWorkspace, workspaceToPython,
  replaceTargetBody, expressionCode, validateWorkspace, visualPath, readVisualMetadata, pendingVisualFiles, validateProjectFiles } from '../src/pages/admin/visualPython.js';

registerVisualBlocks();
const wrap = (body) => `from base_task import BaseTask\n\nclass Demo(BaseTask):\n    def setup(self):\n        self.log("setup")\n\n    def run(self):\n${body.split('\n').map((line) => line ? '        ' + line : '').join('\n')}\n\nTaskClass = Demo\n`;
function roundtrip(source, targetId = 'Demo.run') {
  const { workspace, target } = pythonToWorkspace(source, targetId);
  const ws = new Blockly.Workspace();
  try {
    Blockly.serialization.workspaces.load(workspace, ws);
    const saved = Blockly.serialization.workspaces.save(ws), code = workspaceToPython(saved);
    const replaced = replaceTargetBody(source, targetId, target.body, code);
    return { ...replaced, workspace: saved, target };
  } finally { ws.dispose(); }
}
function sameAst(before, after) {
  execFileSync('python', ['-X', 'utf8', '-c', 'import ast,json,sys; a,b=json.load(sys.stdin); compile(a,"before","exec"); compile(b,"after","exec"); assert ast.dump(ast.parse(a)) == ast.dump(ast.parse(b)), (a,b)'],
    { input: JSON.stringify([before, after]), encoding: 'utf8' });
}

test('functions are edited independently and surrounding imports/classes/entry stay exact', () => {
  const source = wrap('self.log("开始")\nreturn {"ok": True}');
  const result = roundtrip(source);
  assert.equal(result.code.slice(0, result.target.start), source.slice(0, result.target.start));
  assert.equal(result.code.slice(result.target.start + result.body.length), source.slice(result.target.end));
  assert.deepEqual(listPythonTargets(source).map((target) => target.id), ['Demo.setup', 'Demo.run']);
  sameAst(source, result.code);
});
test('init configuration stays outside the selected initialization function and ctx commands roundtrip', () => {
  const source = 'HOOK = {"package": "com.example.app", "rules": []}\n\ndef initialize(ctx):\n    ctx.log(ctx.getBizCode())\n';
  sameAst(source, roundtrip(source, 'initialize').code);
  assert.deepEqual(visualToolbox('ctx').contents.map((section) => section.name), ['流程控制', '变量与数据', '启动初始化']);
});
test('conditionals, elif, for, while, return, comments and loop controls preserve Python AST', () => {
  const source = wrap('# 开始\ncount = 0\nfor item in [1, 2, 3]:\n    if item == 1:\n        continue\n    elif item == 3:\n        break\n    else:\n        count += item\nwhile count < 5:\n    count += 1\nreturn {"count": count}');
  sameAst(source, roundtrip(source).code);
});
test('try/except/finally and bare try/finally preserve Python AST', () => {
  for (const body of ['try:\n    work()\nexcept Exception as error:\n    report(error)\nfinally:\n    cleanup()',
    'try:\n    work()\nfinally:\n    cleanup()', 'try:\n    work()\nexcept:\n    raise']) {
    const source = wrap(body); sameAst(source, roundtrip(source).code);
  }
});
test('unsupported statements refuse conversion and leave original source intact', () => {
  for (const body of ['with open("x") as file:\n    work(file)', 'def nested():\n    return 1', 'for item in []:\n    pass\nelse:\n    pass', 'try:\n    work()\nexcept ValueError:\n    pass\nexcept TypeError:\n    pass']) {
    const source = wrap(body), unchanged = source;
    assert.throws(() => pythonToWorkspace(source, 'Demo.run'));
    assert.equal(source, unchanged);
  }
});
test('stale graph cannot overwrite manual code, including malformed current code', () => {
  const source = wrap('self.log("old")');
  const { target } = pythonToWorkspace(source, 'Demo.run');
  assert.throws(() => replaceTargetBody(source.replace('"old"', '"new"'), target.id, target.body, 'pass\n'), /源码已变化/);
  assert.throws(() => replaceTargetBody('def broken(', target.id, target.body, 'pass\n'));
});
test('all catalog command blocks survive real Blockly save/load and generate compilable Python', () => {
  const templates = visualToolbox('self').contents.flatMap((category) => category.contents || []);
  const init = visualToolbox('ctx').contents.flatMap((category) => category.contents || []);
  const generated = [];
  for (const command of VISUAL_COMMANDS) {
    const blockType = sdkBlockType(command);
    const template = [...templates, ...init].find((item) => item.type === blockType || item.inputs?.VALUE?.block?.type === blockType);
    assert(template, command.id);
    const value = template.type === blockType ? { type: 'py_execute', inputs: { VALUE: { block: template } } } : template;
    const state = { blocks: { languageVersion: 0, blocks: [{ type: 'py_start', inputs: { DO: { block: value } } }] } };
    const ws = new Blockly.Workspace();
    try { Blockly.serialization.workspaces.load(state, ws); generated.push(wrap(workspaceToPython(Blockly.serialization.workspaces.save(ws)))); }
    finally { ws.dispose(); }
  }
  execFileSync('python', ['-X', 'utf8', '-c', 'import json,sys; [compile(s,"generated","exec") for s in json.load(sys.stdin)]'], { input: JSON.stringify(generated) });
});
test('keyword argument evaluation order and unfamiliar SDK calls remain untouched', () => {
  const source = wrap('self.ui.tap(y=first(), x=second())\nself.log(str(first()))');
  sameAst(source, roundtrip(source).code);
});
test('uploaded payload semantics remain equal after keyword to positional normalization', () => {
  const source = wrap('response = self.tasks.upload({"data": [1, 2]}, record_key="stable", source_url="https://api.example.com/items")\nreturn response');
  const converted = roundtrip(source).code;
  const verify = String.raw`import json,sys,types
a,b=json.load(sys.stdin)
class BaseTask:
    def __init__(self): self.tasks=self
    def upload(self,data,*,record_key,resource_id="",source_word="",source_url=""): return [data,record_key,resource_id,source_word,source_url]
module=types.ModuleType("base_task");module.BaseTask=BaseTask;sys.modules["base_task"]=module
out=[]
for code in [a,b]:
    scope={};exec(code,scope);out.append(scope["TaskClass"]().run())
assert out[0]==out[1],out`;
  execFileSync('python', ['-X', 'utf8', '-c', verify], { input: JSON.stringify([source, converted]) });
});
test('CRLF and tabs are handled without silently rewriting non-target code', () => {
  const source = wrap('return 1').replaceAll('\n', '\r\n');
  const result = roundtrip(source); assert(!result.code.replaceAll('\r\n', '').includes('\n')); sameAst(source, result.code);
  assert.equal(listPythonTargets('def run():\n\tpass\n').length, 0);
});
test('code injection through expression fields, invalid loop controls and orphan blocks refuse apply', () => {
  for (const code of ['1; dangerous()', 'value = 1', 'await work()', 'yield 1', 'one\ntwo']) assert.throws(() => expressionCode(code), code);
  const state = { blocks: { blocks: [{ type: 'py_start', inputs: { DO: { block: { type: 'py_break' } } } }] } };
  assert.throws(() => workspaceToPython(state), /循环/);
  state.blocks.blocks.push({ type: 'py_expression', fields: { CODE: 'work()' } });
  assert.throws(() => workspaceToPython(state), /游离/);
  assert.throws(() => validateWorkspace({ blocks: { blocks: [{ type: 'unregistered' }] } }), /未知积木/);
});
test('metadata restores layout and pending status; malformed data cannot silently authorize publishing', () => {
  const source = wrap('pass'), state = pythonToWorkspace(source, 'Demo.run').workspace;
  state.blocks.blocks[0].x = 240; state.blocks.blocks[0].y = 320;
  const meta = readVisualMetadata(''); meta.targets['Demo.run'] = { workspace: state, pending: true };
  const file = { path: visualPath('pages/detail.py'), content: JSON.stringify(meta) };
  assert.equal(readVisualMetadata(file.content).targets['Demo.run'].workspace.blocks.blocks[0].x, 240);
  assert.deepEqual(pendingVisualFiles([file]), [file.path]);
  assert.deepEqual(pendingVisualFiles([{ ...file, content: '{bad' }]), [file.path]);
  assert.deepEqual(pendingVisualFiles([{ ...file, content: JSON.stringify({ ...meta, targets: {} }) }]), []);
});
test('project size/file count and metadata path collisions fail atomically', () => {
  assert.throws(() => validateProjectFiles(Array.from({ length: 101 }, (_, index) => ({ path: `${index}.py`, content: '' }))), /100/);
  assert.throws(() => validateProjectFiles([{ path: 'big.py', content: '中'.repeat(180000) }]), /512/);
  assert.throws(() => validateProjectFiles([{ path: '_visual', content: '' }, { path: visualPath('app.py'), content: '{}' }]), /冲突/);
});
test('existing repository scripts either roundtrip supported functions or clearly reject', () => {
  const source = readFileSync(new URL('../../backend/examples/scripts/demo_app/app.py', import.meta.url), 'utf8');
  for (const target of listPythonTargets(source)) {
    sameAst(source, roundtrip(source, target.id).code);
  }
});
