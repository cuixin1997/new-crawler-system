import { useEffect, useRef, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, FormControlLabel, IconButton, InputAdornment, MenuItem, Radio,
  RadioGroup, Stack, Tab, Tabs, TextField, Tooltip, Typography,
} from '@mui/material';
import AddTaskIcon from '@mui/icons-material/AddTask';
import PlayArrowIcon from '@mui/icons-material/PlayArrow';
import PauseIcon from '@mui/icons-material/Pause';
import ReceiptLongIcon from '@mui/icons-material/ReceiptLong';
import DeleteIcon from '@mui/icons-material/Delete';
import SearchIcon from '@mui/icons-material/Search';
import ClearIcon from '@mui/icons-material/Clear';
import ContentCopyIcon from '@mui/icons-material/ContentCopy';
import { DataGrid } from '@mui/x-data-grid';
import { api, getLoginUser } from '../../api.js';
import { gridLocaleText, centerCols } from '../../gridLocale.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';

/** 任务级别文案与配色 */
const LEVELS = [
  { value: 0, label: '跟任务', hint: '周期抓「列表」，可设间隔重复', color: 'primary' },
  { value: 1, label: '1级任务', hint: '抓跟任务发现的目标（如「详情」）', color: 'info' },
  { value: 2, label: '2级任务', hint: '再下一层', color: 'warning' },
];
const levelOf = (v) => LEVELS[v] || { label: `级别${v}`, color: 'default' };

/** 状态 → 中文文案与颜色（列表 Chip 与上级下拉共用，未知状态回退显示原码） */
const STATUS_MAP = {
  pending: ['等待', 'info'],
  running: ['运行中', 'warning'],
  success: ['成功', 'success'],
  fail: ['失败', 'error'],
};
const statusText = (row) => (row && !row.enabled ? '已暂停' : (STATUS_MAP[row?.status] || [row?.status])[0]);

function StatusChip({ row }) {
  if (!row.enabled) return <Chip label="已暂停" size="small" variant="outlined" />;
  const [label, color] = STATUS_MAP[row.status] || [row.status, 'default'];
  return <Chip label={label} color={color} size="small" />;
}

const fmtTime = (v) => (v ? new Date(v * 1000).toLocaleString() : '-');
const fmtInterval = (s) => (s > 0 ? (s % 3600 === 0 ? `每 ${s / 3600} 小时` : s % 60 === 0 ? `每 ${s / 60} 分钟` : `每 ${s} 秒`) : '一次性');

/** DataGrid 空态：区分「还没有任务」与「筛选无结果」 */
function EmptyTasksOverlay() {
  return (
    <Stack spacing={0.5} sx={{ pt: '180px', alignItems: 'center' }}>
      <Typography variant="body2" color="text.secondary">暂无任务</Typography>
      <Typography variant="caption" color="text.secondary">点右上角「提交任务」创建第一个任务</Typography>
    </Stack>
  );
}
function NoMatchOverlay() {
  return (
    <Stack sx={{ pt: '180px' }}>
      <Typography variant="body2" color="text.secondary" align="center">没有匹配的任务，换个条件试试</Typography>
    </Stack>
  );
}

