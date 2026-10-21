import assert from 'node:assert/strict';
import test from 'node:test';
import { describeLogs, filterLogs, formatLogTime, logText, mergeLogs, LOG_LIMIT } from '../src/taskLogs.js';

test('cursor results merge in order, keep unique IDs and bound retained rows', () => {
  const old = [{ id: 2, line: 'old' }, { id: 4, line: 'latest' }];
  assert.deepEqual(mergeLogs(old, [{ id: 1 }, { id: 2, line: 'updated' }, { id: 3 }]).map((row) => row.id), [1, 2, 3, 4]);
  assert.equal(mergeLogs(old, [{ id: 2, line: 'updated' }])[0].line, 'updated');
  assert.equal(old[0].line, 'old');
  const capped = mergeLogs([], Array.from({ length: LOG_LIMIT + 7 }, (_, id) => ({ id })));
  assert.equal(capped.length, LOG_LIMIT); assert.equal(capped[0].id, 7);
});

test('legacy and new markers identify rounds without inventing unknown history', () => {
  const rows = describeLogs([
    { id: 1, line: '旧记录' }, { id: 2, line: '拉取执行：设备 demo（第 2 次）' },
    { id: 3, line: '[ERROR] Traceback\n  File "task.py", line 3\nValueError: invalid' },
    { id: 4, line: '已下发设备 demo（第 3 次执行）' },
    { id: 5, line: '[INFO] 执行开始：第 3 次，超时 600s' },
    { id: 6, line: '[PROGRESS] 任务进度：运行 15s' }, { id: 7, line: '[SUCCESS] 上传确认：已确认' },
  ]);
  assert.deepEqual(rows.map((r) => r.round), [null, '2', '2', '3', '3', '3', '3']);
  assert.equal(filterLogs(rows, { level: 'error' }).length, 1);
  assert.equal(filterLogs(rows, { round: '3', query: '上传' }).length, 1);
  assert.equal(filterLogs(rows, { round: 'unknown' }).length, 1);
  assert.equal(filterLogs(rows, { level: 'progress' }).length, 1);
  assert.equal(filterLogs(rows, { query: '  VALUEerror  ' }).length, 1);
  assert.match(logText(rows), /File "task.py", line 3\nValueError: invalid/);
});

test('timestamps include the date and exported messages preserve multiline text', () => {
  const createdAt = new Date(2026, 9, 21, 9, 58, 57).getTime() / 1000;
  assert.equal(formatLogTime(createdAt), '2026-10-21 09:58:57');
  assert.equal(formatLogTime('invalid'), '-');
  const message = '<script>unsafe</script>\n下一行';
  assert.equal(logText(describeLogs([{ id: 1, createdAt, line: message }])), '[2026-10-21 09:58:57] [INFO] ' + message);
});
