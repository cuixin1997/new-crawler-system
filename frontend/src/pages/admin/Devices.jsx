import { useEffect, useState } from 'react';
import {
  Alert, Button, Card, CardContent, Chip, CircularProgress, Stack, Tooltip, Typography,
} from '@mui/material';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import { gridLocaleText, centerCols } from '../../gridLocale.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';

/** 相对时间：几秒/分钟/小时/天前 */
function ago(ts) {
  if (!ts) return '';
  const s = Math.max(0, Math.floor(Date.now() / 1000 - ts));
  if (s < 60) return `${s} 秒前`;
  if (s < 3600) return `${Math.floor(s / 60)} 分钟前`;
  if (s < 86400) return `${Math.floor(s / 3600)} 小时前`;
  return `${Math.floor(s / 86400)} 天前`;
}

/** 设备管理：爬虫执行器自动注册（WS 长连接），这里做启停与清理 */
export default function Devices() {
  const toast = useToast();
  const confirm = useConfirm();
  const [rows, setRows] = useState(null);
  const [err, setErr] = useState('');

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

  const columns = [
    { field: 'id', headerName: 'ID', width: 70 },
    { field: 'name', headerName: '设备名', width: 170 },
    { field: 'username', headerName: '接入账号', width: 120 },
    { field: 'types', headerName: '支持业务', flex: 1, renderCell: (p) => (
      <Typography variant="body2" component="span">{p.value.length ? p.value.join(' / ') : '任意业务'}</Typography>
    ) },
    { field: 'online', headerName: '在线', width: 90, renderCell: (p) => (
      <Chip label={p.value ? '在线' : '离线'} size="small" color={p.value ? 'success' : 'default'} variant={p.value ? 'filled' : 'outlined'} />
    ) },
    { field: 'enabled', headerName: '状态', width: 90, renderCell: (p) => (
      <Chip label={p.value ? '启用' : '停用'} size="small" color={p.value ? 'primary' : 'default'} variant="outlined" />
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
    { field: 'op', headerName: '操作', width: 170, sortable: false, renderCell: (p) => (
      <Stack direction="row" spacing={1} sx={{ justifyContent: 'center' }}>
        <Button size="small" variant="outlined"
          color={p.row.enabled ? 'warning' : 'primary'} onClick={setEnabled(p.row, !p.row.enabled)}>
          {p.row.enabled ? '停用' : '启用'}
        </Button>
        <Button size="small" color="error" variant="outlined" disabled={p.row.online} onClick={del(p.row)}>
          删除
        </Button>
      </Stack>
    ) },
  ];

  return (
    <Stack spacing={2}>
      <PageHeader
        title="设备管理"
        subtitle="执行器连上 ws://主机:8081 并通过 hello 认证后自动注册、心跳保活；停用立即断开，删除仅限离线设备"
      />
      {err && <Alert severity="error" onClose={() => setErr('')}>{err}</Alert>}
      {rows && (
        <Typography variant="caption" color="text.disabled">
          共 {rows.length} 台设备 · 每 5 秒自动刷新 · 更新于 {new Date().toLocaleTimeString()}
        </Typography>
      )}
      <Card>
        <CardContent sx={{ height: 560 }}>
          {!rows ? (
            <CircularProgress />
          ) : (
            <DataGrid
              rows={rows.map((d) => ({ ...d, op: '' }))}
              columns={centerCols(columns)}
              pageSizeOptions={[10, 25, 50]}
              initialState={{ pagination: { paginationModel: { page: 0, pageSize: 25 } } }}
              localeText={gridLocaleText}
              disableRowSelectionOnClick
              sx={{ border: 'none', height: 480 }}
            />
          )}
        </CardContent>
      </Card>
    </Stack>
  );
}
