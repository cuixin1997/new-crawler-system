import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Alert, Box, Button, Checkbox, Dialog, DialogActions, DialogContent, DialogTitle,
  FormControlLabel, IconButton, MenuItem, Stack, TextField, Tooltip, Typography, useMediaQuery, useTheme,
} from '@mui/material';
import CloseIcon from '@mui/icons-material/Close';
import CreateNewFolderIcon from '@mui/icons-material/CreateNewFolder';
import DeleteOutlineIcon from '@mui/icons-material/DeleteOutlined';
import DriveFileRenameOutlineIcon from '@mui/icons-material/DriveFileRenameOutline';
import NoteAddIcon from '@mui/icons-material/NoteAdd';
import SettingsIcon from '@mui/icons-material/Settings';
import { api } from '../../api.js';
import { useConfirm } from '../../feedback.jsx';
import { downloadProjectZip } from './scriptZip.js';
import ScriptFileTree from './ScriptFileTree.jsx';
import ScriptCommandDocs from './ScriptCommandDocs.jsx';
import ScriptEditorPane from './ScriptEditorPane.jsx';
import DeviceDebugDialog from './DeviceDebugDialog.jsx';
import { visualPath, VISUAL_PREFIX, validateProjectFiles, pendingVisualFiles, isPairedVisualFile } from './visualPython.js';

const TEMPLATE = [
  { path: 'init.py', content: `# 执行器启动/脚本版本更新时加载；不依赖任务被认领。
# 需要 HOOK 时请在项目配置勾选 hook，并设置目标包与精确 URL 路径。
HOOK = None
# HOOK = {
#     "package": "com.example.app",
#     "rules": [{"host": "api.example.com", "path": "/api/items", "maxBodyBytes": 2097152}],
# }

def initialize(ctx):
    # 每个执行器进程、每个包版本调用一次；仅有 getBizCode/log 可用。
    ctx.log("脚本初始化完成：" + ctx.getBizCode())
` },
  { path: 'app.py', content: `from base_task import BaseTask
from pages.home import HomePage

class AppTask(BaseTask):
    def run(self):
        page = HomePage(self)
        return page.collect()

TaskClass = AppTask
` },
  { path: 'pages/__init__.py', content: '' },
  { path: 'pages/home.py', content: `class HomePage:
    def __init__(self, task):
        self.task = task

    def collect(self):
        self.task.log("开始处理首页")
        return {"ok": True}
` },
];
const CAPS = ['accessibility', 'hook'];
const PATH = /^[A-Za-z0-9_\-./]{1,255}$/;
const validPath = (path) => PATH.test(path) && path.split('/').every((part) => part && part !== '.' && part !== '..');
const hasPathConflict = (paths) => {
  const seen = new Set(paths);
  if (seen.size !== paths.length) return true;
  return paths.some((path) => {
    for (let slash = path.indexOf('/'); slash !== -1; slash = path.indexOf('/', slash + 1)) {
      if (seen.has(path.slice(0, slash))) return true;
    }
    return false;
  });
};

