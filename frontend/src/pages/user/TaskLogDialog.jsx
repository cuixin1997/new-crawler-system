import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert, Box, Button, Chip, CircularProgress, Dialog, DialogActions, DialogContent,
  DialogTitle, IconButton, InputAdornment, MenuItem, Stack, TextField, Tooltip, Typography, useMediaQuery,
} from '@mui/material';
import { alpha } from '@mui/material/styles';
import CloseIcon from '@mui/icons-material/Close';
import SearchIcon from '@mui/icons-material/Search';
import RefreshIcon from '@mui/icons-material/Refresh';
import PauseIcon from '@mui/icons-material/Pause';
import PlayArrowIcon from '@mui/icons-material/PlayArrow';
import VerticalAlignBottomIcon from '@mui/icons-material/VerticalAlignBottom';
import ContentCopyIcon from '@mui/icons-material/ContentCopy';
import DownloadIcon from '@mui/icons-material/Download';
import ReceiptLongIcon from '@mui/icons-material/ReceiptLong';
import { api } from '../../api.js';
import { useToast } from '../../feedback.jsx';
import { describeLogs, filterLogs, formatLogTime, logText, mergeLogs, LOG_LIMIT, LOG_PAGE_SIZE } from '../../taskLogs.js';

const levels = {
  info: { label: '信息', color: 'text.secondary' }, warning: { label: '提醒', color: 'warning.main' },
  error: { label: '错误', color: 'error.main' }, success: { label: '成功', color: 'success.main' },
  progress: { label: '进度', color: 'info.main' },
};
const statusLabels = { pending: '等待执行', running: '运行中', success: '已成功', fail: '已失败' };
const fetchLogs = (params) => api('Task.Log', params);

