import assert from 'node:assert/strict';
import test from 'node:test';
import fs from 'node:fs';
import { paramsToText, textToParams } from '../src/taskParams.js';

test('existing task JSON survives editing, including typed strings, whitespace, newlines and long IDs', () => {
  const raw = '{"id":9007199254740993,"stringId":"9007199254740993","boolean":"false","text":"  first\\nsecond  ","empty":{},"array":[null,true]}';
  assert.equal(textToParams(paramsToText(raw)), raw);
  const object = { id: '9007199254740993', text: '  first\nsecond  ', bool: 'false', object: { x: 1 } };
  assert.deepEqual(JSON.parse(textToParams(paramsToText(object))), object);
});

test('new key/value input supports explicit strings and refuses lossy or ambiguous edits', () => {
  assert.deepEqual(JSON.parse(textToParams('id=9007199254740993\nflag="false"\ntext=" a\\nb "\nn=42\nv=null')),
    { id: '9007199254740993', flag: 'false', text: ' a\nb ', n: 42, v: null });
  assert.equal(textToParams('x=1\nx=2'), null);
  assert.equal(textToParams('x="unfinished'), null);
  assert.equal(textToParams('{"x":'), null);
  assert.equal(JSON.parse(textToParams('__proto__=safe')).__proto__, 'safe');
});

test('password calls always use POST, and old unauthorized responses do not discard a newer login', async () => {
  const source = fs.readFileSync(new URL('../src/api.js', import.meta.url), 'utf8').replace('import.meta.env.DEV', 'false');
  const oldFetch = globalThis.fetch, oldStorage = globalThis.localStorage;
  const oldLocation = globalThis.location, oldSessionStorage = globalThis.sessionStorage;
  const store = new Map();
  globalThis.localStorage = { getItem: k => store.get(k), setItem: (k, v) => store.set(k, v), removeItem: k => store.delete(k) };
  globalThis.location = { hash: '' }; globalThis.sessionStorage = { setItem() {} };
  const { api, setLogin, getToken } = await import('data:text/javascript;base64,' + Buffer.from(source).toString('base64'));
  try {
    for (const [service, params] of [['Auth.Login', { username: 'fixture', password: 'dummy' }],
      ['Auth.ChangePassword', { oldPassword: 'dummy', newPassword: 'dummy2' }],
      ['Admin.UserResetPassword', { username: 'fixture', newPassword: 'dummy2' }],
      ['Admin.UserAdd', { username: 'fixture', password: 'dummy', group: 'fixture' }]]) {
      globalThis.fetch = async (url, init) => {
        assert.equal(init.method, 'POST');
        assert.equal(new URL(url, 'http://isolated.invalid').searchParams.size, 1);
        assert.deepEqual(Object.fromEntries(init.body), params);
        return { status: 200, text: async () => '{"ret":200,"data":{}}' };
      };
      await api(service, params);
    }
    setLogin('old-session', {});
    let finish;
    globalThis.fetch = () => new Promise(resolve => { finish = resolve; });
    const request = api('Task.List');
    setLogin('new-session', {});
    finish({ status: 200, text: async () => '{"ret":401,"msg":"expired"}' });
    await assert.rejects(request, /expired/);
    assert.equal(getToken(), 'new-session');
    assert.equal(globalThis.location.hash, '');
  } finally {
    globalThis.fetch = oldFetch; globalThis.localStorage = oldStorage;
    globalThis.location = oldLocation; globalThis.sessionStorage = oldSessionStorage;
  }
});
