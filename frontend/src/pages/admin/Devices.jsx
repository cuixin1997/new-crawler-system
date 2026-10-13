import { useEffect, useState } from 'react';
import {
  Alert, Button, Card, CardContent, Chip, CircularProgress, Stack, Typography,
} from '@mui/material';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import { gridLocaleText, centerCols } from '../../gridLocale.js';
import PageHeader from '../../PageHeader.jsx';

/** 设备管理：爬虫执行器自动注册（WS 长连接），这里做启停与清理 */
export default function Devices() {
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
    if (!enabled && !window.confirm(`确定停用设备「${row.name}」？其连接将立即断开，无法再接单`)) return;
    try {
      await api('Device.SetEnabled', { id: row.id, enabled: enabled ? 1 : 0 });
    } catch (e) {
      setErr(e.message);
    }
  };

  const del = (row) => async () => {
    if (!window.confirm(`确定删除设备记录「${row.name}」？（仅限已离线设备）`)) return;
    try {
      await api('Device.Del', { id: row.id });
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
    { field: 'taskFail', headerName: '失败', width: 70 },
    { field: 'lastOnlineAt', headerName: '最近在线', width: 160, valueFormatter: (v) => (v ? new Date(v * 1000).toLocaleString() : '-') },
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
