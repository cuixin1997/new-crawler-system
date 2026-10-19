import { useEffect, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, IconButton, MenuItem, Stack, TextField, Tooltip,
} from '@mui/material';
import AddBusinessIcon from '@mui/icons-material/AddBusiness';
import EditIcon from '@mui/icons-material/Edit';
import DeleteIcon from '@mui/icons-material/Delete';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';

/** 业务管理：爬虫业务类型目录（提交任务时必选），执行器按业务编码声明自己能接的单 */
export default function Bizs() {
  const toast = useToast();
  const confirm = useConfirm();
  const [rows, setRows] = useState(null);
  const [err, setErr] = useState('');
  const [open, setOpen] = useState(false);
  const emptyForm = { id: 0, code: '', name: '', descr: '', defaultParams: '', enabled: 1, targetApp: '', resourceType: 'detail', dedupeMode: 'none' };
  const [form, setForm] = useState(emptyForm);
  const [formErr, setFormErr] = useState('');
  const [saving, setSaving] = useState(false);

  // 注意不能写成 useEffect(reload, [])：reload 返回 Promise，会被 React 当清理函数在卸载时调用而崩溃
  const reload = () => api('Biz.List').then(setRows).catch((e) => setErr(e.message));
  useEffect(() => { reload(); }, []);

  const openAdd = () => {
    setForm(emptyForm);
    setFormErr('');
    setOpen(true);
  };

  const openEdit = (row) => {
    setForm({ ...emptyForm, id: row.id, code: row.code, name: row.name, descr: row.descr, defaultParams: row.defaultParams, enabled: row.enabled ? 1 : 0, targetApp: row.targetApp || '', resourceType: row.resourceType || 'detail', dedupeMode: row.dedupeMode || 'none' });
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
      await api('Biz.Save', { ...form, code: form.code.trim(), name: form.name.trim(), targetApp: form.targetApp.trim(), resourceType: form.resourceType.trim(), defaultParams: params }, { post: true });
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
    { field: 'dedupeMode', headerName: '上传去重', width: 120, renderCell: (p) => <Chip size="small" label={p.value === 'resource' ? '资源永久去重' : '保留每次结果'} color={p.value === 'resource' ? 'primary' : 'default'} variant="outlined" /> },
    { field: 'descr', headerName: '说明', flex: 1 },
    { field: 'taskCount', headerName: '关联任务', width: 90 },
    { field: 'enabled', headerName: '状态', width: 90, renderCell: (p) => (
      <Chip label={p.value ? '启用' : '停用'} color={p.value ? 'success' : 'default'} variant={p.value ? 'filled' : 'outlined'} />
    ) },
    { field: 'createdAt', headerName: '创建时间', width: 160, valueFormatter: (v) => (v ? new Date(v * 1000).toLocaleString() : '-') },
    { field: 'op', headerName: '操作', width: 110, sortable: false, renderCell: (p) => (
      <Stack direction="row" spacing={0.5}>
        <Tooltip title="编辑业务">
          <IconButton size="small" onClick={() => openEdit(p.row)}>
            <EditIcon fontSize="small" />
          </IconButton>
        </Tooltip>
        <Tooltip title={p.row.taskCount > 0 ? '已被任务引用，不可删除（可改为停用）' : '删除业务'}>
          <span>
            <IconButton size="small" color="error" disabled={p.row.taskCount > 0} onClick={del(p.row)}>
              <DeleteIcon fontSize="small" />
            </IconButton>
          </span>
        </Tooltip>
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
              columns={columns}
              sx={{ flex: 1, minWidth: 0 }}
            />
          )}
        </CardContent>
      </Card>

      <Dialog open={open} onClose={() => setOpen(false)} maxWidth="xs">
        <DialogTitle>{form.id ? '编辑业务' : '新建业务'}</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          {formErr && <Alert severity="error">{formErr}</Alert>}
          <TextField label="业务编码（2-64 位字母/数字/下划线/横线，唯一）"
            value={form.code} disabled={!!form.id}
            onChange={(e) => setForm({ ...form, code: e.target.value })} />
          <TextField label="业务名称" value={form.name}
            onChange={(e) => setForm({ ...form, name: e.target.value })} />
          <TextField label="说明" value={form.descr}
            onChange={(e) => setForm({ ...form, descr: e.target.value })} />
          <TextField label="目标 APP 包名" value={form.targetApp} placeholder="com.example.app"
            helperText="同一 APP 共用限流；自动交换机命名或资源去重时必填" onChange={(e) => setForm({ ...form, targetApp: e.target.value })} />
          <TextField label="资源类型" value={form.resourceType} helperText="例如 post、product；相同APP+类型+ID共用已采标识"
            onChange={(e) => setForm({ ...form, resourceType: e.target.value })} />
          <TextField select label="上传数据去重" value={form.dedupeMode} onChange={(e) => setForm({ ...form, dedupeMode: e.target.value })}>
            <MenuItem value="none">不按资源去重，保留每次结果</MenuItem>
            <MenuItem value="resource">按资源 ID 永久去重，只补来源关联</MenuItem>
          </TextField>
          <Alert severity="info">任意任务层级都能上传数据；只抓一层也适用。开启去重需上传稳定资源 ID，人工重跑原任务可更新。</Alert>
          <TextField label="默认参数（JSON 对象，可空）" multiline minRows={2}
            value={form.defaultParams} placeholder='{"url":"https://example.com/"}'
            onChange={(e) => setForm({ ...form, defaultParams: e.target.value })} />
          <TextField select label="状态" value={form.enabled}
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
