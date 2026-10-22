import assert from 'node:assert/strict';
import test from 'node:test';
import { DeviceDebugSession, captureArguments, deviceCommandKey, nodeOverlay, orderedNodes, recognitionRegion, selectorForNode } from '../src/pages/admin/deviceDebug.js';

function harness(responder, options = {}) {
  const calls = [];
  let serial = 0;
  const session = new DeviceDebugSession(async (service, params, opts) => {
    calls.push({ service, params, opts });
    return responder(service, params, opts);
  }, 42, { sleep: async () => {}, makeKey: () => `fixture-${++serial}`, ...options });
  return { calls, session };
}
const succeeded = (result = {}, operationId = 'fixture-op') => ({ operationId, status: 'succeeded', ok: true, result });

test('command IDs work on local-network HTTP pages without crypto.randomUUID', () => {
  let calls = 0;
  const random = { getRandomValues: (bytes) => { calls++; bytes.set(Array.from({ length: 16 }, (_, i) => i)); return bytes; } };
  assert.equal(deviceCommandKey(random), '000102030405060708090a0b0c0d0e0f');
  assert.equal(calls, 1);
});

test('commands are submitted once by POST with typed JSON arguments and device-bound polling', async () => {
  let polls = 0;
  const { session, calls } = harness((service) => service === 'DeviceDebug.Command'
    ? { operationId: 'fixture-op', status: 'accepted' }
    : ++polls === 1 ? { operationId: 'fixture-op', status: 'running' } : succeeded({ foregroundPackage: 'fixture.app' }));
  const result = await session.command('snapshot', { maxNodes: 25, includeUiTree: true });
  assert.equal(result.result.foregroundPackage, 'fixture.app');
  assert.deepEqual(calls[0], { service: 'DeviceDebug.Command', params: {
    deviceId: 42, operation: 'snapshot', arguments: '{"maxNodes":25,"includeUiTree":true}', leaseId: '', idempotencyKey: 'fixture-1',
  }, opts: { post: true } });
  assert.equal(calls.filter((call) => call.service === 'DeviceDebug.Command').length, 1);
  assert.deepEqual(calls.slice(1).map((call) => call.params), [{ operationId: 'fixture-op' }, { operationId: 'fixture-op' }]);
});

test('an uncertain click is never replayed and carries the operation for inspection', async () => {
  const { session, calls } = harness(() => ({ operationId: 'click-1', status: 'unknown' }));
  await assert.rejects(session.command('ui_action', { action: 'tap', x: 30, y: 40 }, 'lease-fixture'), (error) => {
    assert.match(error.message, /不确定/);
    assert.equal(error.operation.operationId, 'click-1'); return true;
  });
  assert.equal(calls.length, 1);
  assert.equal(calls[0].params.leaseId, 'lease-fixture');
});

test('network errors do not cause a mutation to be retried', async () => {
  const { session, calls } = harness(() => { throw new Error('fixture disconnected'); });
  await assert.rejects(session.command('app_open', { packageName: 'fixture.app' }), /disconnected/);
  assert.equal(calls.length, 1);
});

test('closing while a read is queued prevents subsequent polling and discards the response', async () => {
  let resume;
  const { session, calls } = harness(() => ({ operationId: 'read-1', status: 'accepted' }), {
    sleep: () => new Promise((resolve) => { resume = resolve; }),
  });
  const read = session.command('ui_tree');
  await new Promise((resolve) => setImmediate(resolve));
  await session.close(); resume();
  await assert.rejects(read, /关闭/);
  assert.equal(calls.length, 1);
});

test('late capabilities from a closed device session cannot populate another device', async () => {
  let resolve;
  const { session } = harness(() => new Promise((done) => { resolve = done; }));
  const pending = session.capabilities();
  await session.close(); resolve({ deviceId: 42, controlConnected: true });
  await assert.rejects(pending, /关闭/);
});

test('a lease granted after the window closes is observed and released with its exact ID', async () => {
  let accept;
  const { session, calls } = harness((service) => {
    if (service === 'DeviceDebug.Acquire') return new Promise((resolve) => { accept = resolve; });
    if (service === 'DeviceDebug.Operation') return succeeded({ leaseId: 'late-own-lease', expiresAt: 999999 });
    return { operationId: 'release-1', status: 'accepted' };
  });
  const acquiring = session.acquire();
  await session.close();
  accept({ operationId: 'acquire-1', status: 'accepted' });
  await assert.rejects(acquiring, /关闭/);
  const release = calls.find((call) => call.service === 'DeviceDebug.Release');
  assert.deepEqual(release.params, { deviceId: 42, leaseId: 'late-own-lease', idempotencyKey: 'fixture-2' });
  assert.deepEqual(release.opts, { post: true });
  assert.equal(session.lease, null);
});

test('a known lease is released once even if close is called twice', async () => {
  const { session, calls } = harness((service) => succeeded(service === 'DeviceDebug.Acquire'
    ? { leaseId: 'own-lease', expiresAt: 999999 } : {}));
  await session.acquire();
  await Promise.all([session.close(), session.close()]);
  assert.equal(calls.filter((call) => call.service === 'DeviceDebug.Release').length, 1);
  await assert.rejects(session.command('snapshot'), /关闭/);
});

test('a failed lease acquisition does not fabricate a usable lease', async () => {
  const { session } = harness(() => ({ operationId: 'busy-1', status: 'failed', error: 'DEVICE_BUSY' }));
  await assert.rejects(session.acquire(), /设备正在执行任务/);
  assert.equal(session.lease, null);
});

