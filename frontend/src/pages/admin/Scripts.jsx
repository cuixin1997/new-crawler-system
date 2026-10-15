import { useEffect, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Checkbox, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, FormControl, FormControlLabel, FormGroup, FormLabel, IconButton,
  Input, ListItemButton, ListItemText, MenuItem, Stack, TextField, Tooltip, Typography,
} from '@mui/material';
import AddBusinessIcon from '@mui/icons-material/AddBusiness';
import DeleteIcon from '@mui/icons-material/Delete';
import EditIcon from '@mui/icons-material/Edit';
import FolderOpenIcon from '@mui/icons-material/FolderOpen';
import UploadFileIcon from '@mui/icons-material/UploadFile';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';

const CAPS = ['accessibility', 'hook'];
const CAP_LABEL = { accessibility: '无障碍', hook: 'HOOK' };
const PKG_MAX = 4 * 1024 * 1024;

const fmtSize = (n) => (n == null ? '-'
  : n < 1024 ? `${n} B`
    : n < 1024 * 1024 ? `${(n / 1024).toFixed(1)} KB`
      : `${(n / 1024 / 1024).toFixed(2)} MB`);
const fmtTime = (v) => (v ? new Date(v * 1000).toLocaleString() : '-');

/** zip 文件转 base64（FileReader 走 ArrayBuffer，避免 GBK 文本编码问题） */
async function fileToBase64(file) {
  const bytes = new Uint8Array(await file.arrayBuffer());
  let bin = '';
  for (let i = 0; i < bytes.length; i += 0x8000) {
    bin += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  }
  return btoa(bin);
}

