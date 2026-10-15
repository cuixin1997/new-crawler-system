import { useEffect, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, IconButton, ListItemButton, ListItemText, Stack, Tooltip, Typography,
} from '@mui/material';
import AddBusinessIcon from '@mui/icons-material/AddBusiness';
import DeleteIcon from '@mui/icons-material/Delete';
import EditIcon from '@mui/icons-material/Edit';
import FolderOpenIcon from '@mui/icons-material/FolderOpen';
import { DataGrid } from '@mui/x-data-grid';
import { api } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';
import ScriptWorkspace from './ScriptWorkspace.jsx';

const fmtSize = (n) => n == null ? '-' : n < 1024 ? `${n} B`
  : n < 1024 * 1024 ? `${(n / 1024).toFixed(1)} KB` : `${(n / 1024 / 1024).toFixed(2)} MB`;
const fmtTime = (v) => v ? new Date(v * 1000).toLocaleString() : '-';

export default function Scripts() {
  const toast = useToast();
  const confirm = useConfirm();
  const [rows, setRows] = useState(null);
  const [drafts, setDrafts] = useState([]);
  const [bizs, setBizs] = useState([]);
  const [error, setError] = useState('');
  const [workspace, setWorkspace] = useState(null);
  const [history, setHistory] = useState(null);
  const [busy, setBusy] = useState(false);

  const reload = async () => {
    try {
      const [scripts, work] = await Promise.all([api('Script.List'), api('Script.DraftList')]);
      setRows(scripts); setDrafts(work);
    } catch (e) { setError(e.message); }
  };
  useEffect(() => {
    reload();
    api('Biz.List').then(setBizs).catch((e) => setError(e.message));
  }, []);

  const edit = (script) => setWorkspace({ script, draftId: drafts.find((d) => d.scriptId === script.id)?.id || 0 });
  const openHistory = async (script) => {
    setHistory({ script, info: null, version: script.latestVersion, path: '', content: '' });
    try {
      const info = await api('Script.Info', { id: script.id });
      setHistory((h) => h?.script.id === script.id ? { ...h, info } : h);
    } catch (e) { setError(e.message); setHistory(null); }
  };
  const chooseVersion = async (version) => {
    const script = history.script;
    setHistory((h) => ({ ...h, version, info: null, path: '', content: '' }));
    try {
      const info = await api('Script.Info', { id: script.id, version });
      setHistory((h) => h?.script.id === script.id && h.version === version ? { ...h, info } : h);
    } catch (e) { setError(e.message); }
  };
  const chooseFile = async (path) => {
    const { script, version } = history;
    setHistory((h) => ({ ...h, path, content: '' }));
    try {
      const file = await api('Script.File', { id: script.id, version, path });
      setHistory((h) => h?.script.id === script.id && h.version === version && h.path === path
        ? { ...h, content: file.content } : h);
    } catch (e) { setError(e.message); }
  };
  const rollback = async () => {
    if (!(await confirm({ title: '回滚版本', content: `将「${history.script.name}」回滚到 v${history.version}？设备下次领任务会拉取此版本。`,
      danger: true, confirmText: '回滚' }))) return;
    setBusy(true);
    try {
      await api('Script.Rollback', { id: history.script.id, version: history.version }, { post: true });
      toast(`已回滚到 v${history.version}`);
      setHistory(null); reload();
    } catch (e) { setError(e.message); }
    finally { setBusy(false); }
  };
  const toggle = (script) => async () => {
    try {
      await api('Script.Enable', { id: script.id, enabled: script.enabled ? 0 : 1 }, { post: true });
      toast(script.enabled ? '脚本包已停用' : '脚本包已启用'); reload();
    } catch (e) { setError(e.message); }
  };
  const removeScript = (script) => async () => {
    if (!(await confirm({ title: '删除脚本包', content: `删除「${script.name}」及全部版本和文件？`,
      danger: true, confirmText: '删除' }))) return;
    try { await api('Script.Del', { id: script.id }, { post: true }); toast('脚本包已删除'); reload(); }
    catch (e) { setError(e.message); }
  };
  const removeDraft = (draft) => async () => {
    if (!(await confirm({ title: '删除草稿', content: `删除「${draft.name}」的未发布修改？已发布版本不会受影响。`,
      danger: true, confirmText: '删除草稿' }))) return;
    try { await api('Script.DraftDel', { id: draft.id }, { post: true }); toast('草稿已删除'); reload(); }
    catch (e) { setError(e.message); }
  };

  const columns = [
    { field: 'id', headerName: 'ID', width: 70 },
    { field: 'name', headerName: '脚本项目', flex: 1, minWidth: 140 },
    { field: 'bizCode', headerName: '业务', width: 130 },
    { field: 'entry', headerName: '入口', width: 120 },
    { field: 'latestVersion', headerName: '当前版本', width: 100, renderCell: (p) => `v${p.value}` },
    { field: 'fileCount', headerName: '文件数', width: 80 },
    { field: 'size', headerName: '大小', width: 90, renderCell: (p) => fmtSize(p.value) },
    { field: 'enabled', headerName: '状态', width: 90, renderCell: (p) =>
      <Chip size="small" label={p.value ? '启用' : '停用'} color={p.value ? 'success' : 'default'} /> },
    { field: 'publishedAt', headerName: '发布时间', width: 165, valueFormatter: (v) => fmtTime(v) },
    { field: 'actions', headerName: '操作', width: 185, sortable: false, renderCell: (p) => <Stack direction="row">
      <Tooltip title="编辑草稿"><IconButton size="small" color="primary" onClick={() => edit(p.row)}><EditIcon fontSize="small" /></IconButton></Tooltip>
      <Tooltip title="版本与文件"><IconButton size="small" onClick={() => openHistory(p.row)}><FolderOpenIcon fontSize="small" /></IconButton></Tooltip>
      <Tooltip title={p.row.enabled ? '停用' : '启用'}><Button size="small" onClick={toggle(p.row)}>{p.row.enabled ? '停用' : '启用'}</Button></Tooltip>
      <Tooltip title="删除"><IconButton size="small" color="error" onClick={removeScript(p.row)}><DeleteIcon fontSize="small" /></IconButton></Tooltip>
    </Stack> },
  ];

  return <Stack spacing={2}>
    <PageHeader title="脚本管理" subtitle="一个业务一个脚本项目；草稿可同时编辑多个文件，发布完整版本后设备领任务时自动更新。"
      action={<Button variant="contained" startIcon={<AddBusinessIcon />}
        onClick={() => setWorkspace({ script: null, draftId: 0 })}>新建脚本项目</Button>} />
    {error && <Alert severity="error" onClose={() => setError('')}>{error}</Alert>}
    {drafts.length > 0 && <Card><CardContent>
      <Typography variant="subtitle1" sx={{ mb: 1 }}>未发布草稿</Typography>
      <Stack spacing={1}>
        {drafts.map((d) => <Stack key={d.id} direction="row" alignItems="center" spacing={2}>
          <Button variant="outlined" onClick={() => setWorkspace({ script: null, draftId: d.id })}>
            {d.name} · {d.bizCode} · 草稿 #{d.id}</Button>
          <Typography variant="body2" color="text.secondary">基于 v{d.baseVersion} · {fmtTime(d.updatedAt)}</Typography>
          <IconButton size="small" color="error" onClick={removeDraft(d)}><DeleteIcon fontSize="small" /></IconButton>
        </Stack>)}
      </Stack>
    </CardContent></Card>}
    <Card><CardContent sx={{ height: 560, display: 'flex', flexDirection: 'column' }}>
      {!rows ? <Box sx={{ flex: 1, display: 'grid', placeItems: 'center' }}><CircularProgress /></Box>
        : <DataGrid rows={rows} columns={columns} sx={{ flex: 1, minWidth: 0 }} />}
    </CardContent></Card>

    <Dialog open={!!history} onClose={() => setHistory(null)} fullWidth maxWidth="md">
      <DialogTitle>版本与文件：{history?.script.name}</DialogTitle>
      <DialogContent>
        {history && !history.info && <CircularProgress size={24} />}
        {history?.info && <Stack spacing={2}>
          <Stack direction="row" spacing={1} alignItems="center" flexWrap="wrap">
            {history.info.versions.map((v) => <Button key={v} size="small"
              variant={v === history.version ? 'contained' : 'outlined'} onClick={() => chooseVersion(v)}>v{v}</Button>)}
            <Box sx={{ flex: 1 }} />
            {history.version !== history.info.latestVersion && <Button disabled={busy} color="warning" onClick={rollback}>回滚到此版</Button>}
          </Stack>
          <Typography variant="body2" color="text.secondary">
            {history.info.fileCount} 个文件 · {fmtSize(history.info.size)} · {history.info.entry} ·
            能力：{history.info.capabilities?.join(', ') || '无'} · {fmtTime(history.info.publishedAt)} · {history.info.createdBy}
          </Typography>
          {!history.info.metaSnapshot && <Alert severity="warning">
            此旧版本发布时尚未保存入口和能力快照；回滚可恢复文件，执行配置将沿用当前值。
          </Alert>}
          <Stack direction="row" spacing={2} sx={{ minHeight: 320 }}>
            <Box sx={{ width: 260, border: 1, borderColor: 'divider', overflow: 'auto' }}>
              {history.info.files.map((f) => <ListItemButton key={f.path} selected={history.path === f.path}
                onClick={() => chooseFile(f.path)}><ListItemText primary={f.path} secondary={fmtSize(f.size)} /></ListItemButton>)}
            </Box>
            <Box component="pre" sx={{ flex: 1, overflow: 'auto', whiteSpace: 'pre-wrap', fontSize: 13 }}>
              {history.path ? history.content : '左侧选择文件查看内容'}
            </Box>
          </Stack>
        </Stack>}
      </DialogContent>
      <DialogActions><Button onClick={() => setHistory(null)}>关闭</Button></DialogActions>
    </Dialog>
    {workspace && <ScriptWorkspace draftId={workspace.draftId} script={workspace.script} bizs={bizs}
      onSaved={reload} onClose={() => setWorkspace(null)} />}
  </Stack>;
}
