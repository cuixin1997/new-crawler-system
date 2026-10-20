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
for group, (filename, classname) in classes.items():
    tree = ast.parse((runtime / filename).read_text(encoding='utf-8'))
    cls = next(node for node in tree.body if isinstance(node, ast.ClassDef) and node.name == classname)
    methods = {node.name: node for node in cls.body if isinstance(node, ast.FunctionDef)
               and not node.name.startswith('_') and not any(isinstance(d, ast.Name) and d.id == 'property' for d in node.decorator_list)}
    expected = set(methods)
    if group in forwarded:
        file, start, end = forwarded[group]
        source = (native / file).read_text(encoding='utf-8').split(start, 1)[1]
        if end: source = source.split(end, 1)[0]
        expected.update(re.findall(r'^    fun (\w+)\(', source, flags=re.M))
    actual = {item['name'] for item in commands if item['group'] == group and item['kind'] == 'method'}
    assert actual == expected, (group, 'missing', expected - actual, 'extra', actual - expected)
    for item in commands:
        if item['group'] != group or item['name'] not in methods: continue
        node = methods[item['name']]
        names = [arg.arg for arg in node.args.args[1:]] + [arg.arg for arg in node.args.kwonlyargs]
        assert names == [p['name'] for p in item['parameters']], (item['id'], names)
        signature = ast.parse('def f' + item['signature'][item['signature'].index('('):] + ': pass').body[0]
        assert [ast.unparse(v) for v in node.args.defaults] == [ast.unparse(v) for v in signature.args.defaults], item['id']
        assert [ast.unparse(v) if v is not None else None for v in node.args.kw_defaults] == [ast.unparse(v) if v is not None else None for v in signature.args.kw_defaults], item['id']
for item in commands:
    ast.parse(item['example'])
print('SDK surface, Python parameter names/defaults, and all examples verified')
`;
  const result = execFileSync('python', ['-X', 'utf8', '-c', audit, fileURLToPath(new URL('../../', import.meta.url))],
    { input: JSON.stringify(COMMANDS), encoding: 'utf8' });
  assert.match(result, /verified/);
  assert.equal(new Set(COMMANDS.map((item) => item.id)).size, COMMANDS.length);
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
