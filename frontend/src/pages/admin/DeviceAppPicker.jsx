import { useEffect, useState } from 'react';
import {
  Alert, Box, Button, CircularProgress, Dialog, DialogActions, DialogContent, DialogTitle,
  List, ListItemButton, ListItemText, MenuItem, Stack, TextField, Typography,
} from '@mui/material';
import AppsIcon from '@mui/icons-material/Apps';
import RefreshIcon from '@mui/icons-material/Refresh';
import { api } from '../../api.js';

/** Select package metadata from a registered phone without saving the business until the user clicks Save. */
export default function DeviceAppPicker({ value, onChange, preferredDeviceIds = [] }) {
  const [open, setOpen] = useState(false);
  const [devices, setDevices] = useState(null);
  const [deviceId, setDeviceId] = useState('');
  const [catalog, setCatalog] = useState(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const [search, setSearch] = useState('');
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    if (!open) return;
    let cancelled = false;
    setDevices(null);
    setDeviceId('');
    setCatalog(null);
    setError('');
    setSearch('');
    api('Device.List').then((rows) => {
      if (cancelled) return;
      setDevices(rows);
      const first = rows.find((d) => preferredDeviceIds.includes(d.id) && d.online && d.enabled)
        || rows.find((d) => preferredDeviceIds.includes(d.id))
        || rows.find((d) => d.online && d.enabled) || rows[0];
      setDeviceId(first?.id ?? '');
    }).catch((e) => { if (!cancelled) setError(e.message); });
    return () => { cancelled = true; };
    // Each opening picks a fresh device snapshot; editing parent fields must not reset an open picker.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);

  useEffect(() => {
    if (!open || deviceId === '') return;
    let cancelled = false;
    setLoading(true);
    setCatalog(null);
    setError('');
    api('Device.Apps', { deviceId }).then((data) => { if (!cancelled) setCatalog(data); })
      .catch((e) => { if (!cancelled) setError(e.message); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [open, deviceId, revision]);

  const apps = (catalog?.apps || []).filter((app) => `${app.label} ${app.packageName}`.toLowerCase().includes(search.toLowerCase()));
  return <>
    <TextField label="目标 APP 包名" value={value} placeholder="com.example.app"
      helperText="选择手机应用自动填入包名，也可手动填写；同一 APP 共用限流和交换机" onChange={(e) => onChange(e.target.value)} />
    <Button variant="outlined" startIcon={<AppsIcon />} onClick={() => setOpen(true)}>从手机选择 APP</Button>
    <Dialog open={open} onClose={() => setOpen(false)} maxWidth="sm" fullWidth>
      <DialogTitle>从手机选择 APP</DialogTitle>
      <DialogContent sx={{ display: 'grid', gridTemplateColumns: 'minmax(0, 1fr)', minWidth: 0, gap: 2 }}>
        {error && <Alert severity="error">{error}</Alert>}
        {!devices && !error && <CircularProgress size={28} sx={{ justifySelf: 'center', my: 2 }} />}
        {devices?.length === 0 && <Alert severity="info">暂无设备，请先让手机执行器连接平台。</Alert>}
        {!!devices?.length && <>
          <Stack direction="row" spacing={1} sx={{ alignItems: 'center', minWidth: 0 }}>
            <TextField select label="来源设备" value={deviceId} sx={{ flex: 1, minWidth: 0 }} onChange={(e) => { setDeviceId(e.target.value); setSearch(''); }}>
              {devices.map((d) => <MenuItem key={d.id} value={d.id}>{d.name} · {preferredDeviceIds.includes(d.id) ? '已绑定 · ' : ''}{!d.enabled ? '停用' : d.online ? '在线' : '离线'}</MenuItem>)}
            </TextField>
            <Button startIcon={<RefreshIcon />} disabled={loading || deviceId === ''} sx={{ flexShrink: 0 }} onClick={() => setRevision((v) => v + 1)}>刷新</Button>
          </Stack>
          {loading && <CircularProgress size={28} sx={{ justifySelf: 'center', my: 2 }} />}
          {catalog && <>
            {!catalog.updatedAt ? <Alert severity="info">该设备尚未同步应用列表。请启动新版手机执行器联网，列表会自动同步。</Alert> : <>
              <Alert severity={!catalog.online || !catalog.enabled ? 'warning' : 'info'}>
                {!catalog.enabled ? '设备已停用，以下为历史列表。' : !catalog.online ? '设备离线，以下为最近同步列表。' : '手机约每60秒同步一次可启动应用；刷新读取最近同步结果。'}
                <Box>同步于 {new Date(catalog.updatedAt * 1000).toLocaleString()} · 共 {catalog.apps.length} 个应用</Box>
              </Alert>
              <TextField label="搜索应用名称或包名" size="small" value={search} onChange={(e) => setSearch(e.target.value)} />
              <List sx={{ maxHeight: 320, overflow: 'auto', border: '1px solid', borderColor: 'divider', borderRadius: 1 }}>
                {apps.map((app) => <ListItemButton key={app.packageName} selected={app.packageName === value}
                  onClick={() => { onChange(app.packageName); setOpen(false); }}>
                  <ListItemText primary={app.label} secondary={app.packageName} sx={{ minWidth: 0, overflowWrap: 'anywhere' }} />
                </ListItemButton>)}
                {!apps.length && <Typography color="text.secondary" sx={{ p: 2 }}>{catalog.apps.length ? '没有匹配的应用' : '手机未发现可启动应用，可手动填写包名。'}</Typography>}
              </List>
            </>}
          </>}
        </>}
      </DialogContent>
      <DialogActions><Button onClick={() => setOpen(false)}>关闭</Button></DialogActions>
    </Dialog>
  </>;
}
