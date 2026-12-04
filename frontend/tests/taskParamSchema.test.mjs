import test from 'node:test';
import assert from 'node:assert/strict';
import { openTaskParams, taskParamFields, taskParamsPayload } from '../src/taskParams.js';

const schema = {
  common: [
    { key: 'query', label: '关键词', type: 'text', required: true },
    { key: 'pages', label: '页数', type: 'number', defaultValue: 0 },
  ],
  levels: { 1: [{ key: 'detailId', label: '详情编号', type: 'text' }], 2: [] },
};
const biz = { paramSchema: schema, defaultParams: '{"pages":3,"detailId":"abc","extra":{"id":9007199254740993}}' };
const changed = (editor, changes) => ({ ...editor, changes });
const read = (editor) => JSON.parse(taskParamsPayload(editor).params);

test('new common fields validate required input, keep zero, merge unrelated old defaults and exclude other levels', () => {
  const editor = openTaskParams(biz, 0);
  assert.deepEqual(editor.values, {query: '', pages: '0'});
  assert.throws(() => taskParamsPayload(editor), /关键词/);
  assert.throws(() => taskParamsPayload(changed(editor, { query: '   ' })), /关键词/);
  const filled = changed(editor, {query: '沙发', pages: '-1.5'});
  assert.equal(read(filled).pages, -1.5);
  assert.equal(read(filled).query, '沙发');
  assert.ok(taskParamsPayload(filled).params.includes('9007199254740993'));
  assert.ok(!Object.hasOwn(read(filled), 'detailId'));
  assert.ok(!Object.hasOwn(read(changed(editor, {query: '0'})), 'pages'));
  assert.equal(read(changed(editor, {query: '0', pages: '0'})).pages, 0);
  assert.throws(() => taskParamsPayload(changed(editor, {query: 'ok', pages: '1e900'})), /页数/);
});

test('switching level or business creates a fresh editor with level-specific fields and values', () => {
  const detail = openTaskParams(biz, 1);
  assert.deepEqual(detail.values, {detailId: 'abc'});
  assert.ok(!Object.hasOwn(read(detail), 'pages'));
  assert.ok(!Object.hasOwn(read(detail), 'query'));
  const empty = openTaskParams(biz, 2);
  assert.deepEqual(empty.fields, []);
  assert.deepEqual(Object.keys(read(empty)), ['extra']);
  assert.equal(openTaskParams({ paramSchema: null, defaultParams:'{"whatever":9}' }, 0).text, '');
  assert.deepEqual(taskParamFields({common: [], levels: {1: schema.common}}, 0), []);
  assert.equal(taskParamFields({common: [], levels: {}}, 0), null);
  assert.equal(taskParamFields(undefined, 1), null);
});

test('single and batch creation use the same typed parameters for each task', () => {
  const editor = changed(openTaskParams(biz, 0), { query: '0012', pages: '0' });
  const params = taskParamsPayload(editor).params;
  const submissions = ['A','B'].map(name => ({ name, params }));
  assert.deepEqual(submissions.map(s => JSON.parse(s.params).query), ['0012','0012']);
  assert.deepEqual(submissions.map(s => JSON.parse(s.params).pages), [0,0]);
  assert.equal(submissions[0].params, submissions[1].params);
});

test('metadata-only edit with a missing required field sends no params and an unchanged large integer stays opaque', () => {
  const original = '{"pages":9007199254740993,"extra":{"id":9223372036854775807},"__proto__":"legacy"}';
  const editor = openTaskParams(biz, 0, original);
  assert.deepEqual(taskParamsPayload(editor), {});
  assert.equal(editor.values.pages, '9007199254740993');
  assert.deepEqual(taskParamsPayload(changed(editor, {pages: editor.values.pages})), {});
  const payload = taskParamsPayload(changed(editor, {query:'新关键词'})).params;
  assert.ok(payload.includes('"pages":9007199254740993'));
  assert.ok(payload.includes('"extra":{"id":9223372036854775807}'));
  assert.equal(JSON.parse(payload).__proto__, 'legacy');
});

