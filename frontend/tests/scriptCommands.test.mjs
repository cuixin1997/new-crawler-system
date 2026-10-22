import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { COMMANDS } from '../src/pages/admin/scriptCommands.js';
import { sdkMembers, sdkCommand, sdkSignature } from '../src/pages/admin/scriptCommandIntelligence.js';

const task = { isTaskSelf: true, init: false };
test('catalog matches the actual public Python SDK and forwarded Android methods', () => {
  const audit = String.raw`
import ast, json, pathlib, re, sys
root = pathlib.Path(sys.argv[1])
commands = json.load(sys.stdin)
runtime = root / 'client-android/app/src/main/assets/python'
native = root / 'client-android/app/src/main/java/com/crawler/executor'
classes = {'task': ('base_task.py', 'BaseTask'), 'app': ('native_app.py', 'NativeApp'),
           'ui': ('native_ui.py', 'NativeUi'), 'hook': ('native_hook.py', 'NativeHook'),
           'vision': ('native_vision.py', 'NativeVision'), 'tasks': ('native_tasks.py', 'NativeTasks')}
forwarded = {'ui': ('AccessibilityBridge.kt', 'class UiBridge', 'class AccessibilityBridge'),
             'hook': ('HookReceiver.kt', 'class HookBridge', None)}
def parameter_kinds(node, skip_self=False):
    result = [(arg.arg, 'positional_only') for arg in node.args.posonlyargs]
    result += [(arg.arg, 'positional_or_keyword') for arg in node.args.args]
    if skip_self:
        assert result[0][0] == 'self'
        result = result[1:]
    return result + [(arg.arg, 'keyword_only') for arg in node.args.kwonlyargs]
for group, (filename, classname) in classes.items():
    tree = ast.parse((runtime / filename).read_text(encoding='utf-8'))
    cls = next(node for node in tree.body if isinstance(node, ast.ClassDef) and node.name == classname)
    methods = {node.name: node for node in cls.body if isinstance(node, ast.FunctionDef)
               and not node.name.startswith('_') and not any(isinstance(d, ast.Name) and d.id == 'property' for d in node.decorator_list)}
    expected = set(methods)
    jvm_signatures = {}
    if group in forwarded:
        file, start, end = forwarded[group]
        source = (native / file).read_text(encoding='utf-8').split(start, 1)[1]
        if end: source = source.split(end, 1)[0]
        expected.update(re.findall(r'^    fun (\w+)\(', source, flags=re.M))
        jvm_signatures = dict(re.findall(r'^    fun (\w+)\(([^)\n]*)\)', source, flags=re.M))
    actual = {item['name'] for item in commands if item['group'] == group and item['kind'] == 'method'}
    assert actual == expected, (group, 'missing', expected - actual, 'extra', actual - expected)
    for item in commands:
        if item['group'] != group or item['kind'] != 'method': continue
        if item['name'] not in methods:
            assert all(p['kind'] == 'positional_only' for p in item['parameters']), item['id']
            declaration = jvm_signatures[item['name']]
            parameters = [p.strip() for p in declaration.split(',') if p.strip()]
            labels = []
            for parameter in parameters:
                name_and_type, separator, default = parameter.partition('=')
                name = name_and_type.split(':', 1)[0].strip()
                if separator:
                    default = {'false': 'False', 'true': 'True', 'null': 'None'}.get(default.strip(), default.strip())
                labels.append(name + ('=' + default if separator else ''))
            assert labels == [p['label'] for p in item['parameters']], (item['id'], labels)
            continue
        node = methods[item['name']]
        actual_parameters = parameter_kinds(node, skip_self=True)
        assert actual_parameters == [(p['name'], p['kind']) for p in item['parameters']], (item['id'], actual_parameters)
        signature = ast.parse('def f' + item['signature'][item['signature'].index('('):] + ': pass').body[0]
        assert [ast.unparse(v) for v in node.args.defaults] == [ast.unparse(v) for v in signature.args.defaults], item['id']
        assert [ast.unparse(v) if v is not None else None for v in node.args.kw_defaults] == [ast.unparse(v) if v is not None else None for v in signature.args.kw_defaults], item['id']
for item in commands:
    ast.parse(item['example'])
    if item['kind'] == 'method':
        signature = ast.parse('def f' + item['signature'][item['signature'].index('('):] + ': pass').body[0]
        assert parameter_kinds(signature) == [(p['name'], p['kind']) for p in item['parameters']], item['id']
        if item['group'] == 'init':
            assert all(p['kind'] == 'positional_only' for p in item['parameters']), item['id']
print('SDK surface, Python parameter names/defaults, and all examples verified')
`;
  const result = execFileSync('python', ['-B', '-X', 'utf8', '-c', audit, fileURLToPath(new URL('../../', import.meta.url))],
    { input: JSON.stringify(COMMANDS), encoding: 'utf8' });
  assert.match(result, /verified/);
  assert.equal(new Set(COMMANDS.map((item) => item.id)).size, COMMANDS.length);
});

