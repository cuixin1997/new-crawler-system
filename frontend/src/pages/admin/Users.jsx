import { useEffect, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, MenuItem, Stack, TextField, Typography,
} from '@mui/material';
import PersonAddIcon from '@mui/icons-material/PersonAdd';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import { gridLocaleText, centerCols } from '../../gridLocale.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';

export default function Users() {
  const toast = useToast();
  const confirm = useConfirm();
  const [rows, setRows] = useState(null);
  const [devices, setDevices] = useState([]); // 设备列表：按 username 关联出「设备账号」
  const [groups, setGroups] = useState([]);
  const [err, setErr] = useState('');
  const [ok, setOk] = useState('');
  const [addOpen, setAddOpen] = useState(false);
  const [form, setForm] = useState({ username: '', password: '', group: '' });
  const [addErr, setAddErr] = useState('');
  const [addLoading, setAddLoading] = useState(false);
  const [pwdFor, setPwdFor] = useState(null); // 重置密码对象
  const [newPwd, setNewPwd] = useState('');
  const [pwdErr, setPwdErr] = useState('');
  const [pwdLoading, setPwdLoading] = useState(false);

  const reload = () => {
    api('Admin.UserList').then(setRows).catch((e) => setErr(e.message));
    api('Admin.GroupList').then(setGroups).catch(() => {});
    api('Device.List').then(setDevices).catch(() => {});
  };
  // 显式包一层，防 reload 被改成返回 Promise 时被 React 当清理函数调用
  useEffect(() => { reload(); }, []);

  const openAdd = () => {
    // 权限组默认选第一个组，保证「显示的值 = 提交的值」
    setForm({ username: '', password: '', group: groups[0]?.name || '' });
    setAddErr('');
    setAddOpen(true);
  };

  const addUser = async () => {
    setAddLoading(true);
    setAddErr('');
    try {
      await api('Admin.UserAdd', { ...form, username: form.username.trim() });
      setAddOpen(false);
      toast(`用户「${form.username.trim()}」已创建`);
      reload();
    } catch (e) {
      setAddErr(e.message); // 显示在弹窗内（页面级 Alert 会被弹窗遮住）
    } finally {
      setAddLoading(false);
    }
  };

  const setGroup = async (username, group) => {
    try {
      await api('Admin.UserSetGroup', { username, group });
      toast(`已将「${username}」移入权限组「${group}」，权限立即生效`);
      reload();
    } catch (e) {
      setErr(e.message);
      reload();
    }
  };

  const delUser = async (username) => {
    if (!(await confirm({
      title: '删除用户',
      content: `确定删除用户「${username}」？\n其登录将立即失效，删除后不可恢复。`,
      danger: true,
      confirmText: '删除',
    }))) return;
    try {
      await api('Admin.UserDel', { username });
      toast(`用户「${username}」已删除`);
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const openResetPwd = (username) => {
    setPwdFor(username);
    setNewPwd('');
    setPwdErr('');
  };

  const resetPwd = async () => {
    setPwdLoading(true);
    setPwdErr('');
    try {
      await api('Admin.UserResetPassword', { username: pwdFor, newPassword: newPwd });
      setOk(`已重置 ${pwdFor} 的密码，该用户全部登录会话已下线`);
      setPwdFor(null);
    } catch (e) {
      setPwdErr(e.message); // 显示在弹窗内
    } finally {
      setPwdLoading(false);
    }
  };

  const canAdd = form.username.trim().length >= 2 && form.password.length >= 6 && !!form.group;

  // username -> 该账号接入的设备列表（crawler_device.username）；有关联账号即「设备账号」
  const devByUser = {};
  devices.forEach((d) => {
    (devByUser[d.username] = devByUser[d.username] || []).push(d);
  });

  const columns = [
    { field: 'username', headerName: '用户名', flex: 1, minWidth: 160, renderCell: (p) => (
      <Stack direction="row" spacing={1} sx={{ justifyContent: 'center', alignItems: 'center' }}>
        <Typography variant="body2" component="span">{p.value}</Typography>
        {p.value === 'admin' && <Chip label="内置" size="small" variant="outlined" />}
      </Stack>
    ) },
    { field: 'group', headerName: '权限组（切换即改，立即生效）', width: 280, renderCell: (p) => (
      <TextField select size="small" value={p.value} sx={{ minWidth: 160 }}
        onChange={(e) => setGroup(p.row.username, e.target.value)}>
        {groups.map((g) => (
          <MenuItem key={g.name} value={g.name}>{g.name}</MenuItem>
        ))}
      </TextField>
    ) },
    { field: 'devices', headerName: '关联设备', width: 220, renderCell: (p) => {
      const list = p.value || [];
      if (!list.length) {
        return <Typography variant="body2" component="span" color="text.disabled">—</Typography>;
      }
      return (
        <Stack direction="row" spacing={0.5} sx={{ justifyContent: 'center', flexWrap: 'wrap', rowGap: 0.5, py: 0.5 }}>
          {list.map((d) => (
            <Chip key={d.name} size="small" label={`${d.name} · ${d.online ? '在线' : '离线'}`}
              color={d.online ? 'success' : 'default'} variant={d.online ? 'filled' : 'outlined'} />
          ))}
        </Stack>
      );
    } },
    { field: 'createdAt', headerName: '创建时间', width: 200, valueFormatter: (v) =>
      v ? new Date(v * 1000).toLocaleString() : '-' },
    { field: 'op', headerName: '操作', width: 220, sortable: false, renderCell: (p) => (
      <Stack direction="row" spacing={1} sx={{ justifyContent: 'center' }}>
        <Button size="small" variant="outlined" onClick={() => openResetPwd(p.row.username)}>重置密码</Button>
        <Button size="small" color="error" variant="outlined" disabled={p.row.username === 'admin'}
          onClick={() => delUser(p.row.username)}>删除</Button>
      </Stack>
    ) },
  ];

  return (
    <Stack spacing={2}>
      <PageHeader
        title="用户管理"
        subtitle="新建账号、调整所属权限组（权限立即生效）、重置密码（该用户全部登录下线）；有关联设备的账号即执行器专用账号，建议一机一号（单点在线互踢）"
        action={
          <Button variant="contained" startIcon={<PersonAddIcon />} onClick={openAdd}>
            新建用户
          </Button>
        }
      />
      {err && <Alert severity="error" onClose={() => setErr('')}>{err}</Alert>}
      {ok && <Alert severity="success" onClose={() => setOk('')}>{ok}</Alert>}
      <Card>
        <CardContent sx={{ height: 560, display: 'flex', flexDirection: 'column' }}>
          {!rows ? (
            <Box sx={{ flexGrow: 1, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
              <CircularProgress />
            </Box>
          ) : (
            <DataGrid
              rows={rows.map((u) => ({ ...u, id: u.username, op: '', devices: devByUser[u.username] || [] }))}
              columns={centerCols(columns)}
              pageSizeOptions={[10, 25, 50]}
              initialState={{ pagination: { paginationModel: { page: 0, pageSize: 25 } } }}
              localeText={gridLocaleText}
              disableRowSelectionOnClick
              sx={{ border: 'none', flex: 1, minWidth: 0 }}
            />
          )}
        </CardContent>
      </Card>

      <Dialog open={addOpen} onClose={() => setAddOpen(false)} maxWidth="xs" fullWidth>
        <DialogTitle>新建用户</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          {addErr && <Alert severity="error">{addErr}</Alert>}
          <TextField label="用户名（至少 2 位）" size="small" value={form.username}
            onChange={(e) => setForm({ ...form, username: e.target.value })} />
          <TextField label="密码（至少 6 位）" size="small" type="password" value={form.password}
            onChange={(e) => setForm({ ...form, password: e.target.value })} />
          <TextField select label="权限组" size="small" value={form.group}
            onChange={(e) => setForm({ ...form, group: e.target.value })}>
            {groups.map((g) => (
              <MenuItem key={g.name} value={g.name}>{g.name}（{g.desc || '无说明'}）</MenuItem>
            ))}
          </TextField>
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setAddOpen(false)}>取消</Button>
          <Button variant="contained" onClick={addUser} disabled={!canAdd || addLoading}>
            {addLoading ? '创建中...' : '创建'}
          </Button>
        </DialogActions>
      </Dialog>

      <Dialog open={!!pwdFor} onClose={() => setPwdFor(null)} maxWidth="xs" fullWidth>
        <DialogTitle>重置密码：{pwdFor}</DialogTitle>
        <DialogContent>
          {pwdErr && <Alert severity="error" sx={{ mb: 2 }}>{pwdErr}</Alert>}
          {(devByUser[pwdFor] || []).length > 0 && (
            <Alert severity="warning" sx={{ mb: 2 }}>
              该账号关联设备：{devByUser[pwdFor].map((d) => d.name).join('、')}
              。重置后它们会立即全部掉线，需更新执行器配置里的密码并重新登录才能接单。
            </Alert>
          )}
          <TextField label="新密码（至少 6 位）" size="small" type="password" fullWidth
            value={newPwd} onChange={(e) => setNewPwd(e.target.value)}
            helperText="重置后该用户全部登录会话立即下线" />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setPwdFor(null)}>取消</Button>
          <Button variant="contained" onClick={resetPwd} disabled={newPwd.length < 6 || pwdLoading}>
            {pwdLoading ? '重置中...' : '确认重置'}
          </Button>
        </DialogActions>
      </Dialog>
    </Stack>
  );
}
