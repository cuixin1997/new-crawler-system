import { useEffect, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, MenuItem, Stack, TextField,
} from '@mui/material';
import AddBusinessIcon from '@mui/icons-material/AddBusiness';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import { gridLocaleText, centerCols } from '../../gridLocale.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';

/** 业务管理：爬虫业务类型目录（提交任务时必选），执行器按业务编码声明自己能接的单 */
export default function Bizs() {
  const toast = useToast();
  const confirm = useConfirm();
  const [rows, setRows] = useState(null);
  const [err, setErr] = useState('');
  const [open, setOpen] = useState(false);
  const [form, setForm] = useState({ id: 0, code: '', name: '', descr: '', defaultParams: '', enabled: 1 });
  const [formErr, setFormErr] = useState('');
  const [saving, setSaving] = useState(false);

  // 注意不能写成 useEffect(reload, [])：reload 返回 Promise，会被 React 当清理函数在卸载时调用而崩溃
  const reload = () => api('Biz.List').then(setRows).catch((e) => setErr(e.message));
  useEffect(() => { reload(); }, []);

  const openAdd = () => {
    setForm({ id: 0, code: '', name: '', descr: '', defaultParams: '', enabled: 1 });
    setFormErr('');
    setOpen(true);
  };

  const openEdit = (row) => {
    setForm({ id: row.id, code: row.code, name: row.name, descr: row.descr, defaultParams: row.defaultParams, enabled: row.enabled ? 1 : 0 });
    setFormErr('');
    setOpen(true);
  };

  const save = async () => {
    setFormErr('');
    const params = form.defaultParams.trim();
    if (params) {
      try {
        const v = JSON.parse(params);
        if (typeof v !== 'object' || v === null || Array.isArray(v)) throw new Error();
      } catch {
        setFormErr('默认参数必须是 JSON 对象');
        return;
      }
    }
    setSaving(true);
    try {
      await api('Biz.Save', { ...form, code: form.code.trim(), name: form.name.trim(), defaultParams: params });
      setOpen(false);
      toast(form.id ? `业务「${form.name.trim()}」已更新` : `业务「${form.name.trim()}」已创建`);
      reload();
    } catch (e) {
      setFormErr(e.message);
    } finally {
      setSaving(false);
    }
  };

  const del = (row) => async () => {
    if (!(await confirm({
      title: '删除业务',
      content: `确定删除业务「${row.name}」？\n已被任务使用时不能删（可改为停用）。`,
      danger: true,
      confirmText: '删除',
    }))) return;
    try {
      await api('Biz.Del', { id: row.id });
      toast(`业务「${row.name}」已删除`);
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const canSave = form.code.trim().length >= 2 && form.name.trim().length >= 1;

  const columns = [
    { field: 'id', headerName: 'ID', width: 70 },
    { field: 'code', headerName: '编码', width: 160 },
    { field: 'name', headerName: '名称', width: 180 },
    { field: 'descr', headerName: '说明', flex: 1 },
    { field: 'taskCount', headerName: '关联任务', width: 90 },
    { field: 'enabled', headerName: '状态', width: 90, renderCell: (p) => (
      <Chip label={p.value ? '启用' : '停用'} size="small" color={p.value ? 'success' : 'default'} variant={p.value ? 'filled' : 'outlined'} />
    ) },
    { field: 'createdAt', headerName: '创建时间', width: 160, valueFormatter: (v) => (v ? new Date(v * 1000).toLocaleString() : '-') },
    { field: 'op', headerName: '操作', width: 160, sortable: false, renderCell: (p) => (
      <Stack direction="row" spacing={1} sx={{ justifyContent: 'center' }}>
        <Button size="small" variant="outlined" onClick={() => openEdit(p.row)}>编辑</Button>
        <Button size="small" color="error" variant="outlined" disabled={p.row.taskCount > 0} onClick={del(p.row)}>删除</Button>
      </Stack>
    ) },
  ];

  return (
    <Stack spacing={2}>
      <PageHeader
        title="业务管理"
        subtitle="业务 = 爬虫业务类型目录：提交任务时必选；编码即执行器 hello 时声明的接单类型；默认参数在提交任务时自动带入"
        action={
          <Button variant="contained" startIcon={<AddBusinessIcon />} onClick={openAdd}>新建业务</Button>
        }
      />
      {err && <Alert severity="error" onClose={() => setErr('')}>{err}</Alert>}
      <Card>
        <CardContent sx={{ height: 560, display: 'flex', flexDirection: 'column' }}>
          {!rows ? (
            <Box sx={{ flexGrow: 1, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
              <CircularProgress />
            </Box>
          ) : (
            <DataGrid
              rows={rows.map((b) => ({ ...b, op: '' }))}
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

      <Dialog open={open} onClose={() => setOpen(false)} maxWidth="xs" fullWidth>
        <DialogTitle>{form.id ? '编辑业务' : '新建业务'}</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          {formErr && <Alert severity="error">{formErr}</Alert>}
          <TextField label="业务编码（2-64 位字母/数字/下划线/横线，唯一）" size="small"
            value={form.code} disabled={!!form.id}
            onChange={(e) => setForm({ ...form, code: e.target.value })} />
          <TextField label="业务名称" size="small" value={form.name}
            onChange={(e) => setForm({ ...form, name: e.target.value })} />
          <TextField label="说明" size="small" value={form.descr}
            onChange={(e) => setForm({ ...form, descr: e.target.value })} />
          <TextField label="默认参数（JSON 对象，可空）" size="small" multiline minRows={2}
            value={form.defaultParams} placeholder='{"url":"https://example.com/"}'
            onChange={(e) => setForm({ ...form, defaultParams: e.target.value })} />
          <TextField select label="状态" size="small" value={form.enabled}
            onChange={(e) => setForm({ ...form, enabled: Number(e.target.value) })}>
            <MenuItem value={1}>启用</MenuItem>
            <MenuItem value={0}>停用（停用后不可再提交该业务任务）</MenuItem>
          </TextField>
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setOpen(false)}>取消</Button>
          <Button variant="contained" onClick={save} disabled={!canSave || saving}>
            {saving ? '保存中...' : '保存'}
          </Button>
        </DialogActions>
      </Dialog>
    </Stack>
  );
}