test('positional JVM methods reject keywords while Python facades preserve valid keyword calls', () => {
  const audit = String.raw`
import ast, json, pathlib, sys, types
root = pathlib.Path(sys.argv[1])
commands = json.load(sys.stdin)
runtime = root / 'client-android/app/src/main/assets/python'
sys.path.insert(0, str(runtime))
from native_ui import NativeUi
from native_hook import NativeHook
class PositionalBridge:
    def __init__(self): self.calls = []
    def __getattr__(self, name):
        # Match Chaquopy 17.1 JavaMethod/JavaMultipleMethod bound-call *args semantics.
        def bound(*args):
            self.calls.append((name, args))
            return '{}' if name in ('poll', 'wait') else True
        return bound
bridge = PositionalBridge()
ui, hook = NativeUi(bridge), NativeHook(bridge)
def rejected(call):
    try: call()
    except TypeError: return
    raise AssertionError('JVM keyword call was accepted')
for group, facade in [('ui', ui), ('hook', hook)]:
    for command in commands:
        if command['group'] != group or command['kind'] != 'method' or not command['parameters']: continue
        if not all(p['kind'] == 'positional_only' for p in command['parameters']): continue
        args = {'self': types.SimpleNamespace(**{group: facade})}
        before = len(bridge.calls)
        eval(command['example'], args)
        assert len(bridge.calls) == before + 1, command['id']
        first = command['parameters'][0]['name']
        rejected(lambda: getattr(facade, command['name'])(**{first: 'probe'}))
        assert len(bridge.calls) == before + 1, command['id']
ctx = PositionalBridge()
init_log = next(c for c in commands if c['id'] == 'init.log')
eval(init_log['example'], {'ctx': ctx})
rejected(lambda: ctx.log(line='probe'))
assert len(ctx.calls) == 1
ui.tap(x=10, y=20, jitter_px=0)
assert bridge.calls[-1] == ('tap', (10, 20, 0))
ui.click_center(selector={'text': 'search'}, index=2, jitter_px=0)
assert bridge.calls[-1][0] == 'click_center' and bridge.calls[-1][1][1:] == (2, 0)
assert hook.poll(host='api.example.com', path='/api/items', timeout=0) == {}
assert bridge.calls[-1] == ('poll', ('api.example.com', '/api/items', 0))
print('JVM positional-only and Python keyword contracts verified without a device')
`;
  assert.match(execFileSync('python', ['-B', '-X', 'utf8', '-c', audit, fileURLToPath(new URL('../../', import.meta.url))],
    { input: JSON.stringify(COMMANDS), encoding: 'utf8' }), /verified/);
});

