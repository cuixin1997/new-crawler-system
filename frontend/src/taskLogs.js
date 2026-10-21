export const LOG_LIMIT = 5000;
export const LOG_PAGE_SIZE = 500;

export function mergeLogs(previous = [], incoming = []) {
  const byId = new Map(previous.map((row) => [row.id, row]));
  incoming.forEach((row) => byId.set(row.id, row));
  return [...byId.values()].sort((a, b) => a.id - b.id).slice(-LOG_LIMIT);
}

export function describeLogs(rows = []) {
  let round = null;
  return rows.map((row) => {
    const text = String(row.line ?? '');
    const message = text.replace(/^\[[A-Z]+\]\s*/, '');
    const start = /^(?:拉取执行|已下发设备|执行开始)/.test(message);
    const marker = start && text.match(/第\s*(\d+)\s*次/);
    if (marker) round = marker[1];
    const declared = text.match(/^\[(INFO|WARN|ERROR|SUCCESS|PROGRESS)\]/)?.[1];
    let level = { INFO: 'info', WARN: 'warning', ERROR: 'error', SUCCESS: 'success', PROGRESS: 'progress' }[declared] || 'info';
    if (!declared) {
      if (/Traceback|Exception|执行结束：失败|执行异常|ERROR:|失败|执行超时|任务超时|已中断/i.test(text)) level = 'error';
      else if (/警告|重试|冷却|未就绪|跳过|等待.*确认/i.test(text)) level = 'warning';
      else if (/执行结束：成功|任务完成|上传确认|上传成功/i.test(text)) level = 'success';
    }
    return { ...row, text, message, level, round, start };
  });
}

export function filterLogs(rows, { query = '', level = 'all', round = 'all' } = {}) {
  const keyword = query.trim().toLowerCase();
  return rows.filter((row) => (level === 'all' || row.level === level)
    && (round === 'all' || (row.round ?? 'unknown') === round)
    && (!keyword || row.text.toLowerCase().includes(keyword)));
}

export function formatLogTime(seconds) {
  const date = new Date(Number(seconds) * 1000);
  if (Number.isNaN(date.getTime())) return '-';
  const pad = (n) => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}

export function logText(rows) {
  return rows.map((row) => `[${formatLogTime(row.createdAt)}] [${row.level.toUpperCase()}] ${row.message ?? row.text}`).join('\n');
}
