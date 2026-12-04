import { useEffect, useRef, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, IconButton, MenuItem, Stack, TextField, Tooltip,
  Checkbox, List, ListItemButton, ListItemText, Typography,
} from '@mui/material';
import AddBusinessIcon from '@mui/icons-material/AddBusiness';
import EditIcon from '@mui/icons-material/Edit';
import DeleteIcon from '@mui/icons-material/Delete';
import DevicesIcon from '@mui/icons-material/Devices';
import RestartAltIcon from '@mui/icons-material/RestartAlt';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';
import DeviceAppPicker from './DeviceAppPicker.jsx';
import BizParamEditor, { encodeBizSchema } from './BizParamEditor.jsx';

/** 业务管理：爬虫业务类型目录（提交任务时必选），执行器按业务编码声明自己能接的单 */
export default function Bizs() {
  const toast = useToast();
  const confirm = useConfirm();
  const [rows, setRows] = useState(null);
  const [err, setErr] = useState('');
  const [open, setOpen] = useState(false);
  const emptyForm = { id: 0, code: '', name: '', descr: '', defaultParams: '', enabled: 1, targetApp: '', resourceType: 'detail', dedupeMode: 'none', paramSchema: { common: [], levels: {} } };
  const [form, setForm] = useState(emptyForm);
  const originalSchema = useRef('');
  const [formErr, setFormErr] = useState('');
  const [saving, setSaving] = useState(false);
  const [preferredDeviceIds, setPreferredDeviceIds] = useState([]);
  const [binding, setBinding] = useState(null);
  const [deviceRows, setDeviceRows] = useState(null);
  const [selected, setSelected] = useState([]);
  const [deviceSearch, setDeviceSearch] = useState('');
  const [bindingErr, setBindingErr] = useState('');
  const [bindingSaving, setBindingSaving] = useState(false);
  const [resettingId, setResettingId] = useState(null);
  const resettingRef = useRef(false);
  const bindingRequest = useRef(0);
  const closeBinding = () => { bindingRequest.current++; setBinding(null); };

  // 注意不能写成 useEffect(reload, [])：reload 返回 Promise，会被 React 当清理函数在卸载时调用而崩溃
  const reload = () => api('Biz.List').then(setRows).catch((e) => setErr(e.message));
  useEffect(() => { reload(); }, []);

  const openBinding = async (row) => {
    const request = ++bindingRequest.current;
    setBinding(row);
    setDeviceRows(null);
    setSelected([]);
    setBindingErr('');
    setDeviceSearch('');
    try {
      const [devices, bound] = await Promise.all([api('Device.List'), api('Biz.Devices', { id: row.id })]);
      if (bindingRequest.current !== request) return;
      setDeviceRows(devices);
      setSelected(bound.map((d) => d.id));
    } catch (e) { if (bindingRequest.current === request) setBindingErr(e.message); }
  };

  const saveBinding = async () => {
    setBindingSaving(true);
    setBindingErr('');
    try {
      await api('Biz.SetDevices', { id: binding.id, deviceIds: JSON.stringify(selected) }, { post: true });
      toast(`业务「${binding.name}」已绑定 ${selected.length} 台设备`);
      closeBinding();
      reload();
    } catch (e) { setBindingErr(e.message); }
    finally { setBindingSaving(false); }
  };

  const openAdd = () => {
    setPreferredDeviceIds([]);
    setForm(emptyForm);
    setFormErr('');
    setOpen(true);
  };

  const openEdit = (row) => {
    setPreferredDeviceIds((row.boundDevices || []).map((d) => d.id));
    const paramSchema = row.paramSchema ?? emptyForm.paramSchema;
    originalSchema.current = JSON.stringify(paramSchema);
    setForm({ ...emptyForm, id: row.id, code: row.code, name: row.name, descr: row.descr, defaultParams: row.defaultParams ?? '', enabled: row.enabled ? 1 : 0, targetApp: row.targetApp || '', resourceType: row.resourceType || 'detail', dedupeMode: row.dedupeMode || 'none', paramSchema });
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
      const { paramSchema, ...business } = form;
      const payload = { ...business, code: form.code.trim(), name: form.name.trim(), targetApp: form.targetApp.trim(), resourceType: form.resourceType.trim(), defaultParams: params };
      if (!form.id || JSON.stringify(paramSchema) !== originalSchema.current) payload.paramSchema = encodeBizSchema(paramSchema);
      await api('Biz.Save', payload, { post: true });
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

  const resetTasks = async (row) => {
    if (resettingRef.current) return;
    resettingRef.current = true;
    setResettingId(row.id);
    setErr('');
    try {
      const scope = await api('Biz.ResetTasks', { id: row.id, preview: 1 }, { post: true });
      if (!scope.resettable) {
        toast(scope.running ? `该业务的 ${scope.running} 个跟任务正在运行，请等待本轮结束` : '该业务没有跟任务', 'info');
        return;
      }
      if (!(await confirm({
        title: `重置跟任务 · ${row.name}`,
        content: `将该业务下 ${scope.resettable} 个跟任务重新启用并立即入队，原状态为成功 ${scope.success} 个、失败 ${scope.failed} 个；其中 ${scope.paused} 个已暂停任务将恢复调度。\n运行中的 ${scope.running} 个任务会跳过。保留参数、执行次数、日志与全部子任务。${scope.businessEnabled ? '' : '\n当前业务已停用，重置后仍需启用业务才能执行。'}`,
        confirmText: '重置任务',
      }))) return;
      const result = await api('Biz.ResetTasks', { id: row.id, preview: 0 }, { post: true });
      toast(`已重置 ${result.resetCount} 个跟任务，跳过 ${result.running} 个运行中的任务`);
      reload();
    } catch (e) { setErr(e.message); }
    finally { resettingRef.current = false; setResettingId(null); }
  };

  const columns = [
    { field: 'id', headerName: 'ID', width: 70 },
    { field: 'code', headerName: '编码', width: 160 },
    { field: 'name', headerName: '名称', width: 180 },
    { field: 'boundDevices', headerName: '绑定设备', width: 210, sortable: false, renderCell: (p) => {
      const names = (p.value || []).map((d) => d.name).join('、');
      return <Tooltip title={names || '未绑定设备，任务等待分配'}>
        <Button size="small" startIcon={<DevicesIcon />} onClick={() => openBinding(p.row)} sx={{ maxWidth: '100%', justifyContent: 'flex-start' }}>
          <Box component="span" sx={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{names || '绑定设备'}</Box>
        </Button>
      </Tooltip>;
    } },
    { field: 'dedupeMode', headerName: '上传去重', width: 120, renderCell: (p) => <Chip size="small" label={p.value === 'resource' ? '资源永久去重' : '保留每次结果'} color={p.value === 'resource' ? 'primary' : 'default'} variant="outlined" /> },
    { field: 'descr', headerName: '说明', flex: 1 },
    { field: 'taskCount', headerName: '关联任务', width: 90 },
    { field: 'enabled', headerName: '状态', width: 90, renderCell: (p) => (
      <Chip label={p.value ? '启用' : '停用'} color={p.value ? 'success' : 'default'} variant={p.value ? 'filled' : 'outlined'} />
    ) },
    { field: 'createdAt', headerName: '创建时间', width: 160, valueFormatter: (v) => (v ? new Date(v * 1000).toLocaleString() : '-') },
    { field: 'op', headerName: '操作', width: 260, sortable: false, renderCell: (p) => (
      <Stack direction="row" spacing={0.5}>
        <Tooltip title="重置此业务的跟任务：成功/失败均可重开，跳过运行中任务">
          <span><Button size="small" startIcon={<RestartAltIcon />} disabled={resettingId !== null}
            sx={{ whiteSpace: 'nowrap' }} onClick={() => resetTasks(p.row)}>
            {resettingId === p.row.id ? '处理中…' : '重置任务'}
          </Button></span>
        </Tooltip>
        <Tooltip title="绑定设备"><IconButton size="small" onClick={() => openBinding(p.row)}><DevicesIcon fontSize="small" /></IconButton></Tooltip>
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
        subtitle="按业务绑定执行设备；手机连接后自动同步，领取所绑定业务的到期任务"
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

      <Dialog open={!!binding} onClose={() => { if (!bindingSaving) closeBinding(); }} maxWidth="sm" fullWidth>
        <DialogTitle sx={{ overflowWrap: 'anywhere' }}>绑定设备 · {binding?.name}</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          <Alert severity="info">绑定即授权设备账号执行该业务任务，无需逐任务授权；已到期且启用的任务会自动领取。解绑时当前一轮继续完成，之后停止领取。</Alert>
          {bindingErr && <Alert severity="error">{bindingErr}</Alert>}
          {!deviceRows && !bindingErr && <CircularProgress size={28} sx={{ justifySelf: 'center', my: 3 }} />}
          {deviceRows && <>
            <TextField label="搜索设备或账号" size="small" value={deviceSearch} disabled={bindingSaving} onChange={(e) => setDeviceSearch(e.target.value)} />
            <Stack direction="row" sx={{ justifyContent: 'space-between', alignItems: 'center' }}>
              <Typography variant="body2">已选择 {selected.length} 台</Typography>
              <Button size="small" disabled={bindingSaving || !selected.length} onClick={() => setSelected([])}>清空选择</Button>
            </Stack>
            <List sx={{ maxHeight: 320, overflow: 'auto', border: '1px solid', borderColor: 'divider', borderRadius: 1 }}>
              {deviceRows.filter((d) => `${d.name} ${d.username}`.toLowerCase().includes(deviceSearch.toLowerCase())).map((d) => (
                <ListItemButton key={d.id} disabled={bindingSaving} onClick={() => setSelected((ids) => ids.includes(d.id) ? ids.filter((id) => id !== d.id) : [...ids, d.id])}>
                  <Checkbox checked={selected.includes(d.id)} tabIndex={-1} disableRipple slotProps={{ input: { 'aria-label': d.name } }} />
                  <ListItemText primary={d.name} secondary={`账号：${d.username} · ${!d.enabled ? '已停用' : d.online ? '在线' : '离线'}`} sx={{ minWidth: 0, overflowWrap: 'anywhere' }} />
                </ListItemButton>
              ))}
              {!deviceRows.length && <Typography sx={{ p: 2 }} color="text.secondary">暂无设备，请先让手机连接平台；无需填写任务编号。</Typography>}
              {!!deviceRows.length && !deviceRows.some((d) => `${d.name} ${d.username}`.toLowerCase().includes(deviceSearch.toLowerCase())) && <Typography sx={{ p: 2 }} color="text.secondary">没有匹配的设备</Typography>}
            </List>
          </>}
        </DialogContent>
        <DialogActions>
          <Button disabled={bindingSaving} onClick={closeBinding}>取消</Button>
          <Button variant="contained" disabled={!deviceRows || bindingSaving} onClick={saveBinding}>{bindingSaving ? '保存中…' : '保存绑定'}</Button>
        </DialogActions>
      </Dialog>

      <Dialog open={open} onClose={() => { if (!saving) setOpen(false); }} maxWidth="md" fullWidth>
        <DialogTitle>{form.id ? '编辑业务' : '新建业务'}</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          <TextField label="业务编码（2-64 位字母/数字/下划线/横线，唯一）"
            value={form.code} disabled={!!form.id}
            onChange={(e) => setForm({ ...form, code: e.target.value })} />
          <TextField label="业务名称" value={form.name}
            onChange={(e) => setForm({ ...form, name: e.target.value })} />
          <TextField label="说明" value={form.descr}
            onChange={(e) => setForm({ ...form, descr: e.target.value })} />
          <DeviceAppPicker value={form.targetApp} preferredDeviceIds={preferredDeviceIds} onChange={(targetApp) => setForm((current) => ({ ...current, targetApp }))} />
          <TextField label="资源类型" value={form.resourceType} helperText="例如 post、product；相同APP+类型+ID共用已采标识"
            onChange={(e) => setForm({ ...form, resourceType: e.target.value })} />
          <TextField select label="上传数据去重" value={form.dedupeMode} onChange={(e) => setForm({ ...form, dedupeMode: e.target.value })}>
            <MenuItem value="none">不按资源去重，保留每次结果</MenuItem>
            <MenuItem value="resource">按资源 ID 永久去重，只补来源关联</MenuItem>
          </TextField>
          <Alert severity="info">任意任务层级都能上传数据；只抓一层也适用。开启去重需上传稳定资源 ID，人工重跑原任务可更新。</Alert>
          {open && <BizParamEditor schema={form.paramSchema}
            onChange={(paramSchema) => setForm((current) => ({ ...current, paramSchema }))} />}
          {open && <Box component="details" sx={{ minWidth: 0 }}>
            <Typography component="summary" variant="body2" sx={{ cursor: 'pointer', py: 0.5 }}>
              高级 · 旧版默认参数{form.defaultParams.trim() && '（已配置）'}
            </Typography>
            <TextField label="默认参数（JSON 对象，可空）" multiline minRows={2} fullWidth sx={{ mt: 1.5 }}
              value={form.defaultParams} placeholder='{"url":"https://example.com/"}'
              onChange={(e) => setForm({ ...form, defaultParams: e.target.value })} />
          </Box>}
          <TextField select label="状态" value={form.enabled}
            onChange={(e) => setForm({ ...form, enabled: Number(e.target.value) })}>
            <MenuItem value={1}>启用</MenuItem>
            <MenuItem value={0}>停用（停用后不可再提交该业务任务）</MenuItem>
          </TextField>
        </DialogContent>
        {formErr && <Alert severity="error" sx={{ mx: 3 }}>{formErr}</Alert>}
        <DialogActions>
          <Button disabled={saving} onClick={() => setOpen(false)}>取消</Button>
          <Button variant="contained" onClick={save} disabled={!canSave || saving}>
            {saving ? '保存中...' : '保存'}
          </Button>
        </DialogActions>
      </Dialog>
    </Stack>
  );
}