export default function TaskLogDialog({ task, onClose, loadLogs = fetchLogs }) {
  const toast = useToast();
  const narrow = useMediaQuery('(max-width:600px)');
  const [rows, setRows] = useState(null);
  const [error, setError] = useState('');
  const [query, setQuery] = useState('');
  const [level, setLevel] = useState('all');
  const [round, setRound] = useState('all');
  const [auto, setAuto] = useState(true);
  const [follow, setFollow] = useState(true);
  const [loading, setLoading] = useState(false);
  const [olderLoading, setOlderLoading] = useState(false);
  const [hasOlder, setHasOlder] = useState(false);
  const [updatedAt, setUpdatedAt] = useState(0);
  const boxRef = useRef(null);
  const rowsRef = useRef([]);
  const autoRef = useRef(true);
  const refreshRef = useRef(() => {});
  const generation = useRef(0);
  const taskId = task?.id;

  useEffect(() => { rowsRef.current = rows || []; }, [rows]);
  useEffect(() => { autoRef.current = auto; }, [auto]);
  useEffect(() => {
    if (!taskId) return;
    const version = ++generation.current;
    let busy = false;
    rowsRef.current = [];
    setRows(null); setError(''); setQuery(''); setLevel('all'); setRound('all');
    setAuto(true); autoRef.current = true; setFollow(true); setHasOlder(false); setUpdatedAt(0); setOlderLoading(false);
    const load = async () => {
      if (busy) return;
      busy = true; setLoading(true);
      const lastId = rowsRef.current.at(-1)?.id;
      try {
        const data = await loadLogs({ id: taskId, limit: lastId ? LOG_LIMIT : LOG_PAGE_SIZE, ...(lastId ? { afterId: lastId } : {}) });
        if (generation.current !== version) return;
        setRows((old) => mergeLogs(old || [], data));
        if (!lastId) setHasOlder(data.length === LOG_PAGE_SIZE);
        setError(''); setUpdatedAt(Date.now());
      } catch (e) { if (generation.current === version) setError(e.message); }
      finally { busy = false; if (generation.current === version) setLoading(false); }
    };
    refreshRef.current = load;
    load();
    const timer = setInterval(() => { if (autoRef.current) load(); }, 3000);
    return () => { generation.current++; clearInterval(timer); refreshRef.current = () => {}; };
  }, [taskId, loadLogs]);

  const annotated = useMemo(() => describeLogs(rows || []), [rows]);
  const visible = useMemo(() => filterLogs(annotated, { query, level, round }), [annotated, query, level, round]);
  const rounds = useMemo(() => [...new Set(annotated.map((row) => row.round).filter(Boolean))].reverse(), [annotated]);
  const errors = annotated.filter((row) => row.level === 'error').length;
  useEffect(() => {
    if ((round !== 'all' && round !== 'unknown' && !rounds.includes(round))
      || (round === 'unknown' && !annotated.some((row) => row.round === null))) setRound('all');
  }, [round, rounds, annotated]);
  useEffect(() => {
    if (follow && boxRef.current) boxRef.current.scrollTop = boxRef.current.scrollHeight;
  }, [rows, query, level, round, follow]);

  const loadOlder = async () => {
    if (olderLoading || !rows?.length) return;
    const version = generation.current;
    setOlderLoading(true); setFollow(false);
    const box = boxRef.current;
    const previousHeight = box?.scrollHeight || 0;
    const previousTop = box?.scrollTop || 0;
    try {
      const data = await loadLogs({ id: taskId, limit: LOG_PAGE_SIZE, beforeId: rows[0].id });
      if (version !== generation.current) return;
      setRows((old) => mergeLogs(data, old || []));
      setHasOlder(data.length === LOG_PAGE_SIZE); setError('');
      requestAnimationFrame(() => {
        if (version === generation.current && box) box.scrollTop = previousTop + box.scrollHeight - previousHeight;
      });
    } catch (e) { if (version === generation.current) setError(e.message); }
    finally { if (version === generation.current) setOlderLoading(false); }
  };
  const copy = async () => {
    try { await navigator.clipboard.writeText(logText(visible)); toast('已复制当前筛选的日志'); }
    catch { toast('复制失败，可下载日志后查看', 'error'); }
  };
  const download = () => {
    const url = URL.createObjectURL(new Blob([logText(visible)], { type: 'text/plain;charset=utf-8' }));
    const link = document.createElement('a'); link.href = url; link.download = `task-${taskId}-logs.txt`; link.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  };

  return <Dialog open={!!task} onClose={onClose} maxWidth="lg" fullWidth fullScreen={narrow}>
    <DialogTitle sx={{ pb: 1.5 }}>
      <Stack direction="row" sx={{ alignItems: 'center', gap: 1.5 }}>
        <Box sx={{ display: 'flex', p: 1, borderRadius: 2, bgcolor: 'action.hover', color: 'primary.main' }}><ReceiptLongIcon /></Box>
        <Box sx={{ flex: 1, minWidth: 0 }}>
          <Typography component="div" sx={{ fontWeight: 700, fontSize: 19 }}>运行日志</Typography>
          <Typography component="div" variant="body2" color="text.secondary" sx={{ overflowWrap: 'anywhere' }}>#{taskId} · {task?.name}</Typography>
        </Box>
        <Chip label={task?.enabled === false || task?.enabled === 0 ? '已暂停' : statusLabels[task?.status] || '任务记录'} color={task?.status === 'running' ? 'warning' : 'default'} variant="outlined" />
        <IconButton aria-label="关闭日志" onClick={onClose}><CloseIcon /></IconButton>
      </Stack>
    </DialogTitle>
    <DialogContent sx={{ display: 'grid', gap: 1.5 }}>
      <Stack direction="row" sx={{ gap: 1, flexWrap: 'wrap', alignItems: 'center' }}>
        <Chip variant="outlined" label={`已读取 ${rows?.length || 0} 条`} />
        <Chip variant="outlined" label={`错误 ${errors} 条`} color={errors ? 'error' : 'default'} onClick={() => setLevel(level === 'error' ? 'all' : 'error')} />
        <Chip variant="outlined" label={rounds.length ? `${rounds.length} 个执行轮次` : '轮次未标记'} />
        <Typography variant="caption" color="text.secondary" sx={{ ml: 'auto' }}>{updatedAt ? `更新于 ${formatLogTime(updatedAt / 1000)}` : '正在读取日志'}</Typography>
      </Stack>
      <Stack direction="row" sx={{ gap: 1, flexWrap: 'wrap' }}>
        <TextField placeholder="搜索关键词、错误或设备" value={query} onChange={(e) => setQuery(e.target.value)} sx={{ flex: '1 1 240px' }}
          slotProps={{ input: { startAdornment: <InputAdornment position="start"><SearchIcon fontSize="small" /></InputAdornment> } }} />
        <TextField select label="日志级别" value={level} onChange={(e) => setLevel(e.target.value)} sx={{ minWidth: 120 }}>
          <MenuItem value="all">全部级别</MenuItem>{Object.entries(levels).map(([key, value]) => <MenuItem key={key} value={key}>{value.label}</MenuItem>)}
        </TextField>
        <TextField select label="执行轮次" value={round} onChange={(e) => setRound(e.target.value)} sx={{ minWidth: 145 }}>
          <MenuItem value="all">全部轮次</MenuItem>{rounds.map((n) => <MenuItem key={n} value={n}>第 {n} 次执行</MenuItem>)}
          {annotated.some((row) => row.round === null) && <MenuItem value="unknown">未标记轮次</MenuItem>}
        </TextField>
        <Tooltip title={auto ? '暂停刷新，方便阅读历史' : '每 3 秒读取新增日志'}><Button variant="outlined" startIcon={auto ? <PauseIcon /> : <PlayArrowIcon />} onClick={() => setAuto(!auto)}>{auto ? '暂停刷新' : '继续刷新'}</Button></Tooltip>
        <Tooltip title="立即读取新增日志"><span><IconButton aria-label="刷新日志" disabled={loading} onClick={() => refreshRef.current()}><RefreshIcon /></IconButton></span></Tooltip>
      </Stack>
      {error && <Alert severity="error">日志读取失败：{error}。已读取的记录仍可查看，请重试刷新。</Alert>}
      <Box sx={{ bgcolor: 'background.paper', color: 'text.primary', borderRadius: 2, border: 1, borderColor: 'divider', overflow: 'hidden' }}>
        <Stack direction="row" sx={{ gap: 1, alignItems: 'center', px: 2, py: 1, borderBottom: 1, borderColor: 'divider', bgcolor: 'background.default' }}>
          <Box sx={{ width: 7, height: 7, borderRadius: '50%', bgcolor: auto ? 'success.main' : 'warning.main' }} />
          <Typography variant="caption">{auto ? '实时跟踪 · 每 3 秒刷新' : '刷新已暂停'}</Typography>
          <Button size="small" startIcon={<VerticalAlignBottomIcon />} onClick={() => setFollow(!follow)} sx={{ ml: 'auto', color: follow ? 'primary.main' : 'text.secondary' }}>{follow ? '跟随最新' : '回到最新并跟随'}</Button>
        </Stack>
        <Box ref={boxRef} role="log" aria-label="任务运行记录" onScroll={() => {
          const box = boxRef.current;
          if (box && box.scrollHeight - box.scrollTop - box.clientHeight > 64) setFollow(false);
        }} sx={{ height: 'min(52vh, 560px)', minHeight: 240, overflow: 'auto', fontFamily: 'Consolas, "Microsoft YaHei", monospace', fontSize: 13 }}>
          {hasOlder && (rows?.length || 0) < LOG_LIMIT && <Box sx={{ textAlign: 'center', py: 1 }}><Button size="small" onClick={loadOlder} disabled={olderLoading} sx={{ color: 'primary.main' }}>{olderLoading ? '正在读取…' : '加载更早的日志'}</Button></Box>}
          {!rows && !error ? <Box sx={{ textAlign: 'center', py: 8 }}><CircularProgress size={25} /></Box>
            : !visible.length ? <Box sx={{ textAlign: 'center', py: 8, color: 'text.secondary' }}>{rows?.length ? '没有匹配的日志，请调整筛选条件' : '暂无日志，等待设备执行或上报'}</Box>
              : visible.map((row) => <Box key={row.id} sx={{ display: 'grid', gridTemplateColumns: { xs: '1fr', sm: '154px 48px minmax(0, 1fr)' }, gap: { xs: 0.5, sm: 1.5 }, px: 2, py: 1, borderBottom: 1, borderTop: row.start ? 1 : undefined, borderColor: 'divider', bgcolor: (theme) => row.start ? alpha(theme.palette.primary.main, 0.07) : row.level === 'error' ? alpha(theme.palette.error.main, 0.055) : undefined, '&:hover': { bgcolor: 'action.hover' } }}>
                <Box component="time" sx={{ color: 'text.secondary', fontSize: 11.5 }}>{formatLogTime(row.createdAt)}</Box>
                <Box component="span" sx={{ color: levels[row.level].color, fontSize: 11.5, fontWeight: 700 }}>{levels[row.level].label}</Box>
                <Box component="span" sx={{ color: 'text.primary', whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', lineHeight: 1.8 }}>{row.message}</Box>
              </Box>)}
        </Box>
      </Box>
      <Typography variant="caption" color="text.secondary">显示 {visible.length} / {rows?.length || 0} 条 · 每任务最多保留 {LOG_LIMIT.toLocaleString()} 条 · 向上滚动查看历史时暂停跟随，刷新只读取新增记录</Typography>
    </DialogContent>
    <DialogActions sx={{ px: 3, pb: 2, flexWrap: 'wrap', gap: 0.5 }}>
      <Button startIcon={<ContentCopyIcon />} disabled={!visible.length} onClick={copy}>复制筛选结果</Button>
      <Button startIcon={<DownloadIcon />} disabled={!visible.length} onClick={download}>下载日志</Button>
      <Button onClick={onClose}>关闭</Button>
    </DialogActions>
  </Dialog>;
}