test('structured edits preserve unknown keys and nested delimiters even after a typed field is changed or removed', () => {
  const original = '{"query":"old","pages":4,"other.key":[{"text":"quote\\\",}{,","deep":[9.9999999999999991]}],"detailId":"legacy"}';
  const editor = openTaskParams(biz, 0, original);
  const payload = taskParamsPayload(changed(editor,{pages: '',query:'new'})).params;
  assert.ok(payload.includes('9.9999999999999991'));
  assert.equal(JSON.parse(payload).other, undefined);
  assert.equal(JSON.parse(payload)['other.key'][0].text, 'quote",}{,');
  assert.equal(JSON.parse(payload).detailId, 'legacy');
  assert.equal(JSON.parse(payload).pages, undefined);
  assert.equal(JSON.parse(payload).query, 'new');
});

test('legacy raw JSON / key-value editing and reset behavior stay available, including existing invalid raw data', () => {
  const empty = openTaskParams(null, 0);
  assert.deepEqual(taskParamsPayload(empty), {params: ''});
  assert.deepEqual(taskParamsPayload({...empty,text:'count=3'}), {params:'{"count":3}'});
  assert.throws(() => taskParamsPayload({...empty,text:'broken'}), /JSON/);
  const history = openTaskParams(biz, 0, '{bad legacy');
  assert.equal(history.fields, null);
  assert.deepEqual(taskParamsPayload(history), {});
  assert.deepEqual(taskParamsPayload({...history, text:''}), {resetParams:1});
});

test('defaults retain strict types and literal field keys are safe', () => {
  const field = {key:'__proto__',label:'编号',type:'number'};
  const business = {paramSchema:{common:[field],levels:{}},defaultParams:'{"__proto__":"12"}'};
  const editor = openTaskParams(business, 0);
  assert.throws(() => taskParamsPayload(editor), /默认值类型/);
  assert.equal(JSON.parse(taskParamsPayload(changed(editor,{['__proto__']:'12'})).params).__proto__, 12);
});

test('a legacy integer default rounded by Biz.List stays on the server unless explicitly entered', () => {
  const field = JSON.parse('{"key":"id","label":"编号","type":"number","required":true,"defaultValue":9007199254740993}');
  assert.equal(field.defaultValue, 9007199254740992);
  const business = {paramSchema:{common:[field],levels:{}},defaultParams:'{"id":7,"extra":42}'};
  const editor = openTaskParams(business, 0);
  assert.equal(editor.values.id, '');
  assert.ok(editor.implicitDefaults.has('id'));
  assert.deepEqual(read(editor), {extra:42});
  assert.deepEqual(read(changed(editor, {id:''})), {extra:42});
  assert.equal(read(changed(editor, {id:'0'})).id, 0);
  assert.ok(taskParamsPayload(changed(editor, {id:'9007199254740993'})).params.includes('"id":9007199254740993'));
  const history = openTaskParams(business, 0, '{"id":9007199254740993}');
  assert.equal(history.values.id, '9007199254740993');
  assert.deepEqual(taskParamsPayload(history), {});
});

test('clearing optional text on create or edit overrides schema and legacy defaults with an explicit string', () => {
  const business = { paramSchema: {common: [
    {key:'note', label:'备注', type:'text', defaultValue:'schema default'},
    {key:'tag', label:'标签', type:'text'},
    {key:'amount', label:'数额', type:'number'},
    {key:'empty', label:'未设置', type:'text'},
  ], levels:{}}, defaultParams:'{"tag":"old default","amount":12}' };
  const fresh = openTaskParams(business, 0);
  assert.ok(fresh.numberDefaults.has('amount'));
  assert.deepEqual(read(fresh), {tag:'old default',amount:12});
  assert.deepEqual(read(changed(fresh, {note:'',tag:'',amount:''})), {note:'',tag:''});
  const edit = openTaskParams(business, 0, '{"note":"previous","tag":"saved","amount":5,"extra":0}');
  assert.ok(edit.numberDefaults.has('amount'));
  assert.deepEqual(taskParamsPayload(edit), {});
  assert.deepEqual(read(changed(edit, {note:'',tag:' ',amount:''})), {note:'',tag:' ',extra:0});
});
