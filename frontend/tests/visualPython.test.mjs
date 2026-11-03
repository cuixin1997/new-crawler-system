import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { commandLibrary, createCommand, workspaceToList, listToWorkspace } from '../src/pages/admin/scriptCommandList.js';
import { VISUAL_COMMANDS, sdkBlockType, listPythonTargets, pythonToWorkspace, workspaceToPython,
  replaceTargetBody, expressionCode, validateWorkspace, visualPath, readVisualMetadata, pendingVisualFiles, validateProjectFiles } from '../src/pages/admin/visualPython.js';

const wrap = (body) => `from base_task import BaseTask\n\nclass Demo(BaseTask):\n    def setup(self):\n        self.log("setup")\n\n    def run(self):\n${body.split('\n').map((line) => line ? '        ' + line : '').join('\n')}\n\nTaskClass = Demo\n`;
function roundtrip(source, targetId = 'Demo.run') {
  const { workspace, target } = pythonToWorkspace(source, targetId);
  const saved = listToWorkspace(workspaceToList(JSON.parse(JSON.stringify(workspace))));
  const code = workspaceToPython(saved);
  const replaced = replaceTargetBody(source, targetId, target.body, code);
  return { ...replaced, workspace: saved, target };
}
function sameAst(before, after) {
  execFileSync('python', ['-X', 'utf8', '-c', 'import ast,json,sys; a,b=json.load(sys.stdin); compile(a,"before","exec"); compile(b,"after","exec"); assert ast.dump(ast.parse(a)) == ast.dump(ast.parse(b)), (a,b)'],
    { input: JSON.stringify([before, after]), encoding: 'utf8' });
}

