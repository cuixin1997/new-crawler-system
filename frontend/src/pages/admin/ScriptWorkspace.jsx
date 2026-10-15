import { lazy, Suspense, useEffect, useState } from 'react';
import {
  Alert, Box, Button, Checkbox, Dialog, DialogActions, DialogContent, DialogTitle,
  FormControlLabel, IconButton, MenuItem, Stack, TextField, Tooltip, Typography,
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

const ScriptCodeEditor = lazy(() => import('./ScriptCodeEditor.jsx'));

const TEMPLATE = [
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
  const sorted = [...paths].sort();
  return sorted.some((path, index) => sorted[index + 1] === path || sorted[index + 1]?.startsWith(`${path}/`));
};

export default function ScriptWorkspace({ draftId: initialDraftId = 0, script = null, bizs, onClose, onSaved }) {
  const confirm = useConfirm();
  const [draftId, setDraftId] = useState(initialDraftId);
  const [base, setBase] = useState(null);
  const [form, setForm] = useState(null);
  const [files, setFiles] = useState([]);
  const [selected, setSelected] = useState('app.py');
  const [selectedFolder, setSelectedFolder] = useState(null);
  const [settingsOpen, setSettingsOpen] = useState(!initialDraftId && !script);
  const [remark, setRemark] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [dirty, setDirty] = useState(false);
  const [pathDialog, setPathDialog] = useState(null);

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

  const change = (key, value) => { setForm((f) => ({ ...f, [key]: value })); setDirty(true); };
  const changeFile = (content) => {
    setFiles((current) => current.map((f) => f.path === selected ? { ...f, content } : f));
    setDirty(true);
  };
  const validate = (forPublish = false) => {
    if (!/^[A-Za-z0-9_\-]{2,64}$/.test(form.name)) return '包标识需为 2-64 位字母、数字、下划线或横线';
    if (!form.bizCode) return '请选择业务';
    if (forPublish && !files.some((f) => f.path === form.entry)) return `缺少入口文件 ${form.entry}`;
    if (files.length > 100) return '文件数不能超过 100';
    if (files.some((f) => !validPath(f.path))) return '文件路径不合法';
    if (hasPathConflict(files.map((f) => f.path))) return '文件与文件夹路径冲突';
    return '';
  };
  const payload = () => ({ id: draftId, scriptId: form.scriptId, baseVersion: form.baseVersion,
    name: form.name, bizCode: form.bizCode, entry: form.entry,
    capabilities: form.capabilities.join(',') || 'none', descr: form.descr, filesJson: JSON.stringify(files) });
  const saveDraft = async () => {
    if (busy) return 0;
    const issue = validate();
    if (issue) { setError(issue); setSettingsOpen(true); return 0; }
    setBusy(true); setError('');
    try {
      const result = await api('Script.DraftSave', payload(), { post: true });
      setDraftId(result.id); setDirty(false); onSaved();
      return result.id;
    } catch (e) { setError(e.message); return 0; }
    finally { setBusy(false); }
  };
  const publish = async () => {
    const issue = validate(true);
    if (issue) { setError(issue); setSettingsOpen(true); return; }
    const id = await saveDraft();
    if (!id) return;
    setBusy(true);
    try {
      await api('Script.DraftPublish', { id, remark }, { post: true });
      onSaved(); onClose();
    } catch (e) { setError(e.message); }
    finally { setBusy(false); }
  };
  const currentFolder = selectedFolder !== null ? selectedFolder : selected.includes('/')
    ? selected.slice(0, selected.lastIndexOf('/')) : '';
  const openPathDialog = (mode) => {
    const prefix = currentFolder ? `${currentFolder}/` : '';
    setPathDialog({ mode, target: selectedFolder !== null ? selectedFolder : selected,
      value: mode === 'newFile' || mode === 'newFolder' ? prefix
        : selectedFolder !== null ? selectedFolder : selected });
  };
  const pathError = (message) => setPathDialog((current) => ({ ...current, error: message }));
  const applyPath = () => {
    if (!pathDialog) return;
    const { mode, target } = pathDialog;
    const path = pathDialog.value.trim().replace(/\\/g, '/');
    if (!validPath(path)) { pathError('路径只能包含字母、数字、下划线、横线、点和斜杠'); return; }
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
      if (hasPathConflict(files.map((f) => f.path === target ? path : f.path))) {
        pathError('目标文件路径已存在或与文件夹冲突'); return;
      }
      setFiles((current) => current.map((f) => f.path === target ? { ...f, path } : f));
      if (form.entry === target) change('entry', path);
      setSelected(path); setSelectedFolder(null);
    } else {
      if (!target || path.startsWith(`${target}/`) || files.some((f) =>
        !f.path.startsWith(`${target}/`) && f.path.startsWith(`${path}/`))) {
        pathError('目标文件夹已存在，或不能移动到自身内部'); return;
      }
      const renamed = files.map((f) => f.path.startsWith(`${target}/`)
        ? { ...f, path: `${path}${f.path.slice(target.length)}` } : f);
      if (renamed.some((f) => !validPath(f.path)) || hasPathConflict(renamed.map((f) => f.path))) {
        pathError('重命名后文件路径无效或重复'); return;
      }
      setFiles(renamed);
      if (selected.startsWith(`${target}/`)) setSelected(`${path}${selected.slice(target.length)}`);
      if (form.entry.startsWith(`${target}/`)) change('entry', `${path}${form.entry.slice(target.length)}`);
      setSelectedFolder(path);
    }
    setDirty(true); setPathDialog(null);
  };
  const removeTarget = async () => {
    if (selectedFolder === '') return;
    const paths = selectedFolder !== null ? files.filter((f) => f.path.startsWith(`${selectedFolder}/`)).map((f) => f.path)
      : selected ? [selected] : [];
    if (!paths.length) return;
    if (paths.includes(form.entry)) { setError('请先更换入口文件'); return; }
    if (selectedFolder !== null && !(await confirm({ title: '删除文件夹',
      content: `删除「${selectedFolder}」及其中 ${paths.length} 个文件？保存草稿后生效。`,
      danger: true, confirmText: '删除文件夹' }))) return;
    const removing = new Set(paths);
    const remaining = files.filter((f) => !removing.has(f.path));
    setFiles(remaining);
    if (removing.has(selected)) setSelected(remaining[0]?.path || '');
    setSelectedFolder(null); setDirty(true);
  };
  const importZip = async (file) => {
    if (!file) return;
    if (file.size > 4 * 1024 * 1024) { setError('ZIP 超过 4MB'); return; }
    if (dirty && !(await confirm({ title: '导入 ZIP', content: '导入会覆盖当前草稿文件，未保存的修改将丢失。',
      danger: true, confirmText: '覆盖草稿' }))) return;
    const issue = form.name && form.bizCode ? '' : '请先填写包标识与业务';
    if (issue) { setError(issue); return; }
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
    finally { setBusy(false); }
  };
  const selectedFile = files.find((f) => f.path === selected);
  const old = new Map((base || []).map((f) => [f.path, f.content]));
  const changes = files.filter((f) => !old.has(f.path) || old.get(f.path) !== f.content)
    .map((f) => `${old.has(f.path) ? '修改' : '新增'} ${f.path}`);
  for (const path of old.keys()) if (!files.some((f) => f.path === path)) changes.push(`删除 ${path}`);
  const changedPaths = new Set(files.filter((f) => !old.has(f.path) || old.get(f.path) !== f.content)
    .map((f) => f.path));
  const requestClose = async () => {
    if (dirty && !(await confirm({ title: '关闭脚本编辑器', content: '当前有未保存的修改，确定放弃并关闭？',
      danger: true, confirmText: '放弃修改' }))) return;
    onClose();
  };

  return <Dialog open fullScreen onClose={requestClose}>
    <Box sx={{ minHeight: 58, px: 1.5, display: 'flex', alignItems: 'center', gap: 1,
      borderBottom: 1, borderColor: 'divider', flexShrink: 0 }}>
      <Tooltip title="关闭编辑器"><IconButton onClick={requestClose} aria-label="关闭编辑器"><CloseIcon /></IconButton></Tooltip>
      <Typography variant="subtitle1" noWrap sx={{ fontWeight: 700, minWidth: 0 }}>
        {form?.name || '新建脚本项目'}{draftId ? ` · 草稿 #${draftId}` : ''}
      </Typography>
      <Box sx={{ flex: 1 }} />
      <Button size="small" startIcon={<SettingsIcon />} variant={settingsOpen ? 'contained' : 'text'}
        onClick={() => setSettingsOpen((open) => !open)}>项目设置</Button>
      <Button component="label" size="small" disabled={!form || busy}>导入 ZIP<input hidden type="file" accept=".zip"
        onChange={(e) => { importZip(e.target.files?.[0]); e.target.value = ''; }} /></Button>
      <Button size="small" disabled={!form} onClick={() => downloadProjectZip(files, form.name)}>导出 ZIP</Button>
      <Button size="small" disabled={!form || busy} onClick={saveDraft}>保存草稿</Button>
      <Button size="small" variant="contained" disabled={!form || busy} onClick={publish}>发布版本</Button>
    </Box>
    <DialogContent sx={{ p: 0, flex: 1, minHeight: 0, overflow: 'hidden', display: 'flex', flexDirection: 'column' }}>
      {error && <Alert severity="error" onClose={() => setError('')} sx={{ flexShrink: 0 }}>{error}</Alert>}
      {!form ? <Box sx={{ p: 3 }}>加载中…</Box> : <>
        {settingsOpen && <Box sx={{ px: 2, py: 1.5, maxHeight: '42vh', overflowY: 'auto', flexShrink: 0,
          borderBottom: 1, borderColor: 'divider', bgcolor: 'background.default' }}>
          <Stack spacing={1.5}>
            <Stack direction={{ xs: 'column', md: 'row' }} spacing={1.5}>
              <TextField size="small" label="包标识" value={form.name} onChange={(e) => change('name', e.target.value)} fullWidth />
              <TextField size="small" select label="业务" value={form.bizCode} onChange={(e) => change('bizCode', e.target.value)} fullWidth>
                {bizs.map((b) => <MenuItem key={b.code} value={b.code}>{b.code}（{b.name}）</MenuItem>)}
              </TextField>
              <TextField size="small" label="入口文件" value={form.entry} onChange={(e) => change('entry', e.target.value)} fullWidth />
            </Stack>
            <Stack direction={{ xs: 'column', md: 'row' }} spacing={1.5} sx={{ alignItems: { md: 'center' } }}>
              <TextField size="small" label="说明" value={form.descr} onChange={(e) => change('descr', e.target.value)} fullWidth />
              {CAPS.map((cap) => <FormControlLabel key={cap} label={cap === 'hook' ? 'HOOK' : '无障碍'}
                sx={{ flexShrink: 0, whiteSpace: 'nowrap', mr: 0 }}
                control={<Checkbox checked={form.capabilities.includes(cap)} onChange={() => change('capabilities',
                  form.capabilities.includes(cap) ? form.capabilities.filter((c) => c !== cap) : [...form.capabilities, cap])} />} />)}
              <TextField size="small" label="发布备注" value={remark} onChange={(e) => setRemark(e.target.value)} sx={{ minWidth: 200 }} />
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
          <Box sx={{ width: { xs: 200, sm: 270 }, flexShrink: 0, display: 'flex', flexDirection: 'column',
            borderRight: 1, borderColor: 'divider', bgcolor: 'background.default', minHeight: 0 }}>
            <Box sx={{ px: 1, py: 0.6, display: 'flex', alignItems: 'center', borderBottom: 1, borderColor: 'divider' }}>
              <Typography variant="subtitle2" sx={{ pl: 0.7, flex: 1 }}>文件</Typography>
              <Tooltip title="新建文件"><IconButton size="small" aria-label="新建文件" onClick={() => openPathDialog('newFile')}>
                <NoteAddIcon fontSize="small" /></IconButton></Tooltip>
              <Tooltip title="新建文件夹"><IconButton size="small" aria-label="新建文件夹" onClick={() => openPathDialog('newFolder')}>
                <CreateNewFolderIcon fontSize="small" /></IconButton></Tooltip>
              <Tooltip title="重命名"><span><IconButton size="small" aria-label="重命名"
                disabled={selectedFolder === '' || selectedFolder === null && !selected}
                onClick={() => openPathDialog(selectedFolder !== null ? 'renameFolder' : 'renameFile')}>
                <DriveFileRenameOutlineIcon fontSize="small" /></IconButton></span></Tooltip>
              <Tooltip title="删除"><span><IconButton size="small" aria-label="删除文件或文件夹" color="error"
                disabled={selectedFolder === '' || selectedFolder === null && !selected} onClick={removeTarget}>
                <DeleteOutlineIcon fontSize="small" /></IconButton></span></Tooltip>
            </Box>
            <ScriptFileTree files={files} entry={form.entry} selectedFile={selected} selectedFolder={selectedFolder}
              changedPaths={changedPaths} onSelectFile={(path) => { setSelected(path); setSelectedFolder(null); }}
              onSelectFolder={setSelectedFolder} />
          </Box>
          <Box sx={{ flex: 1, minWidth: 0, minHeight: 0, display: 'flex', flexDirection: 'column' }}>
            {selectedFile ? <Suspense fallback={<Box sx={{ flex: 1, p: 2 }}>正在加载代码编辑器…</Box>}>
              <ScriptCodeEditor path={selected} value={selectedFile.content} files={files}
                onChange={changeFile} onSave={saveDraft} />
            </Suspense> : <Box sx={{ flex: 1, display: 'grid', placeItems: 'center' }}>左侧选择文件开始编辑</Box>}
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
        </Box>
        <Box sx={{ px: 2, py: 0.5, borderTop: 1, borderColor: 'divider', display: 'flex', gap: 2,
          flexShrink: 0, bgcolor: 'background.default' }}>
          <Typography variant="caption">{files.length} 个文件</Typography>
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
