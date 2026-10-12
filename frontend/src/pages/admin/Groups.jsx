import { useEffect, useState } from 'react';
import {
  Alert, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, Stack, TextField, Typography,
} from '@mui/material';
import AddIcon from '@mui/icons-material/Add';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';

export default function Groups() {
  const [rows, setRows] = useState(null);
  const [users, setUsers] = useState([]);
  const [err, setErr] = useState('');
  const [addOpen, setAddOpen] = useState(false);
  const [form, setForm] = useState({ name: '', desc: '' });
  const [descFor, setDescFor] = useState(null);
  const [desc, setDesc] = useState('');

  const reload = () => {
    api('Admin.GroupList').then(setRows).catch((e) => setErr(e.message));
    api('Admin.UserList').then(setUsers).catch(() => {});
  };
  useEffect(reload, []);

  const add = async () => {
    try {
      await api('Admin.GroupAdd', form);
      setAddOpen(false);
      setForm({ name: '', desc: '' });
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const del = async (name) => {
    if (!window.confirm(`确定删除权限组 ${name}？（组下仍有用户时会被拒绝）`)) return;
    try {
      await api('Admin.GroupDel', { name });
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const saveDesc = async () => {
    try {
      await api('Admin.GroupSetDesc', { name: descFor, desc });
      setDescFor(null);
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const columns = [
    { field: 'name', headerName: '组名', width: 200, renderCell: (p) => (
      <Stack direction="row" spacing={1} alignItems="center">
        <Typography variant="body2" component="span">{p.value}</Typography>
        {p.value === 'admin' && <Chip label="内置超管" size="small" color="warning" variant="outlined" />}
      </Stack>
    ) },
    { field: 'desc', headerName: '说明', flex: 1 },
    { field: 'count', headerName: '用户数', width: 100, valueGetter: (v, row) =>
      users.filter((u) => u.group === row.name).length },
    { field: 'op', headerName: '操作', width: 200, sortable: false, renderCell: (p) => (
      <Stack direction="row" spacing={1}>
        <Button size="small" variant="outlined"
          onClick={() => { setDescFor(p.row.name); setDesc(p.row.desc || ''); }}>改说明</Button>
        <Button size="small" color="error" variant="outlined" disabled={p.row.name === 'admin'}
          onClick={() => del(p.row.name)}>删除</Button>
      </Stack>
    ) },
  ];

  return (
    <Stack spacing={2}>
      <PageHeader
        title="权限组管理"
        subtitle="用户只属一个权限组；组删除前需先移走组内用户，引用该组的授权规则会同步清理"
        action={<Button variant="contained" startIcon={<AddIcon />} onClick={() => setAddOpen(true)}>新建权限组</Button>}
      />
      {err && <Alert severity="error" onClose={() => setErr('')}>{err}</Alert>}
      <Card>
        <CardContent sx={{ height: 520 }}>
          {!rows ? (
            <CircularProgress />
          ) : (
            <DataGrid
              rows={rows.map((g) => ({ ...g, id: g.name }))}
              columns={columns}
              pageSizeOptions={[10, 25]}
              sx={{ border: 'none', height: 440 }}
            />
          )}
        </CardContent>
      </Card>

      <Dialog open={addOpen} onClose={() => setAddOpen(false)} maxWidth="xs" fullWidth>
        <DialogTitle>新建权限组</DialogTitle>
        <DialogContent sx={{ pt: '16px !important', display: 'grid', gap: 2 }}>
          <TextField label="组名（如：爬虫组）" size="small" value={form.name}
            onChange={(e) => setForm({ ...form, name: e.target.value })} />
          <TextField label="说明（可选）" size="small" value={form.desc}
            onChange={(e) => setForm({ ...form, desc: e.target.value })} />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setAddOpen(false)}>取消</Button>
          <Button variant="contained" onClick={add} disabled={!form.name.trim()}>创建</Button>
        </DialogActions>
      </Dialog>

      <Dialog open={!!descFor} onClose={() => setDescFor(null)} maxWidth="xs" fullWidth>
        <DialogTitle>修改说明：{descFor}</DialogTitle>
        <DialogContent sx={{ pt: '16px !important' }}>
          <TextField label="组说明" size="small" fullWidth value={desc} onChange={(e) => setDesc(e.target.value)} />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setDescFor(null)}>取消</Button>
          <Button variant="contained" onClick={saveDesc}>保存</Button>
        </DialogActions>
      </Dialog>
    </Stack>
  );
}
