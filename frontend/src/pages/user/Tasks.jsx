import { useEffect, useRef, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, FormControlLabel, IconButton, InputAdornment, MenuItem, Radio,
  RadioGroup, Stack, Tab, Tabs, TextField, Tooltip, Typography,
} from '@mui/material';
import AddTaskIcon from '@mui/icons-material/AddTask';
import EditIcon from '@mui/icons-material/Edit';
import PlayArrowIcon from '@mui/icons-material/PlayArrow';
import PauseIcon from '@mui/icons-material/Pause';
import ReceiptLongIcon from '@mui/icons-material/ReceiptLong';
import DeleteIcon from '@mui/icons-material/Delete';
import AdminPanelSettingsIcon from '@mui/icons-material/AdminPanelSettings';
import SearchIcon from '@mui/icons-material/Search';
import ClearIcon from '@mui/icons-material/Clear';
import ContentCopyIcon from '@mui/icons-material/ContentCopy';
import ContentCutIcon from '@mui/icons-material/ContentCut';
import LinkIcon from '@mui/icons-material/Link';
import { DataGrid } from '@mui/x-data-grid';
import { api, getLoginUser } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';

/** 任务级别文案与配色 */
const LEVELS = [
  { value: 0, label: '跟任务', hint: '入口任务，可直接采集或按页面规则创建一级任务', color: 'primary' },
  { value: 1, label: '1级任务', hint: '可直接采集或按页面规则创建二级任务', color: 'info' },
  { value: 2, label: '2级任务', hint: '最深任务层级，不再派生下级', color: 'warning' },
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
  if (!row.enabled) return <Chip label="已暂停" variant="outlined" />;
  const [label, color] = STATUS_MAP[row.status] || [row.status, 'default'];
  return <Chip label={label} color={color} />;
}

const fmtTime = (v) => (v ? new Date(v * 1000).toLocaleString() : '-');
const fmtInterval = (s) => (s > 0 ? (s % 3600 === 0 ? `每 ${s / 3600} 小时` : s % 60 === 0 ? `每 ${s / 60} 分钟` : `每 ${s} 秒`) : '一次性');

/** 间隔单位（秒/分钟/小时），录入与回显共用 */
const UNITS = [{ label: '秒', sec: 1 }, { label: '分钟', sec: 60 }, { label: '小时', sec: 3600 }];
/** 间隔秒数 → 可整除的最大单位表示（3600→1小时，90→90秒） */
const splitInterval = (sec) => {
  if (sec > 0 && sec % 3600 === 0) return { val: sec / 3600, unitIdx: 2 };
  if (sec > 0 && sec % 60 === 0) return { val: sec / 60, unitIdx: 1 };
  return { val: sec > 0 ? sec : 5, unitIdx: sec > 0 ? 0 : 1 };
};
/** 表单间隔值 → 秒数 */
const intervalToSeconds = (val, unitIdx) => Math.max(1, Math.round(Number(val) || 0)) * UNITS[unitIdx].sec;

/** 参数 JSON → 「参数名=值」多行文本（每行一个；对象/数组的值仍以 JSON 表示），用户不直接接触 JSON 语法 */
const paramsToText = (json) => {
  const s = (json && typeof json === 'object' ? JSON.stringify(json) : String(json || '')).trim();
  if (!s) return '';
  let obj;
  try { obj = JSON.parse(s); } catch { return s; }
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return s;
  return Object.entries(obj).map(([k, v]) => `${k}=${typeof v === 'string' ? v : JSON.stringify(v)}`).join('\n');
};
/** 「参数名=值」的值 → 自动识别类型：整数/小数/true/false/对象数组（前导零保留为字符串） */
const coerceParamValue = (s) => {
  if (/^-?\d+$/.test(s) && !/^-?0\d/.test(s)) return Number(s);
  if (/^-?(0|[1-9]\d*)\.\d+$/.test(s)) return Number(s);
  if (s === 'true' || s === 'false') return s === 'true';
  if (s.startsWith('{') || s.startsWith('[')) { try { return JSON.parse(s); } catch { /* 不是合法 JSON 就当字符串 */ } }
  return s;
};
/** 「参数名=值」多行文本 → JSON 对象串；直接粘 JSON 对象也兼容。解析失败返回 null，空文本返回 ''（用业务默认参数） */
const textToParams = (text) => {
  const t = text.trim();
  if (!t) return '';
  if (t.startsWith('{')) {
    try {
      const v = JSON.parse(t);
      if (v && typeof v === 'object' && !Array.isArray(v)) return t;
    } catch { /* 落到按行解析 */ }
  }
  const out = {};
  for (const line of t.split('\n')) {
    const s = line.trim();
    if (!s) continue;
    const i = s.indexOf('=');
    if (i <= 0) return null;
    const key = s.slice(0, i).trim();
    if (!key) return null;
    out[key] = coerceParamValue(s.slice(i + 1).trim());
  }
  return JSON.stringify(out);
};
/** 批量名称解析：换行/空格/逗号/顿号/分号分隔，去重保序 */
const parseNames = (text) => {
  const seen = new Set();
  const names = [];
  for (const n of text.split(/[\s,，、;；]+/)) {
    const t = n.trim();
    if (t && !seen.has(t)) { seen.add(t); names.push(t); }
  }
  return names;
};
const PARAMS_HINT = '每行一个「参数名=值」，如 url=https://example.com/';
const PARAMS_ERROR = '参数格式：每行一个「参数名=值」，如 url=https://example.com/';

