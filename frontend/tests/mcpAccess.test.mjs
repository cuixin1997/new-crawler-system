import assert from 'node:assert/strict';
import test from 'node:test';
import fs from 'node:fs';

const source = fs.readFileSync(new URL('../src/pages/user/McpAccess.jsx', import.meta.url), 'utf8');
const refreshSource = source.slice(source.indexOf('  const refresh = async () => {'), source.indexOf('  useEffect('));
const makeRefresh = new Function('api', 'request', 'mounted', 'setInfo', `${refreshSource}\nreturn refresh;`);
const changeSource = source.slice(source.indexOf('  const changeToken = async () => {'), source.indexOf('\n  return <Stack'));
const makeChange = new Function('api', 'info', 'action', 'busy', 'mounted', 'setBusy', 'setError', 'setNotice', 'setSecret', 'setAction', 'refresh', `${changeSource}\nreturn changeToken;`);

test('a stale token-status response cannot replace a newer status or update an unmounted page', async () => {
  const calls = [], mounted = { current: true }, request = { current: 0 }, values = [];
  const refresh = makeRefresh(() => new Promise((resolve) => calls.push(resolve)), request, mounted, (value) => values.push(value));
  const first = refresh(), second = refresh();
  calls[1]({ credentialId: 'new', active: true }); await second;
  calls[0]({ credentialId: 'old', active: false }); await first;
  assert.deepEqual(values, [{ credentialId: 'new', active: true }]);
  const third = refresh(); mounted.current = false;
  calls[2]({ credentialId: 'hidden' }); await third;
  assert.equal(values.length, 1);
});

function changeHarness(action = 'create') {
  const calls = [], values = { busy: false, error: '', notice: '', secret: '', action }, mounted = { current: true };
  let refreshes = 0;
  const api = (service, params, options) => new Promise((resolve, reject) => calls.push({ service, params, options, resolve, reject }));
  const change = makeChange(api, { credentialId: 'old-id' }, action, false, mounted,
    ...['busy', 'error', 'notice', 'secret', 'action'].map((key) => (value) => { values[key] = value; }),
    async () => { refreshes += 1; });
  return { calls, values, mounted, change, refreshes: () => refreshes };
}

test('token generation uses POST with a concurrency precondition and no separate permission selection', async () => {
  const h = changeHarness(), pending = h.change();
  assert.equal(h.calls[0].service, 'Mcp.Create');
  assert.deepEqual(h.calls[0].params, { expectedCredentialId: 'old-id' });
  assert.deepEqual(h.calls[0].options, { post: true });
  h.calls[0].resolve({ secret: 'synthetic-one-time-secret' }); await pending;
  assert.equal(h.values.secret, 'synthetic-one-time-secret');
  assert.equal(h.values.busy, false);
  assert.equal(h.values.action, '');
  assert.equal(h.refreshes(), 1);
  assert.doesNotMatch(source, /localStorage\.setItem|sessionStorage\.setItem/);
});

test('revocation targets the current token by POST and refreshes state', async () => {
  const h = changeHarness('revoke'), pending = h.change();
  assert.equal(h.calls[0].service, 'Mcp.Revoke');
  assert.deepEqual(h.calls[0].params, { credentialId: 'old-id' });
  assert.deepEqual(h.calls[0].options, { post: true });
  h.calls[0].resolve({ ok: true }); await pending;
  assert.equal(h.values.secret, '');
  assert.match(h.values.notice, /已撤销/);
  assert.equal(h.refreshes(), 1);
});

test('a late generated secret is discarded after the page is unmounted', async () => {
  const h = changeHarness(), pending = h.change();
  h.mounted.current = false;
  h.calls[0].resolve({ secret: 'must-not-appear' }); await pending;
  assert.equal(h.values.secret, '');
  assert.equal(h.refreshes(), 0);
});

test('failed token rotation preserves the existing status and reports the conflict', async () => {
  const h = changeHarness(), pending = h.change();
  h.calls[0].reject(new Error('账号Token已变化')); await pending;
  assert.match(h.values.error, /已变化/);
  assert.equal(h.values.secret, '');
  assert.equal(h.refreshes(), 0);
  assert.equal(h.values.busy, false);
});
