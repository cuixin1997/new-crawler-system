import assert from 'node:assert/strict';
import test from 'node:test';
import fs from 'node:fs';

// Execute the actual page handlers with controlled responses; no browser or real API writes.
const source = fs.readFileSync(new URL('../src/pages/user/Tasks.jsx', import.meta.url), 'utf8');
const start = source.indexOf('  const closeGrant = () => {');
const end = source.indexOf('\n  const openLog = ', start);
assert.ok(start >= 0 && end > start, 'grant handlers not found');
const makeHandlers = new Function('api', 'grantRequest', 'grantFor', 'grantUsers', 'grantLoading', 'grantSaving',
  'setGrantFor', 'setGrantUsers', 'setGrantErr', 'setGrantLoading', 'setGrantSaving', 'toast', 'setTick',
  source.slice(start, end) + '\nreturn { closeGrant, openGrant, saveGrant };');

function harness() {
  const state = { grantFor: null, grantUsers: '', grantErr: '', grantLoading: false, grantSaving: false, tick: 0 };
  const request = { current: null }, calls = [], messages = [];
  const api = (service, params) => new Promise((resolve, reject) => calls.push({ service, params, resolve, reject }));
  const handlers = () => makeHandlers(api, request, state.grantFor, state.grantUsers, state.grantLoading, state.grantSaving,
    ...['grantFor', 'grantUsers', 'grantErr', 'grantLoading', 'grantSaving'].map(key => value => { state[key] = value; }),
    text => messages.push(text), update => { state.tick = update(state.tick); });
  return { state, calls, messages, handlers };
}

test('late task A permissions cannot overwrite task B or the eventual save target', async () => {
  const h = harness();
  const a = h.handlers().openGrant({ id: 1 });
  h.handlers().closeGrant();
  const b = h.handlers().openGrant({ id: 2 });
  h.calls[1].resolve(['worker_b']); await b;
  h.calls[0].resolve(['worker_a']); await a;
  assert.equal(h.state.grantFor.id, 2);
  assert.equal(h.state.grantUsers, 'worker_b');
  assert.equal(h.state.grantLoading, false);
  const saved = h.handlers().saveGrant();
  assert.equal(h.calls[2].service, 'Task.SetExecutors');
  assert.deepEqual(h.calls[2].params, { id: 2, usernames: 'worker_b' });
  h.calls[2].resolve({}); await saved;
  assert.equal(h.state.grantFor, null);
  assert.equal(h.state.tick, 1);
});

test('obsolete errors and finally handlers cannot unlock a newer loading dialog', async () => {
  const h = harness();
  const a = h.handlers().openGrant({ id: 1 });
  h.handlers().closeGrant();
  const b = h.handlers().openGrant({ id: 2 });
  h.calls[0].reject(new Error('old failure')); await a;
  assert.equal(h.state.grantErr, '');
  assert.equal(h.state.grantLoading, true);
  await h.handlers().saveGrant();
  assert.equal(h.calls.length, 2, 'must not save while permissions are still loading');
  h.calls[1].resolve(['worker_b']); await b;
  assert.equal(h.state.grantUsers, 'worker_b');
});

test('closing a dialog invalidates its in-flight load, including reopening the same task', async () => {
  const h = harness();
  const first = h.handlers().openGrant({ id: 1 });
  h.handlers().closeGrant();
  h.calls[0].resolve(['obsolete']); await first;
  assert.equal(h.state.grantFor, null);
  assert.equal(h.state.grantUsers, '');
  const second = h.handlers().openGrant({ id: 1 });
  h.calls[1].resolve(['current']); await second;
  assert.equal(h.state.grantUsers, 'current');
  assert.match(source, /<Dialog open=\{!!grantFor\} onClose=\{closeGrant\}/);
  assert.match(source, /<Button onClick=\{closeGrant\}>取消<\/Button>/);
});

test('late save result cannot close a different task dialog', async () => {
  const h = harness();
  const a = h.handlers().openGrant({ id: 1 }); h.calls[0].resolve(['worker_a']); await a;
  const saving = h.handlers().saveGrant();
  h.handlers().closeGrant();
  const b = h.handlers().openGrant({ id: 2 }); h.calls[2].resolve(['worker_b']); await b;
  h.calls[1].resolve({}); await saving;
  assert.equal(h.state.grantFor.id, 2);
  assert.equal(h.state.grantUsers, 'worker_b');
  assert.equal(h.state.grantSaving, false);
  assert.deepEqual(h.messages, []);
});

test('a failed permission load cannot accidentally save the empty initial list', async () => {
  const h = harness();
  const a = h.handlers().openGrant({ id: 1 }); h.calls[0].reject(new Error('unavailable')); await a;
  await h.handlers().saveGrant();
  assert.equal(h.calls.length, 1);
  assert.equal(h.state.grantErr, 'unavailable');
});
