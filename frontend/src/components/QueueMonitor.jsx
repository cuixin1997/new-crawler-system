import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions, DialogContent, DialogTitle, FormControlLabel, LinearProgress, Stack, Switch, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, TextField, Typography, useMediaQuery, useTheme } from '@mui/material';
import RefreshIcon from '@mui/icons-material/Refresh';
import SearchIcon from '@mui/icons-material/Search';
import { api } from '../api.js';

const integer = (value) => Number.isSafeInteger(value) && value >= 0 ? value.toLocaleString('zh-CN') : '—';
const bytes = (value) => {
  if (!Number.isSafeInteger(value) || value < 0) return '—';
  if (value < 1024) return `${value} B`;
  const unit = value < 1024 ** 2 ? 1 : value < 1024 ** 3 ? 2 : 3;
  return `${(value / 1024 ** unit).toLocaleString('zh-CN', { maximumFractionDigits: 2 })} ${['B', 'KiB', 'MiB', 'GiB'][unit]}`;
};

export default function QueueMonitor({ onClose }) {
  const theme = useTheme();
  const fullScreen = useMediaQuery(theme.breakpoints.down('sm'));
  const [snapshot, setSnapshot] = useState(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [query, setQuery] = useState('');
  const [autoRefresh, setAutoRefresh] = useState(false);
  const mounted = useRef(false);
  const request = useRef(0);
  const inFlight = useRef(false);

  const refresh = useCallback(async () => {
    if (!mounted.current || inFlight.current) return;
    inFlight.current = true;
    const id = ++request.current;
    setLoading(true);
    setError('');
    try {
      const next = await api('Collector.Queues');
      if (!Array.isArray(next?.items) || !next?.totals || !Number.isSafeInteger(next?.checkedAt)) {
        throw new Error('队列统计格式异常，请刷新重试');
      }
      if (mounted.current && id === request.current) setSnapshot(next);
    } catch (e) {
      if (mounted.current && id === request.current) setError(e.message || '队列统计读取失败');
    } finally {
      if (id === request.current) {
        inFlight.current = false;
        if (mounted.current) setLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    mounted.current = true;
    refresh();
    return () => {
      mounted.current = false;
      request.current += 1;
      inFlight.current = false;
    };
  }, [refresh]);

  useEffect(() => {
    if (!autoRefresh) return undefined;
    const timer = window.setInterval(refresh, 10_000);
    return () => window.clearInterval(timer);
  }, [autoRefresh, refresh]);

  const filtered = useMemo(() => {
    const word = query.trim().toLocaleLowerCase();
    return (snapshot?.items || []).filter((item) => !word || [item.name, item.dataType, item.vhost, item.type]
      .some((value) => String(value || '').toLocaleLowerCase().includes(word)));
  }, [snapshot, query]);
  const totals = snapshot?.totals;
  const metrics = [
    ['消息总量', integer(totals?.messages)],
    ['待消费', integer(totals?.ready)],
    ['处理中 · 未确认', integer(totals?.unacknowledged)],
    ['消费者', integer(totals?.consumers)],
    ['消息正文大小', bytes(totals?.bytes)],
  ];

  return <Dialog open onClose={onClose} fullScreen={fullScreen} fullWidth maxWidth="lg" aria-labelledby="queue-monitor-title">
    <DialogTitle id="queue-monitor-title" sx={{ pb: 1 }}>待入库消息</DialogTitle>
    <DialogContent sx={{ pt: '8px !important' }}>
      <Stack spacing={2.5}>
        <Typography variant="body2" color="text.secondary">读取已保存配置对应的 RabbitMQ 虚拟主机。这里统计队列状态；一条消息可能包含多条笔记或评论，消息数不等于数据行数。</Typography>
        <Stack direction="row" useFlexGap sx={{ alignItems: 'center', flexWrap: 'wrap', gap: 1.5 }}>
          <Button variant="outlined" startIcon={loading ? <CircularProgress size={16} /> : <RefreshIcon />} disabled={loading} onClick={refresh}>{loading ? '刷新中…' : '刷新统计'}</Button>
          <FormControlLabel control={<Switch checked={autoRefresh} onChange={(e) => setAutoRefresh(e.target.checked)} />} label="每 10 秒刷新" />
          <Typography variant="caption" color="text.secondary" sx={{ ml: { sm: 'auto' } }} aria-live="polite">{snapshot ? `${error ? '上次成功统计' : '统计时间'}：${new Date(snapshot.checkedAt * 1000).toLocaleString('zh-CN', { hour12: false })}` : '尚未取得统计'}</Typography>
        </Stack>
        {loading && <LinearProgress aria-label="正在读取队列统计" />}
        {error && <Alert severity="error">{error}{snapshot ? '。下方保留上次成功取得的数据。' : ''}</Alert>}
        <Box sx={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(min(100%, 150px), 1fr))', gap: 1.5 }}>
          {metrics.map(([label, value]) => <Card key={label} variant="outlined" sx={{ bgcolor: 'background.default' }}><CardContent sx={{ p: 2, '&:last-child': { pb: 2 } }}>
            <Typography variant="caption" color="text.secondary">{label}</Typography>
            <Typography variant="h6" sx={{ mt: 0.5, overflowWrap: 'anywhere' }}>{value}</Typography>
          </CardContent></Card>)}
        </Box>
        <TextField label="搜索队列或数据类型" size="small" value={query} onChange={(e) => setQuery(e.target.value)} fullWidth slotProps={{ input: { startAdornment: <SearchIcon sx={{ mr: 1, color: 'text.secondary' }} /> } }} />
        {snapshot && <Typography variant="caption" color="text.secondary">显示 {filtered.length} / {snapshot.items.length} 个队列；上方合计包含全部队列。</Typography>}
        <TableContainer sx={{ border: '1px solid', borderColor: 'divider', borderRadius: 2 }}>
          <Table size="small" sx={{ minWidth: 720 }} aria-label="待入库消息队列统计">
            <TableHead><TableRow>
              <TableCell>队列 / 数据类型</TableCell><TableCell align="right">待消费</TableCell><TableCell align="right">未确认</TableCell><TableCell align="right">总量</TableCell><TableCell align="right">消费者</TableCell><TableCell align="right">大小</TableCell><TableCell>状态</TableCell>
            </TableRow></TableHead>
            <TableBody>
              {filtered.map((item) => <TableRow key={`${item.vhost}\n${item.name}`} hover>
                <TableCell sx={{ maxWidth: 380 }}>
                  <Typography variant="body2" sx={{ fontWeight: 600 }}>{item.dataType || '其他数据'}</Typography>
                  <Typography variant="caption" component="div" sx={{ fontFamily: 'monospace', overflowWrap: 'anywhere', mt: 0.5 }}>{item.name}</Typography>
                  <Typography variant="caption" color="text.secondary">{item.vhost || '/'} · {item.type || '未知类型'}</Typography>
                </TableCell>
                <TableCell align="right">{integer(item.ready)}</TableCell><TableCell align="right">{integer(item.unacknowledged)}</TableCell><TableCell align="right">{integer(item.messages)}</TableCell><TableCell align="right">{integer(item.consumers)}</TableCell><TableCell align="right" sx={{ whiteSpace: 'nowrap' }}>{bytes(item.bytes)}</TableCell>
                <TableCell><Chip size="small" variant="outlined" color={item.state === 'running' ? 'success' : 'default'} label={item.state === 'running' ? '正常' : item.state || '未知'} /></TableCell>
              </TableRow>)}
              {!filtered.length && <TableRow><TableCell colSpan={7} align="center" sx={{ py: 5, color: 'text.secondary' }}>{loading && !snapshot ? '正在读取队列…' : !snapshot ? '取得统计后显示队列' : snapshot.items.length ? '没有匹配的队列' : '当前虚拟主机没有队列'}</TableCell></TableRow>}
            </TableBody>
          </Table>
        </TableContainer>
        <Alert severity="info">消息详情、搜索和失败重试由独立入库工具中的暂存记录提供。此窗口只读取统计，不取走消息。</Alert>
      </Stack>
    </DialogContent>
    <DialogActions sx={{ px: 3, py: 2 }}><Button onClick={onClose}>关闭</Button></DialogActions>
  </Dialog>;
}