/** DataGrid 空态：区分「还没有任务」与「筛选无结果」（自定义 overlay 不经过自带居中的 GridOverlay 容器，需自行 flex 居中） */
function EmptyTasksOverlay() {
  return (
    <Stack spacing={0.5} sx={{ height: '100%', alignItems: 'center', justifyContent: 'center' }}>
      <Typography variant="body2" color="text.secondary">暂无任务</Typography>
      <Typography variant="caption" color="text.secondary">点右上角「提交任务」创建第一个任务</Typography>
    </Stack>
  );
}
function NoMatchOverlay() {
  return (
    <Typography variant="body2" color="text.secondary"
      sx={{ height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
      没有匹配的任务，换个条件试试
    </Typography>
  );
}

export default function Tasks() {
  const toast = useToast();
  const confirm = useConfirm();
  const currentUser = getLoginUser();
  const isAdmin = currentUser.group === 'admin';
  const canManage = (row) => isAdmin || row.submitter === currentUser.username;
  const [tab, setTab] = useState(0); // 0 跟 / 1 一级 / 2 二级 / -1 全部
  const [rows, setRows] = useState(null);
  const [devices, setDevices] = useState([]);
  const [deviceErr, setDeviceErr] = useState('');
  const [bizs, setBizs] = useState([]);
  const [bizErr, setBizErr] = useState('');
  const [err, setErr] = useState('');
  const [q, setQ] = useState('');
  const [bizFilter, setBizFilter] = useState('');
  const [pageCursors, setPageCursors] = useState([0]);
  const [pageNext, setPageNext] = useState(0);
  const [pageMore, setPageMore] = useState(false);
  const [sourcesFor, setSourcesFor] = useState(null);
  const [sources, setSources] = useState([]);
  const [sourcesCursor, setSourcesCursor] = useState(0);
  const [sourcesMore, setSourcesMore] = useState(false);
  const [sourcesBusy, setSourcesBusy] = useState(false);
  const [sourcesError, setSourcesError] = useState('');
  const sourceGeneration = useRef(0);
  const [childOf, setChildOf] = useState(null); // {id, name} 正在下钻查看某任务的子任务
  const [lastAt, setLastAt] = useState(0);
  const [tick, setTick] = useState(0); // 操作成功后 +1 立即刷新，不等轮询

  // 提交任务弹窗
  const [open, setOpen] = useState(false);
  const [form, setForm] = useState({ name: '', bizCode: '', level: 0, parentId: 0, params: '', batch: false, runMode: 'once', intervalVal: 5, intervalUnit: 1, timeoutSec: 600 });
  const [parents, setParents] = useState([]);
  const [formErr, setFormErr] = useState('');
  const [saving, setSaving] = useState(false);

  // 编辑任务弹窗
  const [editFor, setEditFor] = useState(null); // 正在编辑的任务行
  const [editForm, setEditForm] = useState(null); // {name, params, runMode, intervalVal, intervalUnit, timeoutSec}
  const [editErr, setEditErr] = useState('');
  const [editSaving, setEditSaving] = useState(false);
  const [grantFor, setGrantFor] = useState(null);
  const [grantUsers, setGrantUsers] = useState('');
  const [grantErr, setGrantErr] = useState('');
  const [grantLoading, setGrantLoading] = useState(false);
  const [grantSaving, setGrantSaving] = useState(false);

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
      const request = bizFilter
        ? api('Task.QueryByBiz', { bizCode: bizFilter, level: tab, afterId: pageCursors.at(-1), limit: 100 })
        : api('Task.List', { ...(tab === -1 ? {} : { level: tab }), ...(childOf ? { parentId: childOf.id } : {}) });
      request.then((r) => { if (!stop) {
        setRows(bizFilter ? r.items.map((item) => ({ ...item, parentId: item.parentTaskId })) : r);
        setPageNext(bizFilter ? r.nextCursor : 0); setPageMore(bizFilter ? r.hasMore : false); setLastAt(Date.now());
      } })
        .catch((e) => !stop && setErr(e.message));
      api('Device.List')
        .then((r) => { if (!stop) { setDevices(r); setDeviceErr(''); } })
        .catch((e) => !stop && setDeviceErr(e.message));
    };
    load();
    const timer = setInterval(load, 5000);
    return () => { stop = true; clearInterval(timer); };
  }, [tab, tick, bizFilter, pageCursors, childOf]);

  const loadSources = async (row, cursor = 0) => {
    const generation = cursor === 0 ? ++sourceGeneration.current : sourceGeneration.current;
    if (cursor === 0) { setSourcesFor(row); setSources([]); setSourcesCursor(0); setSourcesMore(false); }
    setSourcesBusy(true); setSourcesError('');
    try {
      const result = await api('Task.Sources', { taskId: row.id, afterId: cursor, limit: 100 });
      if (generation !== sourceGeneration.current) return;
      setSources((old) => cursor ? [...old, ...result.items] : result.items);
      setSourcesCursor(result.nextCursor); setSourcesMore(result.hasMore);
    } catch (e) { if (generation === sourceGeneration.current) setSourcesError(e.message); }
    finally { if (generation === sourceGeneration.current) setSourcesBusy(false); }
  };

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
    setForm({ name: '', bizCode: bizs.find((b) => b.enabled)?.code || '', level: 0, parentId: 0, params: '', batch: false, runMode: 'once', intervalVal: 5, intervalUnit: 1, timeoutSec: 600 });
    setFormErr('');
    setOpen(true);
  };

  const submit = async () => {
    setFormErr('');
    const names = form.batch ? parseNames(form.name) : [form.name.trim()];
    if (!names.length) {
      setFormErr(form.batch ? '请先粘贴任务名称（每行一个）' : '请填写任务名称');
      return;
    }
    if (form.batch && names.length > 200) {
      setFormErr('一次最多批量创建 200 个任务');
      return;
    }
    const params = textToParams(form.params);
    if (params === null) {
      setFormErr(PARAMS_ERROR);
      return;
    }
    const intervalSeconds = form.runMode === 'interval' ? intervalToSeconds(form.intervalVal, form.intervalUnit) : 0;
    if (form.runMode === 'interval' && intervalSeconds < 10) {
      setFormErr('重复间隔不能小于 10 秒');
      return;
    }
    if (form.level > 0 && !form.parentId) {
      setFormErr(`${levelOf(form.level).label}必须选择上级任务`);
      return;
    }
    setSaving(true);
    try {
      const base = {
        bizCode: form.bizCode,
        level: form.level,
        parentId: form.level > 0 ? form.parentId : 0,
        params,
        intervalSeconds,
        timeoutSeconds: Math.max(10, Math.round(form.timeoutSec) || 600),
      };
      const fails = [];
      for (const name of names) {
        try {
          await api('Task.Submit', { ...base, name });
        } catch (e) {
          fails.push(`「${name}」${e.message}`);
        }
      }
      if (fails.length === 0) {
        setOpen(false);
        toast(`已创建 ${names.length} 个任务，等待调度分配设备`);
      } else {
        const failedNames = fails.map((f) => f.replace(/^「(.+?)」.*/, '$1'));
        if (!form.batch) {
          setFormErr(fails.join('\n'));
        } else if (fails.length === names.length) {
          setFormErr(`全部创建失败：\n${fails.join('\n')}`);
        } else {
          setForm({ ...form, name: failedNames.join('\n') });
          setFormErr(`${names.length - fails.length} 个创建成功，以下 ${fails.length} 个失败：\n${fails.join('\n')}\n名称框已只保留失败的名字，点「提交」可重试`);
        }
      }
      setTick((t) => t + 1);
    } finally {
      setSaving(false);
    }
  };

  const openEdit = (row) => {
    const itv = splitInterval(row.intervalSeconds);
    setEditFor(row);
    setEditForm({
      name: row.name,
      params: paramsToText(row.params),
      runMode: row.intervalSeconds > 0 ? 'interval' : 'once',
      intervalVal: itv.val,
      intervalUnit: itv.unitIdx,
      timeoutSec: row.timeoutSeconds,
    });
    setEditErr('');
  };

  const saveEdit = async () => {
    setEditErr('');
    if (!editForm.name.trim()) {
      setEditErr('任务名称不能为空');
      return;
    }
    const params = textToParams(editForm.params);
    if (params === null) {
      setEditErr(PARAMS_ERROR);
      return;
    }
    const intervalSeconds = editForm.runMode === 'interval' ? intervalToSeconds(editForm.intervalVal, editForm.intervalUnit) : 0;
    if (editForm.runMode === 'interval' && intervalSeconds < 10) {
      setEditErr('重复间隔不能小于 10 秒');
      return;
    }
    setEditSaving(true);
    try {
      const payload = {
        id: editFor.id,
        name: editForm.name.trim(),
        intervalSeconds,
        timeoutSeconds: Math.max(10, Math.round(editForm.timeoutSec) || 600),
      };
      if (params === '') payload.resetParams = 1; // 参数留空 = 恢复业务默认参数
      else payload.params = params;
      await api('Task.Update', payload);
      setEditFor(null);
      toast('任务已保存');
      setTick((t) => t + 1);
    } catch (e) {
      setEditErr(e.message);
    } finally {
      setEditSaving(false);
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

  const openGrant = async (row) => {
    setGrantFor(row);
    setGrantUsers('');
    setGrantErr('');
    setGrantLoading(true);
    try {
      const users = await api('Task.ExecutorList', { id: row.id });
      setGrantUsers(users.join(', '));
    } catch (e) {
      setGrantErr(e.message);
    } finally {
      setGrantLoading(false);
    }
  };

  const saveGrant = async () => {
    setGrantSaving(true);
    setGrantErr('');
    try {
      await api('Task.SetExecutors', { id: grantFor.id, usernames: grantUsers }, { post: true });
      setGrantFor(null);
      toast('执行器授权已保存');
      setTick((t) => t + 1);
    } catch (e) {
      setGrantErr(e.message);
    } finally {
      setGrantSaving(false);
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
    setBizFilter(''); setPageCursors([0]);
    setTab(row.level + 1);
    setChildOf({ id: row.id, name: row.name });
    setQ('');
  };
  const locateParent = (row) => {
    setBizFilter(''); setPageCursors([0]);
    setTab(-1);
    setChildOf(null);
    setQ(String(row.parentId));
  };

  const columns = [
    { field: 'id', headerName: 'ID', width: 70 },
    { field: 'name', headerName: '任务名称', width: 190 },
    { field: 'bizCode', headerName: '业务', width: 110 },
    { field: 'level', headerName: '级别', width: 92, renderCell: (p) => (
      <Tooltip title={levelOf(p.value).hint}><Chip label={levelOf(p.value).label} variant="outlined" color={levelOf(p.value).color} /></Tooltip>
    ) },
    { field: 'status', headerName: '状态', width: 110, renderCell: (p) => <StatusChip row={p.row} /> },
    { field: 'childCount', headerName: '子任务', width: 90, renderCell: (p) => (p.value > 0 ? (
      <Tooltip title={`查看 ${p.value} 个子任务`}>
        <Chip label={`${p.value} 子`} variant="outlined"
          disabled={!canManage(p.row)} onClick={() => drillChildren(p.row)} sx={{ cursor: 'pointer' }} />
      </Tooltip>
    ) : <Typography variant="body2" component="span">-</Typography>) },
    { field: 'parentId', headerName: '上级', width: 80, renderCell: (p) => (p.value > 0 ? (
      <Tooltip title="定位上级任务">
        <Typography variant="body2" component="span" onClick={canManage(p.row) ? () => locateParent(p.row) : undefined}
          sx={{ cursor: canManage(p.row) ? 'pointer' : 'default', color: canManage(p.row) ? 'primary.main' : 'text.secondary', '&:hover': { textDecoration: canManage(p.row) ? 'underline' : 'none' } }}>
          #{p.value}
        </Typography>
      </Tooltip>
    ) : <Typography variant="body2" component="span">-</Typography>) },
    ...(isAdmin ? [{ field: 'submitter', headerName: '提交人', width: 100 }] : []),
    { field: 'interval', headerName: '执行方式', width: 100, renderCell: (p) => <Typography variant="body2" component="span">{fmtInterval(p.row.intervalSeconds)}</Typography> },
    { field: 'deviceName', headerName: '执行设备', width: 130, renderCell: (p) => <Typography variant="body2" component="span">{p.value || '-'}</Typography> },
    { field: 'lastMessage', headerName: '上次结果', flex: 1, renderCell: (p) => (
      <Tooltip title={p.row.lastMessage || ''}><Typography variant="body2" noWrap component="span">{p.row.lastMessage || '-'}</Typography></Tooltip>
    ) },
    { field: 'runCount', headerName: '次数', width: 70 },
    { field: 'nextRunAt', headerName: '下次执行', width: 160, renderCell: (p) => <Typography variant="body2" component="span">{p.row.enabled && p.row.status !== 'running' ? fmtTime(p.value) : '-'}</Typography> },
    { field: 'op', headerName: '操作', width: isAdmin ? 270 : 230, sortable: false, renderCell: (p) => (
      <Stack direction="row">
        <Tooltip title="立即执行一次"><span>
          <IconButton size="small" disabled={p.row.status === 'running' || !canManage(p.row)}
            onClick={act('Task.Run', p.row.id, { success: '已加入执行队列' })}>
            <PlayArrowIcon fontSize="small" />
          </IconButton>
        </span></Tooltip>
        {p.row.enabled ? (
          <Tooltip title="暂停调度"><span><IconButton size="small" disabled={!canManage(p.row)} onClick={act('Task.Pause', p.row.id, { success: '已暂停调度' })}><PauseIcon fontSize="small" /></IconButton></span></Tooltip>
        ) : (
          <Tooltip title="恢复调度"><span><IconButton size="small" disabled={!canManage(p.row)} onClick={act('Task.Resume', p.row.id, { success: '已恢复调度' })}><PlayArrowIcon fontSize="small" /></IconButton></span></Tooltip>
        )}
        <Tooltip title="编辑任务（名称/参数/抓取方式）"><span><IconButton size="small" disabled={!canManage(p.row)} onClick={() => openEdit(p.row)}><EditIcon fontSize="small" /></IconButton></span></Tooltip>
        {isAdmin && <Tooltip title="授权执行器账号"><IconButton size="small" onClick={() => openGrant(p.row)}><AdminPanelSettingsIcon fontSize="small" /></IconButton></Tooltip>}
        <Tooltip title="运行日志"><span><IconButton size="small" disabled={!canManage(p.row)} onClick={() => openLog(p.row)}><ReceiptLongIcon fontSize="small" /></IconButton></span></Tooltip>
        <Tooltip title="资源与来源关联"><IconButton size="small" onClick={() => loadSources(p.row)}><LinkIcon fontSize="small" /></IconButton></Tooltip>
        <Tooltip title={p.row.childCount > 0 ? '有子任务，需先删除子任务' : '删除任务'}><span>
          <IconButton size="small" color="error" disabled={p.row.childCount > 0 || !canManage(p.row)}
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
        subtitle="最多三级，按页面规则派生；每一层都能上传数据，开启资源去重时重复内容只补来源标识"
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
              <Chip key={d.id} color={d.online ? 'success' : 'default'} variant={d.online ? 'filled' : 'outlined'}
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
        <Tabs value={tab} onChange={(_, v) => { setTab(v); setRows(null); setChildOf(null); setPageCursors([0]); }}>
          {LEVELS.map((l) => <Tab key={l.value} label={l.label} value={l.value} />)}
          <Tab label="全部" value={-1} />
        </Tabs>
        <TextField select label="按业务查询" value={bizFilter} sx={{ minWidth: 180 }} onChange={(e) => { setBizFilter(e.target.value); setRows(null); setPageCursors([0]); setChildOf(null); }}>
          <MenuItem value="">全部业务</MenuItem>
          {bizs.map((b) => <MenuItem key={b.code} value={b.code}>{b.name} · {b.code}</MenuItem>)}
        </TextField>
        <TextField
          placeholder="搜索：名称 / 业务 / ID" sx={{ width: 230 }} value={q}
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
          <Chip color="primary" variant="outlined"
            label={`正在查看 #${childOf.id} ${childOf.name} 的子任务`} sx={{ borderRadius: 1 }}
            onDelete={() => setChildOf(null)} />
        </Stack>
      )}
      <Card>
        <CardContent sx={{ height: 600, display: 'flex', flexDirection: 'column' }}>
          {!rows ? (
            <Box sx={{ flexGrow: 1, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
              <CircularProgress />
            </Box>
          ) : (
            <DataGrid
              rows={visible.map((t) => ({ ...t, interval: t.intervalSeconds, op: '' }))}
              columns={columns}
              slots={{ noRowsOverlay: filtering ? NoMatchOverlay : EmptyTasksOverlay }}
              sx={{ flex: 1, minWidth: 0 }}
            />
          )}
        </CardContent>
      </Card>

      {bizFilter && <Stack direction="row" spacing={1} alignItems="center" justifyContent="flex-end">
        <Typography variant="caption" color="text.secondary">第 {pageCursors.length} 页 · 每页最多100条，含有权限的来源关联任务</Typography>
        <Button disabled={pageCursors.length <= 1} onClick={() => { setRows(null); setPageCursors((v) => v.slice(0, -1)); }}>上一页</Button>
        <Button disabled={!pageMore} onClick={() => { setRows(null); setPageCursors((v) => [...v, pageNext]); }}>下一页</Button>
      </Stack>}

      <Dialog open={!!sourcesFor} onClose={() => { ++sourceGeneration.current; setSourcesFor(null); }} maxWidth="md" fullWidth>
        <DialogTitle>资源与来源关联 · #{sourcesFor?.id} {sourcesFor?.name}</DialogTitle>
        <DialogContent><Stack spacing={1.5}>
          <Typography variant="body2" color="text.secondary">展示已采标识与有权查看的来源，多个业务、关联词可共用同一资源。</Typography>
          {sourcesError && <Alert severity="error">{sourcesError}</Alert>}
          {!sources.length && !sourcesBusy && !sourcesError && <Alert severity="info">暂无资源关联。开启资源去重后上传，或创建详情任务时记录关联；不去重的直接上传不会创建永久资源标识。</Alert>}
          {sources.map((s) => <Box key={s.id} sx={{ p: 1.5, border: '1px solid', borderColor: 'divider', borderRadius: 1.5 }}>
            <Stack direction="row" spacing={1} alignItems="center" flexWrap="wrap"><Chip size="small" color={s.collected ? 'success' : 'default'} label={s.collected ? '已采集' : '未记录已采标识'} /><Typography variant="subtitle2">{s.resourceId || '资源'}</Typography><Chip size="small" variant="outlined" label={s.sourceBizCode} /></Stack>
            <Typography variant="body2" sx={{ mt: 1 }}>关联词：{s.sourceWord || '—'}</Typography>
            <Typography variant="caption" color="text.secondary">来源任务 #{s.sourceTaskId} · 跟任务 #{s.rootTaskId} · 上级 #{s.parentTaskId || '—'} · {levelOf(s.level).label}</Typography>
          </Box>)}
          {sourcesBusy && <CircularProgress size={24} />}
          {sourcesMore && <Button disabled={sourcesBusy} onClick={() => loadSources(sourcesFor, sourcesCursor)}>加载更多来源</Button>}
        </Stack></DialogContent>
        <DialogActions><Button onClick={() => { ++sourceGeneration.current; setSourcesFor(null); }}>关闭</Button></DialogActions>
      </Dialog>

      <Dialog open={open} onClose={() => setOpen(false)} maxWidth="sm">
        <DialogTitle>提交任务</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          {formErr && <Alert severity={formErr.includes('创建成功') ? 'warning' : 'error'} sx={{ whiteSpace: 'pre-line' }} onClose={() => setFormErr('')}>{formErr}</Alert>}
          {bizErr && <Alert severity="warning">业务目录加载失败：{bizErr}</Alert>}
          {!bizErr && enabledBizs.length === 0 && (
            <Alert severity="info">暂无可用业务：任务必须挂在一个业务下，请先联系管理员在管理后台「业务管理」中创建</Alert>
          )}
          <RadioGroup row value={form.batch ? 'batch' : 'single'}
            onChange={(e) => setForm({ ...form, batch: e.target.value === 'batch', name: '' })}>
            <FormControlLabel value="single" control={<Radio size="small" />} label="单个添加" />
            <FormControlLabel value="batch" control={<Radio size="small" />} label="批量添加" />
          </RadioGroup>
          {form.batch ? (
            <Box>
              <TextField label="任务名称列表" multiline minRows={4} value={form.name}
                placeholder={'关键词A\n关键词B\n关键词C'}
                onChange={(e) => setForm({ ...form, name: e.target.value })} />
              <Stack direction="row" sx={{ alignItems: 'center', justifyContent: 'space-between', mt: 0.5 }}>
                <Typography variant="caption" color="text.secondary">
                  {parseNames(form.name).length > 0
                    ? `将创建 ${parseNames(form.name).length} 个任务（自动去重）`
                    : '粘贴名称列表（换行 / 空格 / 逗号 / 分号均可分隔），这些任务共用下方配置'}
                </Typography>
                <Button size="small" startIcon={<ContentCutIcon />} sx={{ flexShrink: 0 }}
                  disabled={!form.name.trim()}
                  onClick={() => setForm({ ...form, name: parseNames(form.name).join('\n') })}>
                  一键分割
                </Button>
              </Stack>
            </Box>
          ) : (
            <TextField label="任务名称" value={form.name} slotProps={{ htmlInput: { maxLength: 100 } }}
              onChange={(e) => setForm({ ...form, name: e.target.value })} />
          )}
          <TextField select label="业务（执行器按业务接单）" value={form.bizCode}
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
            <TextField select label="上级任务（必选，级别须相邻）" value={form.parentId}
              onChange={(e) => setForm({ ...form, parentId: Number(e.target.value) })}>
              <MenuItem value={0} disabled>请选择{levelOf(form.level - 1).label}</MenuItem>
              {parents.map((p) => (
                <MenuItem key={p.id} value={p.id}>#{p.id} {p.name}（{statusText(p)}）</MenuItem>
              ))}
            </TextField>
          )}
          <TextField label="参数（留空用业务默认参数）" multiline minRows={2}
            value={form.params} placeholder={'url=https://example.com/\npages=3'}
            helperText={`${PARAMS_HINT}；也可以直接粘贴 JSON`}
            onChange={(e) => setForm({ ...form, params: e.target.value })} />
          <RadioGroup row value={form.runMode}
            onChange={(e) => setForm({ ...form, runMode: e.target.value })}>
            <FormControlLabel value="once" control={<Radio size="small" />} label="一次性" />
            <FormControlLabel value="interval" control={<Radio size="small" />} label="间隔重复" />
          </RadioGroup>
          {form.runMode === 'interval' && (
            <Stack direction="row" spacing={1} sx={{ alignItems: 'center' }}>
              <TextField label="间隔" type="number" sx={{ width: 110 }}
                value={form.intervalVal} slotProps={{ htmlInput: { min: 1 } }}
                onChange={(e) => setForm({ ...form, intervalVal: e.target.value })} />
              <TextField select sx={{ width: 90 }} label="单位" value={form.intervalUnit}
                onChange={(e) => setForm({ ...form, intervalUnit: Number(e.target.value) })}>
                {UNITS.map((u, i) => <MenuItem key={u.label} value={i}>{u.label}</MenuItem>)}
              </TextField>
              <Typography variant="body2" color="text.secondary">重复执行，最小间隔 10 秒</Typography>
            </Stack>
          )}
          <TextField label="单次超时（秒）" type="number" sx={{ width: 200 }}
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

      {editFor && editForm && (
        <Dialog open onClose={() => setEditFor(null)} maxWidth="sm">
          <DialogTitle>编辑任务：#{editFor.id}</DialogTitle>
          <DialogContent sx={{ display: 'grid', gap: 2 }}>
            {editErr && <Alert severity="error" sx={{ whiteSpace: 'pre-line' }} onClose={() => setEditErr('')}>{editErr}</Alert>}
            <TextField label="任务名称" value={editForm.name} slotProps={{ htmlInput: { maxLength: 100 } }}
              onChange={(e) => setEditForm({ ...editForm, name: e.target.value })} />
            <Typography variant="body2" color="text.secondary">
              业务 {editFor.bizCode} · {levelOf(editFor.level).label}{editFor.level > 0 ? ` · 上级 #${editFor.parentId}` : ''}（业务与级别不可改）
            </Typography>
            <TextField label="参数（留空恢复为业务默认参数）" multiline minRows={2}
              value={editForm.params} placeholder={'url=https://example.com/\npages=3'}
              helperText={`${PARAMS_HINT}；也可以直接粘贴 JSON`}
              onChange={(e) => setEditForm({ ...editForm, params: e.target.value })} />
            <RadioGroup row value={editForm.runMode}
              onChange={(e) => setEditForm({ ...editForm, runMode: e.target.value })}>
              <FormControlLabel value="once" control={<Radio size="small" />} label="一次性" />
              <FormControlLabel value="interval" control={<Radio size="small" />} label="间隔重复" />
            </RadioGroup>
            {editForm.runMode === 'interval' && (
              <Stack direction="row" spacing={1} sx={{ alignItems: 'center' }}>
                <TextField label="间隔" type="number" sx={{ width: 110 }}
                  value={editForm.intervalVal} slotProps={{ htmlInput: { min: 1 } }}
                  onChange={(e) => setEditForm({ ...editForm, intervalVal: e.target.value })} />
                <TextField select sx={{ width: 90 }} label="单位" value={editForm.intervalUnit}
                  onChange={(e) => setEditForm({ ...editForm, intervalUnit: Number(e.target.value) })}>
                  {UNITS.map((u, i) => <MenuItem key={u.label} value={i}>{u.label}</MenuItem>)}
                </TextField>
                <Typography variant="body2" color="text.secondary">重复执行，最小间隔 10 秒</Typography>
              </Stack>
            )}
            <Typography variant="caption" color="text.secondary">
              保存后立即生效；正在执行中的任务本轮照旧跑完，下一轮起按新配置执行
            </Typography>
            <TextField label="单次超时（秒）" type="number" sx={{ width: 200 }}
              value={editForm.timeoutSec} slotProps={{ htmlInput: { min: 10, max: 86400 } }}
              onChange={(e) => setEditForm({ ...editForm, timeoutSec: e.target.value })}
              helperText="超时未回报的任务会被判失败" />
          </DialogContent>
          <DialogActions>
            <Button onClick={() => setEditFor(null)}>取消</Button>
            <Button variant="contained" onClick={saveEdit}
              disabled={!editForm.name.trim() || editSaving}>
              {editSaving ? '保存中...' : '保存'}
            </Button>
          </DialogActions>
        </Dialog>
      )}

      <Dialog open={!!grantFor} onClose={() => setGrantFor(null)} maxWidth="sm" fullWidth>
        <DialogTitle>执行器授权：#{grantFor?.id} {grantFor?.name}</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          <Typography variant="body2" color="text.secondary">
            输入执行器登录账号，用逗号分隔。授权覆盖此任务及其下级任务；任务提交人和 admin 无需授权。留空可撤销此任务的直接授权。
          </Typography>
          {grantErr && <Alert severity="error">{grantErr}</Alert>}
          <TextField label="执行器账号" value={grantUsers} disabled={grantLoading}
            placeholder="worker1, worker2" onChange={(e) => setGrantUsers(e.target.value)} />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setGrantFor(null)}>取消</Button>
          <Button variant="contained" disabled={grantLoading || grantSaving} onClick={saveGrant}>保存授权</Button>
        </DialogActions>
      </Dialog>

      <Dialog open={!!logFor} onClose={() => setLogFor(null)} maxWidth="md">
        <DialogTitle>运行日志：#{logFor?.id} {logFor?.name}</DialogTitle>
        <DialogContent>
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
              sx={{ maxHeight: 420, overflow: 'auto', bgcolor: 'grey.50', borderRadius: 1, p: 1.5, fontFamily: 'Consolas, monospace', fontSize: 13, lineHeight: 1.7 }}>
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