test('app launch result fields follow the Java producer and preserve tri-state hook readiness', () => {
  const audit = String.raw`
import json, pathlib, re, sys
root = pathlib.Path(sys.argv[1])
commands = json.load(sys.stdin)
sys.path.insert(0, str(root / 'client-android/app/src/main/assets/python'))
from native_app import NativeApp
source = (root / 'client-android/app/src/main/java/com/crawler/executor/AppCommands.java').read_text(encoding='utf-8')
def body(signature):
    start = source.index('{', source.index(signature))
    depth = 1
    end = start + 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    return source[start:end]
common = set(re.findall(r'put\(out, "([^"]+)"', body('private static JSONObject result(')))
common.update(re.findall(r'put\(out, "([^"]+)"', body('private static JSONObject openResult(')))
assert 'hookReady' in common and 'hookConfirmed' not in common
class Bridge:
    def __init__(self, result): self.result = result
    def __getattr__(self, name): return lambda *args: json.dumps(self.result)
for command in commands:
    if command['id'] not in ('app.open', 'app.restart', 'app.open_url'): continue
    fields = command['returnFields']
    assert common <= set(fields), (command['id'], common - set(fields))
    assert 'hookConfirmed' not in fields and 'hookConfirmed' not in command['notes']
    assert all(isinstance(value, str) and value for value in fields.values())
    args = ('com.example.app', 'scheme://path') if command['name'] == 'open_url' else ('com.example.app',)
    for hook in (True, None):
        raw = dict(ok=True, code='OPENED' if hook else 'REQUESTED', message='',
                   package='com.example.app', requestAccepted=True, foregroundConfirmed=True, hookReady=hook)
        result = getattr(NativeApp(Bridge(raw)), command['name'])(*args)
        assert result == raw and result['hookReady'] is hook
        try: result['hookConfirmed']
        except KeyError: pass
        else: raise AssertionError('Obsolete hookConfirmed alias unexpectedly present')
    raw = dict(ok=False, code='HOOK_NOT_READY', message='not ready', package='com.example.app',
               requestAccepted=True, foregroundConfirmed=True, hookReady=False)
    try: getattr(NativeApp(Bridge(raw)), command['name'])(*args)
    except RuntimeError as error: assert 'HOOK_NOT_READY' in str(error)
    else: raise AssertionError('Native HOOK failure was returned as a successful dictionary')
print('Native App result metadata, success/null readiness, and failure propagation verified')
`;
  assert.match(execFileSync('python', ['-B', '-X', 'utf8', '-c', audit, fileURLToPath(new URL('../../', import.meta.url))],
    { input: JSON.stringify(COMMANDS), encoding: 'utf8' }), /verified/);
});

test('completion includes upload, child tasks and compatibility UI commands', () => {
  assert(sdkMembers('self.', task).some((item) => item.name === 'spawn_child'));
  for (const name of ['launch_app', 'open_xhs_deeplink', 'foreground_package'])
    assert(sdkMembers('self.task.ui.', task).some((item) => item.name === name));
  assert(sdkMembers('task.tasks.', task).some((item) => item.name === 'upload_capture'));
});
test('plain page self is not mistaken for BaseTask and init exposes only its own context', () => {
  assert.equal(sdkMembers('self.', { isTaskSelf: false }), null);
  assert.equal(sdkMembers('ctx.', task), null);
  assert.deepEqual(sdkMembers('ctx.', { init: true }).map((item) => item.name), ['getBizCode', 'log']);
});
test('strings and comments do not activate SDK completion or hover', () => {
  for (const source of ['# self.ui.', '"self.ui.', '"""self.ui.', "'self.tasks.upload'"])
    assert.equal(sdkMembers(source, task), null, source);
  assert.equal(sdkCommand('# self.tasks.upload', task), null);
});
test('multiline parameter hints ignore commas in JSON and strings', () => {
  const result = sdkSignature('self.tasks.upload(\n {"title": "a,b", "rows": [1,2]},\n record_key="r,1",\n source_url=', task);
  assert.equal(result.command.id, 'tasks.upload');
  assert.equal(result.command.parameters[result.activeParameter].name, 'source_url');
  assert.equal(sdkSignature('self.ui.swipe(1, [2,3][0], 4, ', task).activeParameter, 3);
});
test('positional-only signature separators remain visible without adding a parameter', () => {
  const result = sdkSignature('self.ui.click_text("search", True, ', task);
  assert.match(result.command.signature, /, \/\)$/);
  assert.equal(result.command.parameters.length, 4);
  assert.equal(result.command.parameters[result.activeParameter].name, 'index');
  const init = sdkSignature('ctx.log(', { init: true });
  assert.equal(init.command.signature, 'ctx.log(line, /)');
  assert.equal(init.command.parameters.length, 1);
  assert.equal(init.activeParameter, 0);
});
test('signature hints end at the call boundary and do not claim unknown nested calls', () => {
  assert.equal(sdkSignature('self.ui.tap(1, 2)', task), null);
  assert.equal(sdkSignature('self.ui.tap(other(', task), null);
  assert.equal(sdkSignature('self.ui.tap(1, # comma, ignored\n', task).activeParameter, 1);
});
test('hover and signature share the corrected detail creation contract', () => {
  const command = sdkCommand('self.tasks.create_detail', task);
  assert.match(command.description, /相邻下一级/);
  assert.match(command.parameters[1].description, /默认以当前任务为父/);
  assert.equal(sdkSignature('self.tasks.create_detail("id", parent_id=', task).activeParameter, 1);
});
