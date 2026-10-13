import { useEffect, useState } from 'react';
import {
  Alert, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, MenuItem, Stack, TextField, Typography,
} from '@mui/material';
import PersonAddIcon from '@mui/icons-material/PersonAdd';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import { gridLocaleText, centerCols } from '../../gridLocale.js';
import PageHeader from '../../PageHeader.jsx';

export default function Users() {
  const [rows, setRows] = useState(null);
  const [groups, setGroups] = useState([]);
  const [err, setErr] = useState('');
  const [addOpen, setAddOpen] = useState(false);
  const [form, setForm] = useState({ username: '', password: '', group: '' });
  const [pwdFor, setPwdFor] = useState(null); // 重置密码对象
  const [newPwd, setNewPwd] = useState('');

  const reload = () => {
    api('Admin.UserList').then(setRows).catch((e) => setErr(e.message));
    api('Admin.GroupList').then(setGroups).catch(() => {});
  };
  useEffect(reload, []);

  const addUser = async () => {
    try {
      await api('Admin.UserAdd', form);
      setAddOpen(false);
      setForm({ username: '', password: '', group: groups[0]?.name || '' });
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const setGroup = async (username, group) => {
    try {
      await api('Admin.UserSetGroup', { username, group });
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const delUser = async (username) => {
    if (!window.confirm(`确定删除用户 ${username}？其登录将立即失效`)) return;
    try {
      await api('Admin.UserDel', { username });
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const resetPwd = async () => {
    try {
      await api('Admin.UserResetPassword', { username: pwdFor, newPassword: newPwd });
      setPwdFor(null);
      setNewPwd('');
    } catch (e) {
      setErr(e.message);
    }
  };

  const columns = [
    { field: 'username', headerName: '用户名', width: 180, renderCell: (p) => (
      <Stack direction="row" spacing={1} alignItems="center" sx={{ justifyContent: 'center' }}>
        <Typography variant="body2" component="span">{p.value}</Typography>
        {p.value === 'admin' && <Chip label="内置" size="small" variant="outlined" />}
      </Stack>
    ) },
    { field: 'group', headerName: '权限组（切换即改，立即生效）', width: 260, renderCell: (p) => (
      <TextField select size="small" defaultValue={p.value} sx={{ minWidth: 160 }}
        onChange={(e) => setGroup(p.row.username, e.target.value)}>
        {groups.map((g) => (
          <MenuItem key={g.name} value={g.name}>{g.name}</MenuItem>
        ))}
      </TextField>
    ) },
    { field: 'createdAt', headerName: '创建时间', flex: 1, valueFormatter: (v) =>
      v ? new Date(v * 1000).toLocaleString() : '-' },
    { field: 'op', headerName: '操作', width: 220, sortable: false, renderCell: (p) => (
      <Stack direction="row" spacing={1} sx={{ justifyContent: 'center' }}>
        <Button size="small" variant="outlined" onClick={() => setPwdFor(p.row.username)}>重置密码</Button>
        <Button size="small" color="error" variant="outlined" disabled={p.row.username === 'admin'}
          onClick={() => delUser(p.row.username)}>删除</Button>
      </Stack>
    ) },
  ];

  return (
    <Stack spacing={2}>
      <PageHeader
        title="用户管理"
        subtitle="新建账号、调整所属权限组（权限立即生效）、重置密码（该用户全部登录下线）"
        action={
          <Button variant="contained" startIcon={<PersonAddIcon />} onClick={() => setAddOpen(true)}>
            新建用户
          </Button>
        }
      />
      {err && <Alert severity="error" onClose={() => setErr('')}>{err}</Alert>}
      <Card>
        <CardContent sx={{ height: 560 }}>
          {!rows ? (
            <CircularProgress />
          ) : (
            <DataGrid
              rows={rows.map((u) => ({ ...u, id: u.username, op: '' }))}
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

      <Dialog open={addOpen} onClose={() => setAddOpen(false)} maxWidth="xs" fullWidth>
        <DialogTitle>新建用户</DialogTitle>
        <DialogContent sx={{ pt: '16px !important', display: 'grid', gap: 2 }}>
          <TextField label="用户名" size="small" value={form.username}
            onChange={(e) => setForm({ ...form, username: e.target.value })} />
          <TextField label="密码（至少 6 位）" size="small" type="password" value={form.password}
            onChange={(e) => setForm({ ...form, password: e.target.value })} />
          <TextField select label="权限组" size="small" value={form.group || groups[0]?.name || ''}
            onChange={(e) => setForm({ ...form, group: e.target.value })}>
            {groups.map((g) => (
              <MenuItem key={g.name} value={g.name}>{g.name}（{g.desc || '无说明'}）</MenuItem>
            ))}
          </TextField>
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setAddOpen(false)}>取消</Button>
          <Button variant="contained" onClick={addUser}>创建</Button>
        </DialogActions>
      </Dialog>

      <Dialog open={!!pwdFor} onClose={() => setPwdFor(null)} maxWidth="xs" fullWidth>
        <DialogTitle>重置密码：{pwdFor}</DialogTitle>
        <DialogContent sx={{ pt: '16px !important' }}>
          <TextField label="新密码（至少 6 位）" size="small" type="password" fullWidth
            value={newPwd} onChange={(e) => setNewPwd(e.target.value)}
            helperText="重置后该用户全部登录会话立即下线" />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setPwdFor(null)}>取消</Button>
          <Button variant="contained" onClick={resetPwd} disabled={newPwd.length < 6}>确认重置</Button>
        </DialogActions>
      </Dialog>
    </Stack>
  );
}