export default function ScriptWorkspace({ draftId: initialDraftId = 0, script = null, bizs, onClose, onSaved }) {
  const confirm = useConfirm();
  const theme = useTheme();
  const dockDocs = useMediaQuery(theme.breakpoints.up('lg'));
  const [docsOpen, setDocsOpen] = useState(false);
  const [deviceDebugOpen, setDeviceDebugOpen] = useState(false);
  const showDocs = docsOpen ?? dockDocs;
  const wideFiles = useMediaQuery(theme.breakpoints.up('sm'));
  const [treeOpen, setTreeOpen] = useState(null);
  const showFiles = treeOpen ?? wideFiles;
  const [draftId, setDraftId] = useState(initialDraftId);
  const [base, setBase] = useState(null);
  const [form, setForm] = useState(null);
  const [files, setFiles] = useState([]);
  const filesRef = useRef(files);
  filesRef.current = files;
  const visualFlush = useRef(null);
  const registerVisualFlush = useCallback((fn) => { visualFlush.current = fn; }, []);
  const flushVisual = () => !visualFlush.current || visualFlush.current();
  const [selected, setSelected] = useState('app.py');
  const [selectedFolder, setSelectedFolder] = useState(null);
  const [settingsOpen, setSettingsOpen] = useState(!initialDraftId && !script);
  const [remark, setRemark] = useState('');
  const [busy, setBusy] = useState(false);
  const [publishLocked, setPublishLocked] = useState(false);
  const [error, setError] = useState('');
  const [dirty, setDirty] = useState(false);
  const [pathDialog, setPathDialog] = useState(null);
  const editRevision = useRef(0);
  const saveInFlight = useRef(false);
  const publishInFlight = useRef(false);

  useEffect(() => {
    let live = true;
    async function load() {
      try {
        if (initialDraftId) {
          const d = await api('Script.DraftInfo', { id: initialDraftId });
          if (!live) return;
          setForm({ scriptId: d.scriptId, baseVersion: d.baseVersion, name: d.name,
            bizCode: d.bizCode, entry: d.entry, capabilities: d.capabilities, descr: d.descr });
          setFiles(d.files);
          setSelected(d.entry);
          setDirty(false);
          setBase(d.scriptId ? await loadPublished(d.scriptId, d.baseVersion) : []);
        } else if (script) {
          const info = await api('Script.Info', { id: script.id });
          const oldFiles = await Promise.all(info.files.map(async (f) => {
            const value = await api('Script.File', { id: script.id, version: info.version, path: f.path });
            return { path: f.path, content: value.content };
          }));
          if (!live) return;
          setForm({ scriptId: script.id, baseVersion: info.version, name: script.name,
            bizCode: script.bizCode, entry: script.entry, capabilities: script.capabilities || [], descr: script.descr || '' });
          setFiles(oldFiles);
          setBase(oldFiles);
          setSelected(script.entry);
          setDirty(false);
        } else {
          setForm({ scriptId: 0, baseVersion: 0, name: '', bizCode: '', entry: 'app.py',
            capabilities: [], descr: '' });
          setFiles(TEMPLATE);
          setBase([]);
          setDirty(true);
        }
      } catch (e) { if (live) setError(e.message); }
    }
    load();
    return () => { live = false; };
  }, [initialDraftId, script]);

  async function loadPublished(id, version) {
    const info = await api('Script.Info', { id, version });
    return Promise.all(info.files.map(async (f) => {
      const value = await api('Script.File', { id, version, path: f.path });
      return { path: f.path, content: value.content };
    }));
  }

  const markDirty = () => { editRevision.current += 1; setDirty(true); };
  const change = (key, value) => {
    if (publishInFlight.current) return;
    setForm((f) => ({ ...f, [key]: value })); markDirty();
  };
  const changeFile = (content) => {
    if (publishInFlight.current) return;
    const next = filesRef.current.map((f) => f.path === selected ? { ...f, content } : f);
    filesRef.current = next; setFiles(next);
    markDirty();
  };
  const commitVisual = ({ path, expectedCode, code, metadata }) => {
    if (publishInFlight.current) return false;
    try {
      const current = filesRef.current;
      if (current.find((file) => file.path === path)?.content !== expectedCode) throw new Error('源码已变化，命令修改未应用；请重新转换。');
      const graphPath = visualPath(path);
      let next = current.filter((file) => file.path !== graphPath)
        .map((file) => file.path === path && code !== undefined ? { ...file, content: code } : file);
      if (metadata) next.push({ path: graphPath, content: JSON.stringify(metadata) });
      validateProjectFiles(next);
      if (code !== undefined || metadata === null) setError('');
      if (JSON.stringify(next) === JSON.stringify(current)) return true;
      filesRef.current = next; setFiles(next); markDirty(); return true;
    } catch (failure) { setError(failure.message); return false; }
  };
  const validate = (forPublish = false, snapshot = filesRef.current) => {
    const files = snapshot;
    try { validateProjectFiles(files); } catch (failure) { return failure.message; }
    if (forPublish && pendingVisualFiles(files).length) return '存在尚未应用或无效的命令草稿；请应用到代码，或保留代码并清除命令草稿后再发布。';
    if (!/^[A-Za-z0-9_\-]{2,64}$/.test(form.name)) return '包标识需为 2-64 位字母、数字、下划线或横线';
    if (!form.bizCode) return '请选择业务';
    if (!validPath(form.entry) || form.entry.length > 128) return '入口文件路径无效或超过 128 位';
    if (forPublish && (!form.entry.endsWith('.py') || form.entry.includes('/'))) {
      return '入口必须是项目根目录下的 .py 文件';
    }
    const entryFile = files.find((f) => f.path === form.entry);
    if (forPublish && !entryFile) return `缺少入口文件 ${form.entry}`;
    if (forPublish && !/^\s*TaskClass\s*=/m.test(entryFile.content)
      && !/^\s*class\s+TaskClass\b/m.test(entryFile.content)) {
      return '入口文件须定义或导出 TaskClass';
    }
    if (files.length > 100) return '文件数不能超过 100';
    if (files.some((f) => !validPath(f.path))) return '文件路径不合法';
    if (hasPathConflict(files.map((f) => f.path))) return '文件与文件夹路径冲突';
    return '';
  };
  const payload = () => ({ id: draftId, scriptId: form.scriptId, baseVersion: form.baseVersion,
    name: form.name, bizCode: form.bizCode, entry: form.entry,
    capabilities: form.capabilities.join(',') || 'none', descr: form.descr, filesJson: JSON.stringify(filesRef.current) });
  const persistDraft = async () => {
    if (saveInFlight.current) return 0;
    if (!flushVisual()) return 0;
    const issue = validate();
    if (issue) { setError(issue); setSettingsOpen(true); return 0; }
    const revision = editRevision.current;
    const snapshot = payload();
    saveInFlight.current = true;
    setBusy(true); setError('');
    try {
      const result = await api('Script.DraftSave', snapshot, { post: true });
      setDraftId(result.id);
      if (editRevision.current === revision) setDirty(false);
      onSaved();
      return result.id;
    } catch (e) { setError(e.message); return 0; }
    finally { saveInFlight.current = false; setBusy(false); }
  };
  const saveDraft = () => publishInFlight.current ? 0 : persistDraft();
  const publish = async () => {
    if (saveInFlight.current || publishInFlight.current) return;
    if (!flushVisual()) return;
    const issue = validate(true);
    if (issue) { setError(issue); setSettingsOpen(true); return; }
    publishInFlight.current = true;
    setPublishLocked(true);
    try {
      const id = await persistDraft();
      if (!id) return;
      setBusy(true);
      await api('Script.DraftPublish', { id, remark }, { post: true });
      onSaved(); onClose();
    } catch (e) { setError(e.message); }
    finally { publishInFlight.current = false; setPublishLocked(false); setBusy(false); }
  };
  const currentFolder = selectedFolder !== null ? selectedFolder : selected.includes('/')
    ? selected.slice(0, selected.lastIndexOf('/')) : '';
  const openPathDialog = (mode) => {
    if (publishInFlight.current) return;
    const prefix = currentFolder ? `${currentFolder}/` : '';
    setPathDialog({ mode, target: selectedFolder !== null ? selectedFolder : selected,
      value: mode === 'newFile' || mode === 'newFolder' ? prefix
        : selectedFolder !== null ? selectedFolder : selected });
  };
  const pathError = (message) => setPathDialog((current) => ({ ...current, error: message }));
  const applyPath = () => {
    if (!pathDialog || publishInFlight.current) return;
    if (!flushVisual()) return;
    const files = filesRef.current;
    const { mode, target } = pathDialog;
    const path = pathDialog.value.trim().replace(/\\/g, '/');
    if (!validPath(path)) { pathError('路径只能包含字母、数字、下划线、横线、点和斜杠'); return; }
    if (path.startsWith(VISUAL_PREFIX) || path === VISUAL_PREFIX.slice(0, -1)) { pathError('_visual 目录用于自动保存命令编辑数据，请使用其它路径。'); return; }
    if ((mode === 'renameFile' || mode === 'renameFolder') && path === target) { setPathDialog(null); return; }
    if (mode === 'newFile' || mode === 'newFolder') {
      const filePath = mode === 'newFolder' ? `${path}/__init__.py` : path;
      if (!validPath(filePath) || files.length >= 100
        || hasPathConflict([...files.map((f) => f.path), filePath])
        || mode === 'newFolder' && files.some((f) => f.path.startsWith(`${path}/`))) {
        pathError('路径已存在、无效，或文件数已达到 100 个'); return;
      }
      setFiles((current) => [...current, { path: filePath, content: '' }]);
      setSelected(filePath); setSelectedFolder(null);
    } else if (mode === 'renameFile') {
      if (/\.py$/i.test(target) && !/\.py$/i.test(path) && files.some((file) => file.path === visualPath(target))) {
        pathError('请先保留代码并清除命令编辑数据，再修改 Python 文件扩展名。'); return;
      }
      if (hasPathConflict(files.map((f) => f.path === target ? path : f.path))) {
        pathError('目标文件路径已存在或与文件夹冲突'); return;
      }
      const renamed = files.map((f) => f.path === target ? { ...f, path }
        : f.path === visualPath(target) ? { ...f, path: visualPath(path) } : f);
      try { validateProjectFiles(renamed); } catch (failure) { pathError(failure.message); return; }
      setFiles(renamed);
      if (form.entry === target) change('entry', path);
      setSelected(path); setSelectedFolder(null);
    } else {
      if (!target || path.startsWith(`${target}/`) || files.some((f) =>
        !f.path.startsWith(`${target}/`) && f.path.startsWith(`${path}/`))) {
        pathError('目标文件夹已存在，或不能移动到自身内部'); return;
      }
      const renamed = files.map((f) => f.path.startsWith(`${target}/`)
        ? { ...f, path: `${path}${f.path.slice(target.length)}` }
        : f.path.startsWith(`${VISUAL_PREFIX}${target}/`) ? { ...f, path: `${VISUAL_PREFIX}${path}${f.path.slice(VISUAL_PREFIX.length + target.length)}` } : f);
      if (renamed.some((f) => !validPath(f.path)) || hasPathConflict(renamed.map((f) => f.path))) {
        pathError('重命名后文件路径无效或重复'); return;
      }
      setFiles(renamed);
      if (selected.startsWith(`${target}/`)) setSelected(`${path}${selected.slice(target.length)}`);
      if (form.entry.startsWith(`${target}/`)) change('entry', `${path}${form.entry.slice(target.length)}`);
      setSelectedFolder(path);
    }
    markDirty(); setPathDialog(null);
  };
  const removeTarget = async () => {
    if (publishInFlight.current) return;
    if (!flushVisual()) return;
    const files = filesRef.current;
    if (selectedFolder === '') return;
    const paths = selectedFolder !== null ? files.filter((f) => f.path.startsWith(`${selectedFolder}/`)).map((f) => f.path)
      : selected ? [selected] : [];
    if (!paths.length) return;
    if (paths.includes(form.entry)) { setError('请先更换入口文件'); return; }
    if (selectedFolder !== null && !(await confirm({ title: '删除文件夹',
      content: `删除「${selectedFolder}」及其中 ${paths.length} 个文件？保存草稿后生效。`,
      danger: true, confirmText: '删除文件夹' }))) return;
    if (publishInFlight.current) return;
    const removing = new Set([...paths, ...paths.map(visualPath)]);
    const remaining = files.filter((f) => !removing.has(f.path));
    setFiles(remaining);
    if (removing.has(selected)) setSelected(remaining.find((file) => !isPairedVisualFile(file, remaining))?.path || '');
    setSelectedFolder(null); markDirty();
  };
  const importZip = async (file) => {
    if (!file || saveInFlight.current || publishInFlight.current) return;
    if (!flushVisual()) return;
    if (file.size > 4 * 1024 * 1024) { setError('ZIP 超过 4MB'); return; }
    if (!(await confirm({ title: '导入 ZIP', content: '导入会覆盖当前草稿的全部文件，包括已保存的内容。建议先导出 ZIP 备份。',
      danger: true, confirmText: '覆盖草稿' }))) return;
    if (saveInFlight.current || publishInFlight.current) return;
    const issue = form.name && form.bizCode ? '' : '请先填写包标识与业务';
    if (issue) { setError(issue); return; }
    publishInFlight.current = true;
    setPublishLocked(true);
    setBusy(true); setError('');
    try {
      const bytes = new Uint8Array(await file.arrayBuffer());
      let binary = '';
      for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
      const result = await api('Script.DraftSave', { ...payload(), filesJson: '', zipB64: btoa(binary) }, { post: true });
      const d = await api('Script.DraftInfo', { id: result.id });
      setDraftId(result.id); setFiles(d.files); setSelected(d.entry); setSelectedFolder(null);
      setDirty(false); onSaved();
    } catch (e) { setError(e.message); }
    finally { publishInFlight.current = false; setPublishLocked(false); setBusy(false); }
  };
  const selectedFile = files.find((f) => f.path === selected);
  const old = new Map((base || []).map((f) => [f.path, f.content]));
  const changes = files.filter((f) => !old.has(f.path) || old.get(f.path) !== f.content)
    .map((f) => `${old.has(f.path) ? '修改' : '新增'} ${f.path}`);
  for (const path of old.keys()) if (!files.some((f) => f.path === path)) changes.push(`删除 ${path}`);
  const changedPaths = new Set(files.filter((f) => !old.has(f.path) || old.get(f.path) !== f.content)
    .map((f) => f.path));
  const requestClose = async () => {
    if (saveInFlight.current || publishInFlight.current) return;
    const revision = editRevision.current;
    if (!flushVisual()) return;
    if ((dirty || editRevision.current !== revision) && !(await confirm({ title: '关闭脚本编辑器', content: '当前有未保存的修改，确定放弃并关闭？',
      danger: true, confirmText: '放弃修改' }))) return;
    if (saveInFlight.current || publishInFlight.current) return;
    onClose();
  };

  return <Dialog open fullScreen onClose={requestClose}>
    {deviceDebugOpen && <DeviceDebugDialog onClose={() => setDeviceDebugOpen(false)} />}
    <Box sx={{ minHeight: 58, px: 1.5, py: 0.5, display: 'flex', alignItems: 'center', gap: 1, flexWrap: 'wrap',
      borderBottom: 1, borderColor: 'divider', flexShrink: 0 }}>
      <Tooltip title="关闭编辑器"><span><IconButton onClick={requestClose} disabled={busy}
        aria-label="关闭编辑器"><CloseIcon /></IconButton></span></Tooltip>
      <Typography variant="subtitle1" noWrap sx={{ fontWeight: 700, minWidth: 0 }}>
        {form?.name || '新建脚本项目'}{draftId ? ` · 草稿 #${draftId}` : ''}
      </Typography>
      <Box sx={{ flex: 1 }} />
      <Button size="small" aria-expanded={showFiles} onClick={() => setTreeOpen(!showFiles)}>文件</Button>
      <Button size="small" onClick={() => setDeviceDebugOpen(true)}>从设备取控件</Button>
      <Button size="small" variant={showDocs ? 'outlined' : 'text'} aria-expanded={showDocs}
        onClick={() => setDocsOpen(!showDocs)}>内置命令</Button>
      <Button size="small" startIcon={<SettingsIcon />} variant={settingsOpen ? 'contained' : 'text'}
        onClick={() => setSettingsOpen((open) => !open)}>项目设置</Button>
      <Button component="label" size="small" disabled={!form || busy}>导入 ZIP<input hidden type="file" accept=".zip"
        onChange={(e) => { importZip(e.target.files?.[0]); e.target.value = ''; }} /></Button>
      <Button size="small" disabled={!form} onClick={() => { if (flushVisual()) downloadProjectZip(filesRef.current, form.name); }}>导出 ZIP</Button>
      <Button size="small" disabled={!form || busy || publishLocked} onClick={saveDraft}>保存草稿</Button>
      <Button size="small" variant="contained" disabled={!form || busy || publishLocked} onClick={publish}>发布版本</Button>
    </Box>
    <DialogContent sx={{ p: 0, flex: 1, minHeight: 0, overflow: 'hidden', display: 'flex', flexDirection: 'column' }}>
      {error && <Alert severity="error" onClose={() => setError('')} sx={{ flexShrink: 0 }}>{error}</Alert>}
      {!form ? <Box sx={{ p: 3 }}>加载中…</Box> : <>
        {settingsOpen && <Box sx={{ px: 2, py: 1.5, maxHeight: '42vh', overflowY: 'auto', flexShrink: 0,
          borderBottom: 1, borderColor: 'divider', bgcolor: 'background.default' }}>
          <Stack spacing={1.5}>
            <Stack direction={{ xs: 'column', md: 'row' }} spacing={1.5}>
              <TextField size="small" label="包标识" value={form.name} disabled={publishLocked}
                onChange={(e) => change('name', e.target.value)} fullWidth />
              <TextField size="small" select label="业务" value={form.bizCode} disabled={publishLocked}
                onChange={(e) => change('bizCode', e.target.value)} fullWidth>
                {bizs.map((b) => <MenuItem key={b.code} value={b.code}>{b.code}（{b.name}）</MenuItem>)}
              </TextField>
              <TextField size="small" label="入口文件" value={form.entry} disabled={publishLocked}
                onChange={(e) => change('entry', e.target.value)} fullWidth />
            </Stack>
            <Stack direction={{ xs: 'column', md: 'row' }} spacing={1.5} sx={{ alignItems: { md: 'center' } }}>
              <TextField size="small" label="说明" value={form.descr} disabled={publishLocked}
                onChange={(e) => change('descr', e.target.value)} fullWidth />
              {CAPS.map((cap) => <FormControlLabel key={cap} label={cap === 'hook' ? 'HOOK' : '无障碍'}
                sx={{ flexShrink: 0, whiteSpace: 'nowrap', mr: 0 }}
                control={<Checkbox disabled={publishLocked} checked={form.capabilities.includes(cap)} onChange={() => change('capabilities',
                  form.capabilities.includes(cap) ? form.capabilities.filter((c) => c !== cap) : [...form.capabilities, cap])} />} />)}
              <TextField size="small" label="发布备注" value={remark} disabled={publishLocked}
                onChange={(e) => setRemark(e.target.value)} sx={{ minWidth: 200 }} />
            </Stack>
            <Box component="details">
              <Typography component="summary" variant="body2" sx={{ cursor: 'pointer' }}>
                发布预览 · {changes.length} 处文件变化
              </Typography>
              <Typography variant="body2" sx={{ whiteSpace: 'pre-wrap', mt: 1 }}>{changes.join('\n') || '文件无变化'}
                {`\n入口：${form.entry} · 能力：${form.capabilities.join(', ') || '无'}`}</Typography>
              <Typography variant="caption" color="text.secondary">
                发布前检查入口、文件路径和大小；安卓页面与 HOOK 的实际行为仍需在测试设备验证。
              </Typography>
            </Box>
          </Stack>
        </Box>}
        <Box sx={{ flex: 1, minHeight: 0, minWidth: 0, display: 'flex' }}>
          {showFiles && <Box sx={{ width: { xs: 150, sm: 230, xl: 270 }, flexShrink: 0, display: 'flex', flexDirection: 'column',
            borderRight: 1, borderColor: 'divider', bgcolor: 'background.default', minHeight: 0 }}>
            <Box sx={{ px: 1, py: 0.6, display: 'flex', flexWrap: 'wrap', alignItems: 'center', borderBottom: 1, borderColor: 'divider' }}>
              <Typography variant="subtitle2" sx={{ pl: 0.7, flex: 1 }}>文件</Typography>
              <Tooltip title="新建文件"><span><IconButton size="small" aria-label="新建文件"
                disabled={publishLocked} onClick={() => openPathDialog('newFile')}>
                <NoteAddIcon fontSize="small" /></IconButton></span></Tooltip>
              <Tooltip title="新建文件夹"><span><IconButton size="small" aria-label="新建文件夹"
                disabled={publishLocked} onClick={() => openPathDialog('newFolder')}>
                <CreateNewFolderIcon fontSize="small" /></IconButton></span></Tooltip>
              <Tooltip title="重命名"><span><IconButton size="small" aria-label="重命名"
                disabled={publishLocked || selectedFolder === '' || selectedFolder === null && !selectedFile}
                onClick={() => openPathDialog(selectedFolder !== null ? 'renameFolder' : 'renameFile')}>
                <DriveFileRenameOutlineIcon fontSize="small" /></IconButton></span></Tooltip>
              <Tooltip title="删除"><span><IconButton size="small" aria-label="删除文件或文件夹" color="error"
                disabled={publishLocked || selectedFolder === '' || selectedFolder === null && !selectedFile} onClick={removeTarget}>
                <DeleteOutlineIcon fontSize="small" /></IconButton></span></Tooltip>
            </Box>
            <ScriptFileTree files={files.filter((file) => !isPairedVisualFile(file, files))} entry={form.entry} selectedFile={selected} selectedFolder={selectedFolder}
              changedPaths={changedPaths} onSelectFile={(path) => { if (flushVisual()) { setSelected(path); setSelectedFolder(null); } }}
              onSelectFolder={setSelectedFolder} />
          </Box>}
          <Box sx={{ flex: 1, minWidth: 0, minHeight: 0, display: 'flex', flexDirection: 'column' }}>
            {selectedFile ? <ScriptEditorPane key={selected} path={selected} value={selectedFile.content} files={files}
              onChange={changeFile} onSave={saveDraft} readOnly={publishLocked} onVisualCommit={commitVisual} registerVisualFlush={registerVisualFlush} />
              : <Box sx={{ flex: 1, display: 'grid', placeItems: 'center' }}>左侧选择文件开始编辑</Box>}
            {selectedFile && old.get(selected) !== selectedFile.content && <Box component="details"
              sx={{ borderTop: 1, borderColor: 'divider', px: 1.5, py: 0.7, maxHeight: '28vh', overflowY: 'auto' }}>
              <Typography component="summary" variant="body2" sx={{ cursor: 'pointer' }}>
                对比 {selected} 的已发布内容与草稿内容
              </Typography>
              <Stack direction="row" spacing={1} sx={{ mt: 1 }}>
                {[['已发布', old.get(selected) ?? '（新文件）'], ['草稿', selectedFile.content]].map(([label, content]) =>
                  <Box key={label} sx={{ flex: 1, minWidth: 0 }}>
                    <Typography variant="caption">{label}</Typography>
                    <Box component="pre" sx={{ maxHeight: 180, overflow: 'auto', whiteSpace: 'pre-wrap', fontSize: 12,
                      p: 1, bgcolor: 'action.hover' }}>{content}</Box>
                  </Box>)}
              </Stack>
            </Box>}
          </Box>
          <ScriptCommandDocs open={showDocs} docked={dockDocs} onClose={() => setDocsOpen(false)} />
        </Box>
        <Box sx={{ px: 2, py: 0.5, borderTop: 1, borderColor: 'divider', display: 'flex', gap: 2,
          flexShrink: 0, bgcolor: 'background.default' }}>
          <Typography variant="caption">{files.length} 个文件{files.some((file) => isPairedVisualFile(file, files))
            ? `（含 ${files.filter((file) => isPairedVisualFile(file, files)).length} 份命令编辑数据）` : ''}</Typography>
          <Typography variant="caption">{changes.length} 处文件变化</Typography>
          <Typography variant="caption" color={dirty ? 'warning.main' : 'text.secondary'}>
            {dirty ? '有未保存修改' : draftId ? '草稿已保存' : '尚未保存'}
          </Typography>
        </Box>
      </>}
    </DialogContent>
    <Dialog open={!!pathDialog} onClose={() => setPathDialog(null)} fullWidth maxWidth="xs">
      <DialogTitle>{({ newFile: '新建文件', newFolder: '新建文件夹', renameFile: '重命名文件',
        renameFolder: '重命名文件夹' })[pathDialog?.mode]}</DialogTitle>
      <DialogContent>
        {pathDialog?.error && <Alert severity="error" sx={{ mb: 1 }}>{pathDialog.error}</Alert>}
        <TextField autoFocus fullWidth label={pathDialog?.mode?.endsWith('Folder')
          ? '项目内文件夹路径，例如 pages/detail' : '项目内文件路径，例如 pages/detail.py'} sx={{ mt: 1 }}
          value={pathDialog?.value || ''} onChange={(e) => setPathDialog((d) => ({ ...d, value: e.target.value }))}
          onKeyDown={(e) => { if (e.key === 'Enter') applyPath(); }} />
        {pathDialog?.mode === 'newFolder' && <Typography variant="caption" color="text.secondary">
          新文件夹会自动生成 __init__.py，以便作为 Python 包保存。
        </Typography>}
      </DialogContent>
      <DialogActions>
        <Button onClick={() => setPathDialog(null)}>取消</Button>
        <Button variant="contained" onClick={applyPath}>确定</Button>
      </DialogActions>
    </Dialog>
  </Dialog>;
}