function allBlocks(workspace) {
  const result = [];
  function visit(block) {
    if (!block) return;
    result.push(block);
    for (const link of Object.values(block.inputs || {})) visit(link.block || link.shadow);
    visit(block.next?.block || block.next?.shadow);
  }
  workspace.blocks.blocks.forEach(visit);
  return result;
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
  assert.deepEqual(commandLibrary('ctx').map((section) => section.title), ['流程与变量', '启动初始化']);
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
test('all catalog commands survive command-list save/load and generate compilable Python', () => {
  const generated = [];
  for (const command of VISUAL_COMMANDS) {
    const block = createCommand(command.id, command.group === 'init' ? 'ctx' : 'self');
    const state = { blocks: { blocks: [{ type: 'py_start', inputs: { DO: { block } } }] } };
    generated.push(wrap(workspaceToPython(listToWorkspace(workspaceToList(state)))));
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
  assert.throws(() => validateWorkspace({ blocks: { blocks: [{ type: 'unregistered' }] } }), /未知命令节点/);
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

test('the screenshot helper has structured documentation and common Python operations without changing its AST', () => {
  const source = readFileSync(new URL('../../backend/examples/scripts/xhs_sofa/services/capture.py', import.meta.url), 'utf8');
  const converted = roundtrip(source, 'describe_primary_failure');
  const blocks = allBlocks(converted.workspace);
  assert(blocks.some((block) => block.type === 'py_docstring'));
  assert(blocks.some((block) => block.type === 'py_call'));
  assert(blocks.some((block) => block.type === 'py_subscript'));
  assert(blocks.some((block) => block.type === 'py_compare'));
  assert(blocks.some((block) => block.type === 'py_unary'));
  for (const block of blocks.filter((item) => item.type === 'py_expression')) {
    assert.equal(typeof block.fields.REASON, 'string');
    assert(block.fields.REASON.trim(), 'a preserved expression needs a readable explanation');
  }
  sameAst(source, converted.code);
});

test('dictionary, list, aliases, custom helpers and chained calls retain structured arguments', () => {
  const source = wrap('ui = self.ui\nresult = ui.tap(1, 2)\nitems = summary.get("items", []).copy()\nitems.append(custom(result))\nreturn "；".join(items).strip()');
  const converted = roundtrip(source);
  const blocks = allBlocks(converted.workspace);
  assert(blocks.filter((block) => block.type === 'py_call').length >= 7);
  assert(blocks.filter((block) => block.type === 'py_member').length >= 5);
  assert(!blocks.some((block) => block.type === 'py_expression'));
  sameAst(source, converted.code);
});

test('SDK calls nested in builtins and conditions remain visible in expression trees', () => {
  const source = wrap('if not bool(self.timeout_reached()):\n    self.log(str(self.remaining_seconds()))\nreturn bool(self.ui.find_all({"text": "target"}))');
  const converted = roundtrip(source);
  const types = allBlocks(converted.workspace).map((block) => block.type);
  for (const type of ['py_call', 'py_unary', 'sdk_task_timeout_reached', 'sdk_task_remaining_seconds', 'sdk_ui_find_all']) {
    assert(types.includes(type), `missing nested ${type}`);
  }
  sameAst(source, converted.code);
});

test('keyword order and argument expansion preserve side effects and call results', () => {
  const source = 'def demo(self):\n'
    + '    first = self.ui.tap(y=mark("y"), x=mark("x"))\n'
    + '    second = invoke(mark("pos"), *mark("star", [2]), label=mark("keyword"), **mark("mapping", {"tail": 3}))\n'
    + '    third = invoke(label=mark("keyword_before_star"), *mark("later_star", [4]))\n'
    + '    return (first, second, third)\n';
  const converted = roundtrip(source, 'demo');
  sameAst(source, converted.code);
  assert(allBlocks(converted.workspace).filter((block) => block.type === 'py_call').length >= 10);
  const verify = String.raw`import json,sys,types
a,b=json.load(sys.stdin)
out=[]
for code in [a,b]:
    events=[]
    def mark(label,value=None):
        events.append(label)
        return label if value is None else value
    def invoke(*args,**kwargs): return [list(args),list(kwargs.items())]
    receiver=types.SimpleNamespace(ui=types.SimpleNamespace(tap=lambda **kwargs:list(kwargs.items())))
    scope={"mark":mark,"invoke":invoke};exec(code,scope)
    out.append([scope["demo"](receiver),events])
assert out[0]==out[1],out
assert out[0][1][:2]==["y","x"],out
assert out[0][1][-2:]==["later_star","keyword_before_star"],out`;
  execFileSync('python', ['-X', 'utf8', '-c', verify], { input: JSON.stringify([source, converted.code]) });
});

test('arithmetic, membership and logical operations preserve precedence and short circuiting', () => {
  const source = 'def demo():\n'
    + '    value = (mark("left", 2) + mark("right", 3)) * 4\n'
    + '    condition = mark("false", False) and mark("never", True)\n'
    + '    condition = condition or mark("fallback", True)\n'
    + '    member = 2 in [1, 2]\n'
    + '    inverse = not False\n'
    + '    negative = -(2 ** 2)\n'
    + '    return (value, condition, member, inverse, negative)\n';
  const converted = roundtrip(source, 'demo');
  sameAst(source, converted.code);
  const types = allBlocks(converted.workspace).map((block) => block.type);
  for (const type of ['py_binary', 'py_logic', 'py_compare', 'py_unary']) assert(types.includes(type));
  const verify = String.raw`import json,sys
a,b=json.load(sys.stdin)
out=[]
for code in [a,b]:
    events=[]
    def mark(label,value): events.append(label);return value
    scope={"mark":mark};exec(code,scope);out.append([scope["demo"](),events])
assert out[0]==out[1],out
assert "never" not in out[0][1],out`;
  execFileSync('python', ['-X', 'utf8', '-c', verify], { input: JSON.stringify([source, converted.code]) });
});

test('single-line docstrings preserve raw escapes and are not treated as executable calls', () => {
  for (const literal of ['"""说明：dictionary.get / list.append。"""', "'''quotes and \\\\ path'''", 'r"""raw \\n stays literal"""']) {
    const source = wrap(`${literal}\nreturn 1`);
    const converted = roundtrip(source);
    assert(allBlocks(converted.workspace).some((block) => block.type === 'py_docstring'));
    sameAst(source, converted.code);
  }
});

test('comparison chains and grouped boolean operators retain their Python AST', () => {
  const source = wrap('comparison = first() < middle() < last()\ncombined = first() and middle() and last()\ngrouped = (first() and middle()) and last()\nreturn (comparison, combined, grouped)');
  const converted = roundtrip(source);
  sameAst(source, converted.code);
});

test('explicit groups around boolean and comparison chains survive nested operations', () => {
  for (const expression of ['(a or b or c) and d', '(a < b < c) == d']) {
    const source = wrap(`return ${expression}`);
    const converted = roundtrip(source);
    assert(allBlocks(converted.workspace).some((block) => block.type === 'py_group'));
    sameAst(source, converted.code);
    let repeated = converted.code;
    for (let index = 0; index < 5; index++) {
      const next = roundtrip(repeated).code;
      assert.equal(next, repeated, 're-reading must not accumulate parentheses');
      repeated = next;
    }
  }
});

test('a UI-created binary operation keeps a raw boolean operand grouped', () => {
  const state = { blocks: { blocks: [{ type: 'py_start', inputs: { DO: { block: {
    type: 'py_execute', inputs: { VALUE: { block: {
      type: 'py_binary', fields: { OP: '*' }, inputs: {
        A: { block: { type: 'py_expression', fields: { CODE: 'a or b' } } },
        B: { block: { type: 'py_expression', fields: { CODE: 'c' } } },
      },
    } } },
  } } } }] } };
  const generated = workspaceToPython(listToWorkspace(workspaceToList(state))).trim();
  sameAst(wrap('(a or b) * c'), wrap(generated));
  execFileSync('python', ['-X', 'utf8', '-c', 'import sys; assert eval(sys.stdin.read(), {"a":2,"b":3,"c":4}) == 8'], { input: generated });
});

test('parenthesized generator and lambda call operands stay valid Python', () => {
  for (const expression of ['sum((x for x in values))', '(lambda x: x + 1)(2)', 'apply(callback=lambda x: x)']) {
    const source = wrap(`return ${expression}`);
    sameAst(source, roundtrip(source).code);
  }
});

test('legacy raw expressions stay loadable after structured expression support is added', () => {
  const legacy = { blocks: { languageVersion: 0, blocks: [{ type: 'py_start', inputs: { DO: { block: {
    type: 'py_execute', inputs: { VALUE: { block: { type: 'py_expression', fields: { CODE: 'summary.get("items", [])' } } } },
  } } } }] } };
  const saved = listToWorkspace(workspaceToList(JSON.parse(JSON.stringify(legacy))));
  assert.equal(workspaceToPython(saved), 'summary.get("items", [])\n');
});
