import { useEffect, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, IconButton, MenuItem, Stack, TextField, Tooltip, Typography,
} from '@mui/material';
import AddLinkIcon from '@mui/icons-material/AddLink';
import PauseIcon from '@mui/icons-material/Pause';
import PlayArrowIcon from '@mui/icons-material/PlayArrow';
import DeleteIcon from '@mui/icons-material/Delete';
import ScreenshotMonitorIcon from '@mui/icons-material/ScreenshotMonitor';
import { QRCodeSVG } from 'qrcode.react';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';
import DeviceDebugDialog from './DeviceDebugDialog.jsx';

/** 相对时间：几秒/分钟/小时/天前 */
function ago(ts) {
  if (!ts) return '';
  const s = Math.max(0, Math.floor(Date.now() / 1000 - ts));
  if (s < 60) return `${s} 秒前`;
  if (s < 3600) return `${Math.floor(s / 60)} 分钟前`;
  if (s < 86400) return `${Math.floor(s / 3600)} 小时前`;
  return `${Math.floor(s / 86400)} 天前`;
}

const emptyOnboardForm = { username: '', password: '', group: '', name: '' };

/** 设备管理：爬虫执行器自动注册（WS 长连接），这里做启停与清理 */
export default function Devices() {
  const toast = useToast();
  const confirm = useConfirm();
  const [rows, setRows] = useState(null);
  const [err, setErr] = useState('');
  const [debugDevice, setDebugDevice] = useState(null);
  // —— 接入新设备弹窗 ——
  const [obOpen, setObOpen] = useState(false);
  const [obStep, setObStep] = useState('form'); // form 填表 | guide 接入指引
  const [obForm, setObForm] = useState(emptyOnboardForm);
  const [groups, setGroups] = useState([]);
  const [wsPort, setWsPort] = useState(8081);
  const [obErr, setObErr] = useState('');
  const [obLoading, setObLoading] = useState(false);
  const [obResult, setObResult] = useState(null);
  const [obHost, setObHost] = useState(''); // 二维码里的设备访问地址（须为局域网可达地址）

  useEffect(() => {
    let stop = false;
    const load = () => api('Device.List').then((r) => !stop && setRows(r)).catch((e) => !stop && setErr(e.message));
    load();
    const timer = setInterval(load, 5000);
    return () => { stop = true; clearInterval(timer); };
  }, []);

  const setEnabled = (row, enabled) => async () => {
    if (!enabled && !(await confirm({
      title: '停用设备',
      content: `确定停用设备「${row.name}」？\n其连接将立即断开，无法再接单，直到重新启用。`,
      danger: true,
      confirmText: '停用',
    }))) return;
    try {
      await api('Device.SetEnabled', { id: row.id, enabled: enabled ? 1 : 0 });
      toast(enabled ? `设备「${row.name}」已启用` : `设备「${row.name}」已停用，连接已断开`);
    } catch (e) {
      setErr(e.message);
    }
  };

  const del = (row) => async () => {
    if (!(await confirm({
      title: '删除设备',
      content: `确定删除设备记录「${row.name}」？\n仅限已离线设备；重新接入会自动重新注册。`,
      danger: true,
      confirmText: '删除',
    }))) return;
    try {
      await api('Device.Del', { id: row.id });
      toast(`设备记录「${row.name}」已删除`);
    } catch (e) {
      setErr(e.message);
    }
  };

  // —— 接入新设备：一步建专用账号，一步给出现成可拷的接入指引 ——
  const openOnboard = () => {
    setObForm(emptyOnboardForm);
    setObErr('');
    setObResult(null);
    setObStep('form');
    setObOpen(true);
    // 二维码地址先给当前访问地址兜底，再让 /wsproto 纠正成服务端局域网 IP（手机扫码 localhost 无效）
    setObHost(`http://${location.hostname}:8080`);
    api('Admin.GroupList').then((gs) => {
      setGroups(gs);
      // 默认避开 admin 超管组：设备账号给普通组更安全（只剩 admin 组时才用它）
      const first = gs.find((g) => g.name !== 'admin') || gs[0];
      setObForm((f) => (f.group || !first ? f : { ...f, group: first.name }));
    }).catch(() => {});
    const BASE = import.meta.env.DEV ? 'http://localhost:8080' : '';
    fetch(`${BASE}/wsproto`).then((r) => r.json()).then((j) => {
      if (j.ret === 200 && j.data?.engine?.wsPort) setWsPort(j.data.engine.wsPort);
      const ip = j.data?.lanIp;
      if (j.ret === 200 && ip) setObHost(`http://${ip}:${import.meta.env.DEV ? 8080 : location.port || 80}`);
    }).catch(() => {});
  };

  const closeOnboard = () => {
    if (obLoading) return;
    setObOpen(false);
    setObForm(emptyOnboardForm);
    setObResult(null);
  };

  const passwordLength = obForm.password.length;
  const canOnboard = /^[A-Za-z0-9_\-\u4e00-\u9fa5]{2,32}$/.test(obForm.username.trim())
    && passwordLength >= 6 && passwordLength <= 64 && !!obForm.group;

  const onboard = async () => {
    if (!canOnboard || obLoading) return;
    setObLoading(true);
    setObErr('');
    try {
      const username = obForm.username.trim();
      const password = obForm.password;
      await api('Admin.UserAdd', { username, password, group: obForm.group });
      // 顺手登录拿真实 token，hello 报文填好即用（执行器重新登录会自动顶掉这个会话，无副作用）
      let token = '';
      try {
        const d = await api('Auth.Login', { username, password }, { token: '' });
        token = d.token || '';
      } catch { /* 拿不到就在指引里给 curl 自取 */ }
      setObResult({ username, password, token, name: obForm.name.trim() || username });
      setObForm(emptyOnboardForm);
      setObStep('guide');
    } catch (e) {
      setObErr(e.message);
    } finally {
      setObLoading(false);
    }
  };

  const copyText = async (text, label) => {
    try {
      await navigator.clipboard.writeText(text);
      toast(`${label}已复制`);
    } catch {
      toast('复制失败，请手动选择复制');
    }
  };

  // 二维码内容：完整接入配置 JSON（执行器扫码保存后自行 Auth.Login，不依赖一次性 token）
  let obApiHost = obHost;
  try { obApiHost = new URL(obHost).hostname; } catch { /* 地址没写全时兜底取主机段 */ }
  const helloMessage = obResult && JSON.stringify({
    action: 'hello', token: obResult.token || '<第1步返回的data.token>', name: obResult.name,
  }, null, 2);
  const obPayload = obResult
    ? JSON.stringify({
        v: 1, api: obHost, ws: `ws://${obApiHost}:${wsPort}`,
        username: obResult.username, password: obResult.password,
        name: obResult.name,
      })
    : '';

  const columns = [
    { field: 'id', headerName: 'ID', width: 70 },
    { field: 'name', headerName: '设备名', width: 170 },
    { field: 'username', headerName: '接入账号', width: 120 },
    { field: 'boundBusinesses', headerName: '已绑定业务', minWidth: 200, flex: 1,
      valueGetter: (businesses) => businesses?.map((b) => `${b.name}（${b.code}）${b.enabled ? '' : ' · 已停用'}`).join('\n') || '未绑定',
      renderCell: (p) => (
        <Typography variant="body2" component="span" sx={{ py: 1, whiteSpace: 'pre-line', overflowWrap: 'anywhere' }}>{p.value}</Typography>
      ) },
    { field: 'online', headerName: '在线', width: 90, renderCell: (p) => (
      <Chip label={p.value ? '在线' : '离线'} color={p.value ? 'success' : 'default'} variant={p.value ? 'filled' : 'outlined'} />
    ) },
    { field: 'enabled', headerName: '状态', width: 90, renderCell: (p) => (
      <Chip label={p.value ? '启用' : '停用'} color={p.value ? 'primary' : 'default'} variant="outlined" />
    ) },
    { field: 'ip', headerName: 'IP', width: 120 },
    { field: 'runningNow', headerName: '执行中', width: 80 },
    { field: 'taskOk', headerName: '成功', width: 70 },
    { field: 'taskFail', headerName: '失败', width: 70, renderCell: (p) => (
      <Typography variant="body2" component="span" sx={{ color: p.value > 0 ? 'error.main' : 'text.primary', fontWeight: p.value > 0 ? 700 : 400 }}>
        {p.value}
      </Typography>
    ) },
    { field: 'lastOnlineAt', headerName: '最近在线', width: 250, renderCell: (p) => (
      <Tooltip title={p.value ? new Date(p.value * 1000).toLocaleString() : ''}>
        <Typography variant="body2" component="span">{p.value ? `${new Date(p.value * 1000).toLocaleString()}（${ago(p.value)}）` : '-'}</Typography>
      </Tooltip>
    ) },
    { field: 'op', headerName: '操作', width: 155, sortable: false, renderCell: (p) => (
      <Stack direction="row" spacing={0.5}>
        <Tooltip title="查看页面与设备调试"><span>
          <IconButton size="small" color="primary" disabled={!p.row.enabled}
            aria-label={`查看设备 ${p.row.name} 页面`} onClick={() => setDebugDevice(p.row)}>
            <ScreenshotMonitorIcon fontSize="small" />
          </IconButton>
        </span></Tooltip>
        <Tooltip title={p.row.enabled ? '停用设备（连接将立即断开）' : '启用设备'}>
          <IconButton size="small" color={p.row.enabled ? 'warning' : 'primary'}
            onClick={setEnabled(p.row, !p.row.enabled)}>
            {p.row.enabled ? <PauseIcon fontSize="small" /> : <PlayArrowIcon fontSize="small" />}
          </IconButton>
        </Tooltip>
        <Tooltip title="删除设备记录（仅限离线设备）"><span>
          <IconButton size="small" color="error" disabled={p.row.online} onClick={del(p.row)}>
            <DeleteIcon fontSize="small" />
          </IconButton>
        </span></Tooltip>
      </Stack>
    ) },
  ];

  return (
    <Stack spacing={2}>
      {debugDevice && <DeviceDebugDialog device={debugDevice} onClose={() => setDebugDevice(null)} />}
      <PageHeader
        title="设备管理"
        subtitle="设备首次接入后，在「业务管理 → 绑定设备」分配业务。"
        action={
          <Button variant="contained" startIcon={<AddLinkIcon />} onClick={openOnboard}>
            接入新设备
          </Button>
        }
      />
      {err && <Alert severity="error" onClose={() => setErr('')}>{err}</Alert>}
      {rows && (
        <Typography variant="caption" color="text.disabled">
          共 {rows.length} 台设备 · 每 5 秒自动刷新 · 更新于 {new Date().toLocaleTimeString()}
        </Typography>
      )}
      <Card>
        <CardContent sx={{ height: 560, display: 'flex', flexDirection: 'column' }}>
          {!rows ? (
            <Box sx={{ flexGrow: 1, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
              <CircularProgress />
            </Box>
          ) : (
            <DataGrid
              rows={rows.map((d) => ({ ...d, op: '' }))}
              columns={columns}
              getRowHeight={() => 'auto'}
              sx={{ flex: 1, minWidth: 0, '& .MuiDataGrid-cell': { minHeight: 52 } }}
            />
          )}
        </CardContent>
      </Card>

      <Dialog open={obOpen} onClose={closeOnboard} maxWidth="sm">
        {obStep === 'form' ? (
          <>
            <DialogTitle>接入新设备</DialogTitle>
            <DialogContent sx={{ display: 'grid', gap: 2 }}>
              {obErr && <Alert severity="error">{obErr}</Alert>}
              <TextField label="设备账号（给执行器专用，至少 2 位）" disabled={obLoading}
                value={obForm.username} onChange={(e) => setObForm({ ...obForm, username: e.target.value })}
                helperText="平台单点在线：执行器账号不要与人工登录共用，否则互相踢下线" />
              <TextField label="设备密码" required type="password" autoComplete="new-password" disabled={obLoading}
                value={obForm.password} onChange={(e) => setObForm({ ...obForm, password: e.target.value })}
                error={passwordLength > 64} helperText="6–64 位，执行器将使用这个密码登录" />
              <TextField select label="权限组" value={obForm.group} disabled={obLoading}
                onChange={(e) => setObForm({ ...obForm, group: e.target.value })}>
                {groups.map((g) => (
                  <MenuItem key={g.name} value={g.name}>{g.name}{g.desc ? `（${g.desc}）` : ''}</MenuItem>
                ))}
              </TextField>
              <TextField label="设备名（执行器 hello 里的 name，可留空默认同账号）" disabled={obLoading}
                value={obForm.name} onChange={(e) => setObForm({ ...obForm, name: e.target.value })}
                helperText="全局唯一：同名设备接入会顶替旧连接" />
            </DialogContent>
            <DialogActions>
              <Button disabled={obLoading} onClick={closeOnboard}>取消</Button>
              <Button variant="contained" onClick={onboard} disabled={!canOnboard || obLoading}>
                {obLoading ? '创建中...' : '创建并生成接入指引'}
              </Button>
            </DialogActions>
          </>
        ) : (
          <>
            <DialogTitle>接入指引：{obResult?.username}</DialogTitle>
            <DialogContent sx={{ display: 'grid', gap: 2 }}>
              <Alert severity="success">账号已创建。设备首次连接后会出现在列表里，再到「业务管理 → 绑定设备」分配业务。</Alert>
              <Box>
                <Stack direction="row" spacing={1} alignItems="center" sx={{ mb: 0.5 }}>
                  <Typography variant="subtitle2">{obResult?.token ? '第 1 步 · 已获取登录 token' : '第 1 步 · 用设置的设备密码登录，获取 token'}</Typography>
                </Stack>
                <Box sx={{ bgcolor: 'grey.50', border: '1px solid', borderColor: 'divider', borderRadius: 1, p: 1.25, fontFamily: 'Consolas,monospace', fontSize: 13, wordBreak: 'break-all' }}>
                  {`curl "${obHost}/?s=Auth.Login" --data "${new URLSearchParams({ username: obResult?.username || '', password: obResult?.password || '' }).toString()}"`}
                </Box>
                <Stack direction="row" spacing={1} alignItems="center" sx={{ mt: 0.5, flexWrap: 'wrap' }}>
                  <Typography variant="body2">密码：<code>{obResult?.password}</code></Typography>
                  <Button size="small" variant="outlined" onClick={() => copyText(obResult?.password || '', '密码')}>复制密码</Button>
                  <Typography variant="caption" color="text.disabled">仅此处明文显示，可在用户管理重置</Typography>
                </Stack>
              </Box>
              <Box>
                <Stack direction="row" spacing={1} alignItems="center" justifyContent="space-between" sx={{ mb: 0.5 }}>
                  <Typography variant="subtitle2">第 2 步 · 连接 ws://{obApiHost}:{wsPort} 发 hello（{obResult?.token ? 'token 已填好' : '填入第 1 步返回的 token'}）</Typography>
                  <Button size="small" variant="outlined"
                    onClick={() => copyText(helloMessage, 'hello 报文')}>复制报文</Button>
                </Stack>
                <Box sx={{ bgcolor: 'terminal.bg', color: 'terminal.text', borderRadius: 1, p: 1.25, fontFamily: 'Consolas,monospace', fontSize: 13, whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
                  {helloMessage}
                </Box>
              </Box>
              <Typography variant="caption" color="text.disabled">
                token 有效期 7 天、服务重启后失效：执行器收到 bye（token 无效）时重新 Auth.Login 再连即可。
                完整协议见 /docs「执行器 WS 协议」。
              </Typography>
              <Box>
                <Typography variant="subtitle2" sx={{ mb: 0.5 }}>接入配置二维码</Typography>
                <TextField label="设备访问地址（二维码内容，手机须能访问）" fullWidth value={obHost}
                  onChange={(e) => setObHost(e.target.value)} sx={{ mb: 1 }}
                  helperText={`默认已填服务端局域网地址，ws 端口 ${wsPort}；换了网络环境请改成对应 IP`} />
                <Stack direction="row" spacing={2} alignItems="flex-start">
                  <Box sx={{ p: 1, bgcolor: 'background.paper', border: '1px solid', borderColor: 'divider', borderRadius: 1, lineHeight: 0 }}>
                    <QRCodeSVG value={obPayload} size={148} level="M" />
                  </Box>
                  <Box sx={{ flex: 1, minWidth: 0 }}>
                    <Box sx={{ bgcolor: 'grey.50', border: '1px solid', borderColor: 'divider', borderRadius: 1, p: 1,
                      fontFamily: 'Consolas,monospace', fontSize: 12, whiteSpace: 'pre-wrap', wordBreak: 'break-all',
                      maxHeight: 120, overflow: 'auto', mb: 0.5 }}>
                      {obPayload}
                    </Box>
                    <Button size="small" variant="outlined" onClick={() => copyText(obPayload, '配置 JSON')}>复制配置</Button>
                  </Box>
                </Stack>
                <Typography variant="caption" color="text.disabled" sx={{ display: 'block', mt: 0.5 }}>
                  二维码包含设备账号和密码，请妥善保管。安卓执行器可在「连接平台」中填写服务器地址、账号、密码和设备名。
                </Typography>
              </Box>
            </DialogContent>
            <DialogActions>
              <Button variant="contained" onClick={closeOnboard}>完成</Button>
            </DialogActions>
          </>
        )}
      </Dialog>
    </Stack>
  );
}