export default function Tasks() {
  const toast = useToast();
  const confirm = useConfirm();
  const isAdmin = getLoginUser().group === 'admin';
  const [tab, setTab] = useState(-1); // -1 全部 / 0 跟 / 1 一级 / 2 二级
  const [rows, setRows] = useState(null);
  const [devices, setDevices] = useState([]);
  const [deviceErr, setDeviceErr] = useState('');
  const [bizs, setBizs] = useState([]);
  const [bizErr, setBizErr] = useState('');
  const [err, setErr] = useState('');
  const [q, setQ] = useState('');
  const [childOf, setChildOf] = useState(null); // {id, name} 正在下钻查看某任务的子任务
  const [lastAt, setLastAt] = useState(0);
  const [tick, setTick] = useState(0); // 操作成功后 +1 立即刷新，不等轮询

  // 提交任务弹窗
  const [open, setOpen] = useState(false);
  const [form, setForm] = useState({ name: '', bizCode: '', level: 0, parentId: 0, params: '', runMode: 'once', intervalMin: 5, timeoutSec: 600 });
  const [parents, setParents] = useState([]);
  const [formErr, setFormErr] = useState('');
  const [saving, setSaving] = useState(false);

  // 日志弹窗
  const [logFor, setLogFor] = useState(null);
  const [logLines, setLogLines] = useState(null);
  const [logErr, setLogErr] = useState('');
  const logBoxRef = useRef(null);
  const logStick = useRef(true); // 用户没往上翻时新日志自动滚底

  // 列表 + 在线设备 5 秒轮询（任务状态由执行器带外变更）
  useEffect(() => {
    let stop = false;
    const load = () => {
      api('Task.List', tab === -1 ? {} : { level: tab })
        .then((r) => { if (!stop) { setRows(r); setLastAt(Date.now()); } })
        .catch((e) => !stop && setErr(e.message));
      api('Device.List')
        .then((r) => { if (!stop) { setDevices(r); setDeviceErr(''); } })
        .catch((e) => !stop && setDeviceErr(e.message));
    };
    load();
    const timer = setInterval(load, 5000);
    return () => { stop = true; clearInterval(timer); };
  }, [tab, tick]);

  // 业务目录装载一次
  useEffect(() => {
    api('Biz.List').then((r) => { setBizs(r); setBizErr(''); }).catch((e) => setBizErr(e.message));
  }, []);

  // 上级任务候选（level≥1 时按相邻级别拉取）
  useEffect(() => {
    if (open && form.level > 0) {
      api('Task.List', { level: form.level - 1 }).then(setParents).catch(() => setParents([]));
    }
  }, [open, form.level]);

  const openSubmit = () => {
    setForm({ name: '', bizCode: bizs.find((b) => b.enabled)?.code || '', level: 0, parentId: 0, params: '', runMode: 'once', intervalMin: 5, timeoutSec: 600 });
    setFormErr('');
    setOpen(true);
  };

  const submit = async () => {
    setFormErr('');
    let params = form.params.trim();
    if (params) {
      try {
        const v = JSON.parse(params);
        if (typeof v !== 'object' || v === null || Array.isArray(v)) throw new Error();
      } catch {
        setFormErr('参数必须是 JSON 对象，如 {"url":"https://..."}');
        return;
      }
    }
    if (form.level > 0 && !form.parentId) {
      setFormErr(`${levelOf(form.level).label}必须选择上级任务`);
      return;
    }
    setSaving(true);
    try {
      await api('Task.Submit', {
        name: form.name.trim(),
        bizCode: form.bizCode,
        level: form.level,
        parentId: form.level > 0 ? form.parentId : 0,
        params,
        intervalSeconds: form.runMode === 'interval' ? Math.max(1, Math.round(form.intervalMin)) * 60 : 0,
        timeoutSeconds: Math.max(10, Math.round(form.timeoutSec) || 600),
      });
      setOpen(false);
      toast('任务已提交，等待调度分配设备');
      setTick((t) => t + 1);
    } catch (e) {
      setFormErr(e.message);
    } finally {
      setSaving(false);
    }
  };

  /** 行操作：确认（可选）→ 调接口 → toast + 立即刷新 */
  const act = (service, id, { confirm: confirmText, success } = {}) => async () => {
    if (confirmText && !(await confirm({ title: '确认操作', content: confirmText, danger: true, confirmText: '删除' }))) return;
    try {
      await api(service, { id });
      if (success) toast(success);
      setTick((t) => t + 1);
    } catch (e) {
      setErr(e.message);
    }
  };

  const openLog = (row) => {
    setLogFor(row);
    setLogLines(null);
    setLogErr('');
    logStick.current = true;
  };

  // 日志弹窗打开期间 5 秒轮询（任务被删除时自动关闭弹窗）
  useEffect(() => {
    if (!logFor) return;
    let stop = false;
    const load = () => api('Task.Log', { id: logFor.id, limit: 200 })
      .then((r) => !stop && setLogLines(r))
      .catch((e) => {
        if (stop) return;
        if (e.ret === 400) {
          setLogFor(null);
          setErr('任务已被删除，日志已不可查看');
        } else {
          setLogErr(e.message);
        }
      });
    load();
    const timer = setInterval(load, 5000);
    return () => { stop = true; clearInterval(timer); };
  }, [logFor]);

  // 新日志到达时自动滚底（用户主动上翻查看历史时不打扰）
  useEffect(() => {
    const el = logBoxRef.current;
    if (el && logStick.current) el.scrollTop = el.scrollHeight;
  }, [logLines]);

  const copyLog = async () => {
    const text = (logLines || [])
      .map((l) => `[${new Date(l.createdAt * 1000).toLocaleTimeString()}] ${l.line}`)
      .join('\n');
    try {
      await navigator.clipboard.writeText(text);
      toast('日志已复制到剪贴板');
    } catch {
      toast('复制失败，请手动选择文本复制', 'error');
    }
  };

  const online = devices.filter((d) => d.online);
  const enabledBizs = bizs.filter((b) => b.enabled);

  // 搜索 + 子任务下钻过滤（纯数字按 ID 精确匹配，其余按名称/业务模糊匹配）
  const qTrim = q.trim().toLowerCase();
  const matchQ = (r) => {
    if (!qTrim) return true;
    if (/^\d+$/.test(qTrim)) return String(r.id) === qTrim;
    return (r.name || '').toLowerCase().includes(qTrim) || (r.bizCode || '').toLowerCase().includes(qTrim);
  };
  const visible = (rows || []).filter((r) => (!childOf || r.parentId === childOf.id) && matchQ(r));
  const filtering = !!qTrim || !!childOf;

  const drillChildren = (row) => {
    setTab(row.level + 1);
    setChildOf({ id: row.id, name: row.name });
    setQ('');
  };
  const locateParent = (row) => {
    setTab(-1);
    setChildOf(null);
    setQ(String(row.parentId));
  };

  const columns = [
    { field: 'id', headerName: 'ID', width: 70 },
    { field: 'name', headerName: '任务名称', width: 190 },
    { field: 'bizCode', headerName: '业务', width: 110 },
    { field: 'level', headerName: '级别', width: 92, renderCell: (p) => (
      <Tooltip title={levelOf(p.value).hint}><Chip label={levelOf(p.value).label} size="small" variant="outlined" color={levelOf(p.value).color} /></Tooltip>
    ) },
    { field: 'status', headerName: '状态', width: 150, renderCell: (p) => (
      <Stack direction="row" spacing={0.5} sx={{ justifyContent: 'center', alignItems: 'center' }}>
        <StatusChip row={p.row} />
        {p.row.childCount > 0 && (
          <Tooltip title={`查看 ${p.row.childCount} 个子任务`}>
            <Chip label={`${p.row.childCount}子`} size="small" variant="outlined"
              onClick={() => drillChildren(p.row)} sx={{ cursor: 'pointer' }} />
          </Tooltip>
        )}
      </Stack>
    ) },
    { field: 'parentId', headerName: '上级', width: 80, renderCell: (p) => (p.value > 0 ? (
      <Tooltip title="定位上级任务">
        <Typography variant="body2" component="span" onClick={() => locateParent(p.row)}
          sx={{ cursor: 'pointer', color: 'primary.main', '&:hover': { textDecoration: 'underline' } }}>
          #{p.value}
        </Typography>
      </Tooltip>
    ) : <Typography variant="body2" component="span">-</Typography>) },
    ...(isAdmin ? [{ field: 'submitter', headerName: '提交人', width: 100 }] : []),
    { field: 'interval', headerName: '执行方式', width: 100, renderCell: (p) => <Typography variant="body2" component="span">{fmtInterval(p.row.intervalSeconds)}</Typography> },
    { field: 'deviceName', headerName: '执行设备', width: 110, renderCell: (p) => <Typography variant="body2" component="span">{p.value || '-'}</Typography> },
    { field: 'lastMessage', headerName: '上次结果', flex: 1, renderCell: (p) => (
      <Tooltip title={p.row.lastMessage || ''}><Typography variant="body2" noWrap component="span">{p.row.lastMessage || '-'}</Typography></Tooltip>
    ) },
    { field: 'runCount', headerName: '次数', width: 70 },
    { field: 'nextRunAt', headerName: '下次执行', width: 160, renderCell: (p) => <Typography variant="body2" component="span">{p.row.enabled && p.row.status !== 'running' ? fmtTime(p.value) : '-'}</Typography> },
    { field: 'op', headerName: '操作', width: 170, sortable: false, renderCell: (p) => (
      <Stack direction="row" sx={{ justifyContent: 'center' }}>
        <Tooltip title="立即执行一次"><span>
          <IconButton size="small" disabled={p.row.status === 'running'}
            onClick={act('Task.Run', p.row.id, { success: '已加入执行队列' })}>
            <PlayArrowIcon fontSize="small" />
          </IconButton>
        </span></Tooltip>
        {p.row.enabled ? (
          <Tooltip title="暂停调度"><IconButton size="small" onClick={act('Task.Pause', p.row.id, { success: '已暂停调度' })}><PauseIcon fontSize="small" /></IconButton></Tooltip>
        ) : (
          <Tooltip title="恢复调度"><IconButton size="small" onClick={act('Task.Resume', p.row.id, { success: '已恢复调度' })}><PlayArrowIcon fontSize="small" /></IconButton></Tooltip>
        )}
        <Tooltip title="运行日志"><IconButton size="small" onClick={() => openLog(p.row)}><ReceiptLongIcon fontSize="small" /></IconButton></Tooltip>
        <Tooltip title={p.row.childCount > 0 ? '有子任务，需先删除子任务' : '删除任务'}><span>
          <IconButton size="small" color="error" disabled={p.row.childCount > 0}
            onClick={act('Task.Delete', p.row.id, { confirm: `确定删除任务「${p.row.name}」及其全部日志？删除后不可恢复`, success: '任务已删除' })}>
            <DeleteIcon fontSize="small" />
          </IconButton>
        </span></Tooltip>
      </Stack>
    ) },
  ];

  return (
    <Stack spacing={2}>
      <PageHeader
        title="任务管理"
        subtitle="跟任务（周期抓列表）→ 1级任务 → 2级任务；执行器跑完上级任务会自动申报下级任务。系统只记录状态与日志"
        action={
          <Button variant="contained" startIcon={<AddTaskIcon />} onClick={openSubmit}>提交任务</Button>
        }
      />
      <Stack direction="row" spacing={1} sx={{ alignItems: 'center', flexWrap: 'wrap' }}>
        <Typography variant="body2" color="text.secondary">执行器：</Typography>
        {deviceErr ? (
          <Typography variant="caption" color="error">设备状态加载失败：{deviceErr}</Typography>
        ) : (
          <>
            {devices.length === 0 && <Typography variant="body2" color="text.secondary">暂无设备注册</Typography>}
            {devices.map((d) => (
              <Chip key={d.id} size="small" color={d.online ? 'success' : 'default'} variant={d.online ? 'filled' : 'outlined'}
                label={d.online ? `${d.name} · 在线${d.runningNow > 0 ? `·执行中 ${d.runningNow}` : ''}` : `${d.name} · 离线`} />
            ))}
            {!online.length && devices.length > 0 && (
              <Typography variant="caption" color="warning.main">所有设备离线，任务会排队等待</Typography>
            )}
          </>
        )}
        {lastAt > 0 && (
          <Typography variant="caption" color="text.disabled" sx={{ ml: 'auto' }}>
            更新于 {new Date(lastAt).toLocaleTimeString()} · 5 秒自动刷新
          </Typography>
        )}
      </Stack>
      {err && <Alert severity="error" onClose={() => setErr('')}>{err}</Alert>}
      <Stack direction="row" sx={{ alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap' }}>
        <Tabs value={tab} onChange={(_, v) => { setTab(v); setRows(null); setChildOf(null); }}>
          <Tab label="全部" value={-1} />
          {LEVELS.map((l) => <Tab key={l.value} label={l.label} value={l.value} />)}
        </Tabs>
        <TextField
          size="small" placeholder="搜索：名称 / 业务 / ID" sx={{ width: 230 }} value={q}
          onChange={(e) => setQ(e.target.value)}
          slotProps={{
            input: {
              startAdornment: <InputAdornment position="start"><SearchIcon fontSize="small" /></InputAdornment>,
              endAdornment: q && (
                <InputAdornment position="end" sx={{ cursor: 'pointer' }}>
                  <IconButton size="small" onClick={() => setQ('')}><ClearIcon fontSize="small" /></IconButton>
                </InputAdornment>
              ),
            },
          }}
        />
      </Stack>
      {childOf && (
        <Stack direction="row" sx={{ alignItems: 'center' }}>
          <Chip size="small" color="primary" variant="outlined"
            label={`正在查看 #${childOf.id} ${childOf.name} 的子任务`} sx={{ borderRadius: 1 }}
            onDelete={() => setChildOf(null)} />
        </Stack>
      )}
      <Card>
        <CardContent sx={{ height: 600 }}>
          {!rows ? (
            <CircularProgress />
          ) : (
            <DataGrid
              rows={visible.map((t) => ({ ...t, interval: t.intervalSeconds, op: '' }))}
              columns={centerCols(columns)}
              pageSizeOptions={[10, 25, 50]}
              initialState={{ pagination: { paginationModel: { page: 0, pageSize: 25 } } }}
              localeText={gridLocaleText}
              disableRowSelectionOnClick
              slots={{ noRowsOverlay: filtering ? NoMatchOverlay : EmptyTasksOverlay }}
              sx={{ border: 'none', height: 520 }}
            />
          )}
        </CardContent>
      </Card>

      <Dialog open={open} onClose={() => setOpen(false)} maxWidth="sm" fullWidth>
        <DialogTitle>提交任务</DialogTitle>
        <DialogContent sx={{ pt: '16px !important', display: 'grid', gap: 2 }}>
          {formErr && <Alert severity="error">{formErr}</Alert>}
          {bizErr && <Alert severity="warning">业务目录加载失败：{bizErr}</Alert>}
          {!bizErr && enabledBizs.length === 0 && (
            <Alert severity="info">暂无可用业务：任务必须挂在一个业务下，请先联系管理员在管理后台「业务管理」中创建</Alert>
          )}
          <TextField label="任务名称" size="small" value={form.name} slotProps={{ input: { maxLength: 100 } }}
            onChange={(e) => setForm({ ...form, name: e.target.value })} />
          <TextField select label="业务（执行器按业务接单）" size="small" value={form.bizCode}
            onChange={(e) => setForm({ ...form, bizCode: e.target.value })}>
            {enabledBizs.map((b) => (
              <MenuItem key={b.code} value={b.code}>{b.name}（{b.code}）</MenuItem>
            ))}
          </TextField>
          <RadioGroup row value={form.level}
            onChange={(e) => setForm({ ...form, level: Number(e.target.value), parentId: 0 })}>
            {LEVELS.map((l) => (
              <FormControlLabel key={l.value} value={l.value} control={<Radio size="small" />} label={l.label} />
            ))}
          </RadioGroup>
          <Typography variant="caption" color="text.secondary" sx={{ mt: -1.5 }}>
            {levelOf(form.level).hint}
          </Typography>
          {form.level > 0 && (
            <TextField select label="上级任务（必选，级别须相邻）" size="small" value={form.parentId}
              onChange={(e) => setForm({ ...form, parentId: Number(e.target.value) })}>
              <MenuItem value={0} disabled>请选择{levelOf(form.level - 1).label}</MenuItem>
              {parents.map((p) => (
                <MenuItem key={p.id} value={p.id}>#{p.id} {p.name}（{statusText(p)}）</MenuItem>
              ))}
            </TextField>
          )}
          <TextField label="参数（JSON 对象，留空用业务默认参数）" size="small" multiline minRows={2}
            value={form.params} placeholder='{"url":"https://example.com/"}'
            onChange={(e) => setForm({ ...form, params: e.target.value })} />
          <RadioGroup row value={form.runMode}
            onChange={(e) => setForm({ ...form, runMode: e.target.value })}>
            <FormControlLabel value="once" control={<Radio size="small" />} label="一次性" />
            <FormControlLabel value="interval" control={<Radio size="small" />} label="间隔重复" />
          </RadioGroup>
          {form.runMode === 'interval' && (
            <Stack direction="row" spacing={1} sx={{ alignItems: 'center' }}>
              <TextField label="间隔" type="number" size="small" sx={{ width: 120 }}
                value={form.intervalMin} slotProps={{ htmlInput: { min: 1 } }}
                onChange={(e) => setForm({ ...form, intervalMin: e.target.value })} />
              <Typography variant="body2" color="text.secondary">分钟（提交后按 10 秒整数倍换算，最小 1 分钟）</Typography>
            </Stack>
          )}
          <TextField label="单次超时（秒）" type="number" size="small" sx={{ width: 200 }}
            value={form.timeoutSec} slotProps={{ htmlInput: { min: 10, max: 86400 } }}
            onChange={(e) => setForm({ ...form, timeoutSec: e.target.value })}
            helperText="超时未回报的任务会被判失败" />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setOpen(false)}>取消</Button>
          <Button variant="contained" onClick={submit}
            disabled={!form.name.trim() || !form.bizCode || saving}>
            {saving ? '提交中...' : '提交'}
          </Button>
        </DialogActions>
      </Dialog>

      <Dialog open={!!logFor} onClose={() => setLogFor(null)} maxWidth="md" fullWidth>
        <DialogTitle>运行日志：#{logFor?.id} {logFor?.name}</DialogTitle>
        <DialogContent sx={{ pt: '16px !important' }}>
          {logErr && <Alert severity="error">{logErr}</Alert>}
          {!logLines ? (
            <Box sx={{ display: 'flex', justifyContent: 'center', py: 4 }}><CircularProgress /></Box>
          ) : logLines.length === 0 ? (
            <Typography variant="body2" color="text.secondary" sx={{ py: 2 }}>暂无日志（等待调度或执行器上报）</Typography>
          ) : (
            <Box ref={logBoxRef} onScroll={() => {
              const el = logBoxRef.current;
              logStick.current = el.scrollHeight - el.scrollTop - el.clientHeight < 40;
            }}
              sx={{ maxHeight: 420, overflow: 'auto', bgcolor: '#f6f8fa', borderRadius: 1, p: 1.5, fontFamily: 'Consolas, monospace', fontSize: 13, lineHeight: 1.7 }}>
              {logLines.map((l) => (
                <Box key={l.id}>
                  <Typography component="span" variant="caption" color="text.secondary" sx={{ mr: 1, fontFamily: 'inherit' }}>
                    {new Date(l.createdAt * 1000).toLocaleTimeString()}
                  </Typography>
                  <Typography component="span" variant="body2" sx={{ fontFamily: 'inherit' }}>{l.line}</Typography>
                </Box>
              ))}
              <Typography variant="caption" color="text.secondary" sx={{ display: 'block', mt: 1 }}>
                共 {logLines.length} 行（最近 5 秒自动刷新）
              </Typography>
            </Box>
          )}
        </DialogContent>
        <DialogActions>
          <Button startIcon={<ContentCopyIcon />} disabled={!logLines?.length} onClick={copyLog}>复制日志</Button>
          <Button onClick={() => setLogFor(null)}>关闭</Button>
        </DialogActions>
      </Dialog>
    </Stack>
  );
}