test('polling is bounded without resubmitting the command', async () => {
  let now = 0;
  const { session, calls } = harness(() => ({ operationId: 'stuck-1', status: 'running' }), {
    now: () => now, sleep: async () => { now += 600; }, maxWaitMs: 1000,
  });
  await assert.rejects(session.command('snapshot'), /等待超时/);
  assert.equal(calls.filter((call) => call.service === 'DeviceDebug.Command').length, 1);
  assert.equal(calls.filter((call) => call.service === 'DeviceDebug.Operation').length, 2);
});

test('artifacts use authenticated API parameters and only permit bounded raster image content', async () => {
  const { session, calls } = harness(() => ({ mimeType: 'image/png', data: 'aGVsbG8=' }));
  assert.equal(await session.artifact('op-fixture', 'screenshot'), 'data:image/png;base64,aGVsbG8=');
  assert.deepEqual(calls[0].params, { operationId: 'op-fixture', artifactId: 'screenshot' });
  for (const value of [{ mimeType: 'image/svg+xml', data: 'AA==' }, { mimeType: 'image/png', data: '<svg />' },
    { mimeType: 'image/png', data: 'A'.repeat(5 * 1024 * 1024 + 1) }]) {
    const invalid = harness(() => value);
    await assert.rejects(invalid.session.artifact('op', 'file'), /格式无效或过大/);
  }
});

test('selector generation prefers stable IDs and excludes password content', () => {
  assert.deepEqual(selectorForNode({ resourceId: 'fixture:id/input', text: 'private' }), { id: 'fixture:id/input' });
  assert.deepEqual(selectorForNode({ text: '确定', className: 'Button' }), { text: '确定', class_name: 'Button' });
  assert.deepEqual(selectorForNode({ description: '搜索', text: 'ignored' }), { desc: '搜索' });
  assert.deepEqual(selectorForNode({ password: true, text: 'private', description: 'private', className: 'EditText' }), { class_name: 'EditText' });
});

test('snapshot, screenshot and UI-tree requests only use parameters accepted by each operation', () => {
  const crop = { left: 10, top: 20, right: 110, bottom: 220 };
  assert.deepEqual(captureArguments('snapshot', 1600, crop), { maxEdge: 1600, maxNodes: 400, maxDepth: 25 });
  assert.deepEqual(captureArguments('screenshot', 1000, crop), { maxEdge: 1000, crop });
  assert.deepEqual(captureArguments('ui_tree', NaN), { maxNodes: 400, maxDepth: 25 });
  for (const edge of [NaN, 2001, 319, 600.5]) assert.throws(() => captureArguments('screenshot', edge), /320–2000/);
});

test('OCR and image-match regions stay in original display coordinates and reject malformed rectangles', () => {
  const screen = { displayWidth: 1080, displayHeight: 2400, imageWidth: 720, imageHeight: 1600 };
  assert.equal(recognitionRegion('  ', screen), null);
  assert.deepEqual(recognitionRegion('100 200 800 1800', screen), { left: 100, top: 200, right: 800, bottom: 1800 });
  assert.deepEqual(recognitionRegion('0, 0，1080,2400', screen), { left: 0, top: 0, right: 1080, bottom: 2400 });
  for (const text of ['0 0 10', '10 0 5 20', '0 10 20 10', '-1 0 20 30', '0 0 NaN 10', '0 0 20.5 30', '0 0 32769 30'])
    assert.throws(() => recognitionRegion(text, screen), /有效的屏幕像素矩形/);
  assert.throws(() => recognitionRegion('0 0 1081 2400', screen), /超出当前屏幕/);
});

test('screen bounds scale to overlay percentages independently of image downsampling', () => {
  assert.deepEqual(nodeOverlay({ bounds_px: [100, 200, 300, 600] }, { displayWidth: 1000, displayHeight: 2000, imageWidth: 500, imageHeight: 1000 }),
    { left: '10%', top: '10%', width: '20%', height: '20%' });
  assert.equal(nodeOverlay({ bounds_px: [20, 40, 10, 80] }, { displayWidth: 100, displayHeight: 100 }), null);
  assert.equal(nodeOverlay({ bounds_px: [0, 0, 20, 40] }, {}), null);
});

test('crop origin and visible clipping are preserved when placing tree overlays', () => {
  const snapshot = { displayWidth: 1000, displayHeight: 2000, screenshot: { crop: { left: 100, top: 200, right: 500, bottom: 1000 } } };
  assert.deepEqual(nodeOverlay({ bounds_px: { left: 50, top: 100, right: 300, bottom: 600 } }, snapshot),
    { left: '0%', top: '0%', width: '50%', height: '50%' });
  assert.equal(nodeOverlay({ bounds_px: [700, 1200, 800, 1500] }, snapshot), null);
  assert.deepEqual(nodeOverlay({ bounds_px: [150, 300, 250, 500] }, { screenshot: {
    width: 100, height: 200, imageToDisplayScaleX: 2, imageToDisplayScaleY: 2, displayOffsetX: 100, displayOffsetY: 200,
  } }), { left: '25%', top: '25%', width: '50%', height: '50%' });
});

test('tree ordering retains descendants, missing parents, and cycles without duplicating nodes', () => {
  const nodes = [{ nodeId: 'child', parentId: 'root' }, { nodeId: 'root', parentId: null },
    { nodeId: 'orphan', parentId: 'missing' }, { nodeId: 'cycle-a', parentId: 'cycle-b' }, { nodeId: 'cycle-b', parentId: 'cycle-a' }];
  const ordered = orderedNodes(nodes);
  assert.deepEqual(ordered.map((node) => node.nodeId), ['root', 'child', 'orphan', 'cycle-a', 'cycle-b']);
  assert.deepEqual(ordered.map((node) => node.displayDepth), [0, 1, 0, 0, 1]);
});