/** 脚本管理：执行器脚本包（多文件 OOP 工程）。一业务一包、保存即发版；脚本从云端拉，改脚本不用碰设备 */
export default function Scripts() {
  const toast = useToast();
  const confirm = useConfirm();
  const [rows, setRows] = useState(null);
  const [bizs, setBizs] = useState([]);
  const [err, setErr] = useState('');

  // 新建/编辑 meta 弹窗（新建必须带 zip 发 v1；编辑=仅改 meta 不发版）
  const [open, setOpen] = useState(false);
  const [form, setForm] = useState(null);
  const [formErr, setFormErr] = useState('');
  const [saving, setSaving] = useState(false);

  // 发新版弹窗
  const [pub, setPub] = useState(null);
  const [pubErr, setPubErr] = useState('');
  const [publishing, setPublishing] = useState(false);

  // 版本与文件浏览弹窗
  const [exp, setExp] = useState(null);
  const [expBusy, setExpBusy] = useState(false);

  const reload = () => api('Script.List').then(setRows).catch((e) => setErr(e.message));
  useEffect(() => { reload(); api('Biz.List').then(setBizs).catch(() => { }); }, []);

  const capToggle = (list, cap) => (list.includes(cap) ? list.filter((c) => c !== cap) : [...list, cap]);

  // ---------------- 新建 / 编辑 meta ----------------

  const openAdd = () => {
    setForm({ id: 0, name: '', bizCode: '', language: 'python', entry: 'main.py', capabilities: [], descr: '', enabled: 1, zip: null });
    setFormErr('');
    setOpen(true);
  };

  const openEdit = (row) => {
    setForm({
      id: row.id, name: row.name, bizCode: row.bizCode, language: row.language, entry: row.entry,
      capabilities: row.capabilities || [], descr: row.descr, enabled: row.enabled ? 1 : 0, zip: null,
    });
    setFormErr('');
    setOpen(true);
  };

  const saveForm = async () => {
    setFormErr('');
    const name = form.name.trim();
    if (!/^[A-Za-z0-9_\-]{2,64}$/.test(name)) {
      setFormErr('包标识需为 2-64 位字母/数字/下划线/横线');
      return;
    }
    if (!form.bizCode) {
      setFormErr('请选择业务');
      return;
    }
    if (!form.id && !form.zip) {
      setFormErr('新建脚本包需要选择整包 zip 文件');
      return;
    }
    setSaving(true);
    try {
      const params = {
        id: form.id, name, bizCode: form.bizCode, language: form.language, entry: form.entry.trim() || 'main.py',
        // 空串会被框架当作未传（保留原值），清空能力用哨兵值 none
        capabilities: form.capabilities.join(',') || 'none', descr: form.descr, enabled: form.enabled,
      };
      if (form.zip) {
        if (form.zip.size > PKG_MAX) {
          setFormErr('zip 超过 4MB 上限');
          setSaving(false);
          return;
        }
        params.zipB64 = await fileToBase64(form.zip);
        params.remark = form.id ? '重新上传整包' : '首次发布';
      }
      await api('Script.Save', params, { post: true });
      setOpen(false);
      toast(form.id ? `脚本包「${name}」已保存` : `脚本包「${name}」已创建（v1）`);
      reload();
    } catch (e) {
      setFormErr(e.message);
    } finally {
      setSaving(false);
    }
  };

  // ---------------- 发新版 ----------------

  const openPublish = (row) => {
    setPub({ id: row.id, name: row.name, latestVersion: row.latestVersion, remark: '', capabilities: row.capabilities || [], zip: null });
    setPubErr('');
  };

  const publish = async () => {
    setPubErr('');
    if (!pub.zip) {
      setPubErr('请选择整包 zip 文件');
      return;
    }
    if (pub.zip.size > PKG_MAX) {
      setPubErr('zip 超过 4MB 上限');
      return;
    }
    setPublishing(true);
    try {
      await api('Script.Save', {
        id: pub.id,
        capabilities: pub.capabilities.join(',') || 'none',
        remark: pub.remark.trim() || '发布新版本',
        zipB64: await fileToBase64(pub.zip),
      }, { post: true });
      setPub(null);
      toast(`「${pub.name}」已发布新版本，设备下次领任务自动更新`);
      reload();
    } catch (e) {
      setPubErr(e.message);
    } finally {
      setPublishing(false);
    }
  };

  // ---------------- 版本与文件 ----------------

  const openExplorer = async (row) => {
    setExp({ scriptId: row.id, name: row.name, info: null, selVersion: row.latestVersion, selFile: null, content: '', editing: false, saving: false });
    try {
      const info = await api('Script.Info', { id: row.id });
      setExp((e) => e?.scriptId === row.id ? { ...e, info } : e);
    } catch (e) {
      setErr(e.message);
      setExp((current) => current?.scriptId === row.id ? null : current);
    }
  };

  const selectVersion = async (version) => {
    const scriptId = exp.scriptId;
    setExp((e) => ({ ...e, selVersion: version, info: null, selFile: null, content: '', editing: false }));
    try {
      const info = await api('Script.Info', { id: scriptId, version });
      setExp((e) => e?.scriptId === scriptId && e.selVersion === version ? { ...e, info } : e);
    } catch (e) {
      setErr(e.message);
      setExp((current) => current?.scriptId === scriptId && current.selVersion === version ? null : current);
    }
  };

  const pickFile = async (path) => {
    const { scriptId, selVersion } = exp;
    setExp((e) => ({ ...e, selFile: path, content: '', editing: false }));
    try {
      const f = await api('Script.File', { id: scriptId, version: selVersion, path });
      setExp((e) => e?.scriptId === scriptId && e.selVersion === selVersion && e.selFile === path
        ? { ...e, content: f.content } : e);
    } catch (e) {
      setErr(e.message);
    }
  };

  const saveFile = async () => {
    setExpBusy(true);
    try {
      // 整包快照：拉最新版全部文件，替换被编辑的这个文件后提交成新版本
      const latest = exp.info.version;
      const all = await Promise.all(
        exp.info.files.map((f) => api('Script.File', { id: exp.scriptId, version: latest, path: f.path })),
      );
      const files = all.map((f) => ({ path: f.path, content: f.path === exp.selFile ? exp.content : f.content }));
      await api('Script.Save', {
        id: exp.scriptId, remark: `在线编辑 ${exp.selFile}`, filesJson: JSON.stringify(files),
      }, { post: true });
      toast(`「${exp.selFile}」已保存为新版本`);
      const info = await api('Script.Info', { id: exp.scriptId });
      setExp((e) => ({ ...e, info, selVersion: info.version, editing: false }));
      reload();
    } catch (e) {
      setErr(e.message);
    } finally {
      setExpBusy(false);
    }
  };

  const rollback = async () => {
    if (!(await confirm({
      title: '版本回滚',
      content: `把「${exp.name}」回滚到 v${exp.selVersion}？\n设备下次拉取将拿到该版本。`,
      danger: true,
      confirmText: '回滚',
    }))) return;
    try {
      await api('Script.Rollback', { id: exp.scriptId, version: exp.selVersion }, { post: true });
      toast(`已回滚到 v${exp.selVersion}`);
      const info = await api('Script.Info', { id: exp.scriptId });
      setExp((e) => ({ ...e, info, selVersion: info.version, selFile: null, content: '', editing: false }));
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const del = (row) => async () => {
    if (!(await confirm({
      title: '删除脚本包',
      content: `确定删除脚本包「${row.name}」（业务 ${row.bizCode}）？\n将连同全部版本与文件一起删除，设备将无法再拉取该业务的脚本。`,
      danger: true,
      confirmText: '删除',
    }))) return;
    try {
      await api('Script.Del', { id: row.id }, { post: true });
      toast(`脚本包「${row.name}」已删除`);
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const columns = [
    { field: 'id', headerName: 'ID', width: 70 },
    // 唯一弹性列：窄视口时表格收窄不出横向滚动条，宽视口时吸收剩余空间
    { field: 'name', headerName: '包标识', flex: 1, minWidth: 120 },
    { field: 'bizCode', headerName: '业务', width: 130 },
    { field: 'language', headerName: '语言', width: 80 },
    { field: 'capabilities', headerName: '能力声明', width: 160, renderCell: (p) => (
      <Stack direction="row" spacing={0.5}>
        {(p.value || []).length
          ? p.value.map((c) => <Chip key={c} label={CAP_LABEL[c] || c} variant="outlined" />)
          : <Typography variant="body2" color="text.disabled">纯 HTTP</Typography>}
      </Stack>
    ) },
    { field: 'latestVersion', headerName: '最新版本', width: 90, renderCell: (p) => `v${p.value}` },
    { field: 'fileCount', headerName: '文件数', width: 80 },
    { field: 'size', headerName: '大小', width: 90, renderCell: (p) => fmtSize(p.value) },
    { field: 'enabled', headerName: '状态', width: 80, renderCell: (p) => (
      <Chip label={p.value ? '启用' : '停用'} color={p.value ? 'success' : 'default'} variant={p.value ? 'filled' : 'outlined'} />
    ) },
    { field: 'publishedAt', headerName: '发布时间', width: 160, valueFormatter: (v) => fmtTime(v) },
    // 操作改图标按钮（同任务管理页），4 个文字按钮在 125% 缩放屏上会把整表撑出横向滚动
    { field: 'op', headerName: '操作', width: 150, sortable: false, renderCell: (p) => (
      <Stack direction="row" spacing={0.5}>
        <Tooltip title="发新版（上传整包 zip）">
          <IconButton size="small" color="primary" onClick={() => openPublish(p.row)}>
            <UploadFileIcon fontSize="small" />
          </IconButton>
        </Tooltip>
        <Tooltip title="版本·文件（浏览 / 在线编辑 / 回滚）">
          <IconButton size="small" onClick={() => openExplorer(p.row)}>
            <FolderOpenIcon fontSize="small" />
          </IconButton>
        </Tooltip>
        <Tooltip title="编辑包信息">
          <IconButton size="small" onClick={() => openEdit(p.row)}>
            <EditIcon fontSize="small" />
          </IconButton>
        </Tooltip>
        <Tooltip title="删除脚本包（连同全部版本）">
          <IconButton size="small" color="error" onClick={del(p.row)}>
            <DeleteIcon fontSize="small" />
          </IconButton>
        </Tooltip>
      </Stack>
    ) },
  ];

  const capGroup = (value, onChange) => (
    <FormControl size="small">
      <FormLabel sx={{ fontSize: 13 }}>能力声明（执行器按声明启用服务）</FormLabel>
      <FormGroup row>
        {CAPS.map((c) => (
          <FormControlLabel key={c} control={
            <Checkbox checked={value.includes(c)} onChange={() => onChange(capToggle(value, c))} />
          } label={CAP_LABEL[c]} />
        ))}
      </FormGroup>
    </FormControl>
  );

  const zipInput = (file, onPick) => (
    <Stack spacing={0.5}>
      <Input type="file" inputProps={{ accept: '.zip' }} onChange={(e) => onPick(e.target.files?.[0] || null)} />
      {file && <Typography variant="caption" color="text.secondary">{file.name}（{fmtSize(file.size)}）</Typography>}
    </Stack>
  );

  return (
    <Stack spacing={2}>
      <PageHeader
        title="脚本管理"
        subtitle="执行器脚本包仓库：一个业务一个包（多文件 Python 工程，入口 main.py 暴露 TaskClass）；每次带文件保存生成新版本，设备端领任务时自动拉取热更新，无需手动上传到设备"
        action={<Button variant="contained" startIcon={<AddBusinessIcon />} onClick={openAdd}>新建脚本包</Button>}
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
              rows={rows.map((s) => ({ ...s, op: '' }))}
              columns={columns}
              sx={{ flex: 1, minWidth: 0 }}
            />
          )}
        </CardContent>
      </Card>

      {/* 新建 / 编辑 meta */}
      <Dialog open={open} onClose={() => setOpen(false)} maxWidth="xs">
        <DialogTitle>{form?.id ? '编辑脚本包（仅 meta，不发版）' : '新建脚本包'}</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          {formErr && <Alert severity="error">{formErr}</Alert>}
          {form && (
            <>
              <TextField label="包标识（2-64 位字母/数字/下划线/横线，唯一）"
                value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} />
              <TextField select label="业务（一业务一包）" value={form.bizCode}
                onChange={(e) => setForm({ ...form, bizCode: e.target.value })}>
                {bizs.map((b) => <MenuItem key={b.code} value={b.code}>{b.code}（{b.name}）</MenuItem>)}
              </TextField>
              <TextField select label="脚本语言" value={form.language}
                onChange={(e) => setForm({ ...form, language: e.target.value })}>
                <MenuItem value="python">python</MenuItem>
              </TextField>
              <TextField label="入口文件" value={form.entry}
                onChange={(e) => setForm({ ...form, entry: e.target.value })} />
              {capGroup(form.capabilities, (capabilities) => setForm({ ...form, capabilities }))}
              <TextField label="说明" value={form.descr}
                onChange={(e) => setForm({ ...form, descr: e.target.value })} />
              {form.id > 0 && (
                <TextField select label="状态" value={form.enabled}
                  onChange={(e) => setForm({ ...form, enabled: Number(e.target.value) })}>
                  <MenuItem value={1}>启用</MenuItem>
                  <MenuItem value={0}>停用（设备拉取将报错，任务判失败）</MenuItem>
                </TextField>
              )}
              {form.id === 0 && zipInput(form.zip, (zip) => setForm({ ...form, zip }))}
            </>
          )}
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setOpen(false)}>取消</Button>
          <Button variant="contained" onClick={saveForm} disabled={saving}>
            {saving ? '保存中...' : '保存'}
          </Button>
        </DialogActions>
      </Dialog>

      {/* 发新版 */}
      <Dialog open={!!pub} onClose={() => setPub(null)} maxWidth="xs">
        <DialogTitle>发新版：{pub?.name}（当前 v{pub?.latestVersion}）</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          {pubErr && <Alert severity="error">{pubErr}</Alert>}
          {pub && (
            <>
              <Alert severity="info" sx={{ py: 1 }}>
                上传整包 zip（包内多文件 Python 工程并保留目录结构）。保存后版本号 +1，
                设备下次领任务时自动拉取，无需碰设备。
              </Alert>
              {zipInput(pub.zip, (zip) => setPub({ ...pub, zip }))}
              {capGroup(pub.capabilities, (capabilities) => setPub({ ...pub, capabilities }))}
              <TextField label="发布备注" value={pub.remark}
                onChange={(e) => setPub({ ...pub, remark: e.target.value })} />
            </>
          )}
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setPub(null)}>取消</Button>
          <Button variant="contained" onClick={publish} disabled={publishing}>
            {publishing ? '发布中...' : '发布'}
          </Button>
        </DialogActions>
      </Dialog>

      {/* 版本与文件 */}
      <Dialog open={!!exp} onClose={() => setExp(null)} maxWidth="md">
        <DialogTitle>版本与文件：{exp?.name}</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          {exp && !exp.info && <CircularProgress size={24} />}
          {exp?.info && (
            <>
              <Stack direction="row" spacing={2} alignItems="center">
                <TextField select label="版本" sx={{ width: 140 }} value={exp.selVersion}
                  onChange={(e) => selectVersion(Number(e.target.value))}>
                  {exp.info.versions.map((v) => (
                    <MenuItem key={v} value={v}>{v === exp.info.latestVersion ? `v${v}（当前）` : `v${v}`}</MenuItem>
                  ))}
                </TextField>
                <Typography variant="body2" color="text.secondary">
                  {exp.info.fileCount} 个文件 · {fmtSize(exp.info.size)} · 发布 {fmtTime(exp.info.publishedAt)} · {exp.info.createdBy}
                  {exp.info.remark ? ` · ${exp.info.remark}` : ''}
                </Typography>
                <Box sx={{ flexGrow: 1 }} />
                {exp.selVersion < exp.info.latestVersion && (
                  <Button size="small" variant="contained" color="warning" onClick={rollback}>回滚到此版</Button>
                )}
              </Stack>
              <Stack direction="row" spacing={2} sx={{ minHeight: 320 }}>
                <Box sx={{ width: 280, border: 1, borderColor: 'divider', borderRadius: 1, overflow: 'auto', maxHeight: 420 }}>
                  {exp.info.files.map((f) => (
                    <ListItemButton key={f.path} selected={exp.selFile === f.path} onClick={() => pickFile(f.path)}>
                      <ListItemText
                        secondary={
                          <>
                            <Typography component="span" variant="body2" sx={{ fontFamily: 'monospace' }}>{f.path}</Typography>
                            <Typography component="span" variant="caption" color="text.secondary"> {fmtSize(f.size)}</Typography>
                          </>
                        }
                      />
                    </ListItemButton>
                  ))}
                </Box>
                <Box sx={{ flexGrow: 1, display: 'grid', gap: 1, alignContent: 'start' }}>
                  {exp.selFile ? (
                    <>
                      <Stack direction="row" spacing={1} alignItems="center">
                        <Typography variant="body2" sx={{ fontFamily: 'monospace' }}>{exp.selFile}</Typography>
                        <Box sx={{ flexGrow: 1 }} />
                        {exp.editing ? (
                          <>
                            <Button size="small" onClick={() => pickFile(exp.selFile)}>放弃</Button>
                            <Button size="small" variant="contained" disabled={expBusy || exp.selVersion !== exp.info.latestVersion} onClick={saveFile}>
                              {expBusy ? '保存中...' : '保存为新版本'}
                            </Button>
                          </>
                        ) : (
                          <Button size="small" variant="outlined"
                            disabled={exp.selVersion !== exp.info.latestVersion}
                            onClick={() => setExp({ ...exp, editing: true })}>
                            编辑
                          </Button>
                        )}
                      </Stack>
                      {exp.selVersion !== exp.info.latestVersion && (
                        <Alert severity="warning" sx={{ py: 0.5 }}>历史版本只读（可回滚）；编辑请切到当前版本</Alert>
                      )}
                      <TextField multiline size="medium" value={exp.content} onChange={(e) => setExp({ ...exp, content: e.target.value })}
                        disabled={!exp.editing} minRows={16} maxRows={20}
                        slotProps={{ input: { sx: { fontFamily: 'monospace', fontSize: 13 } } }} />
                    </>
                  ) : (
                    <Typography variant="body2" color="text.secondary" sx={{ pt: 4, textAlign: 'center' }}>
                      左侧选择文件查看内容
                    </Typography>
                  )}
                </Box>
              </Stack>
            </>
          )}
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setExp(null)}>关闭</Button>
        </DialogActions>
      </Dialog>
    </Stack>
  );
}
