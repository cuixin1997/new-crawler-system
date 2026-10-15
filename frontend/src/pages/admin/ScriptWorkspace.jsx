import { lazy, Suspense, useEffect, useState } from 'react';
import {
  Alert, Box, Button, Checkbox, Dialog, DialogActions, DialogContent, DialogTitle,
  FormControlLabel, MenuItem, Stack, TextField, Typography,
} from '@mui/material';
import { api } from '../../api.js';
import { downloadProjectZip } from './scriptZip.js';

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

export default function ScriptWorkspace({ draftId: initialDraftId = 0, script = null, bizs, onClose, onSaved }) {
  const [draftId, setDraftId] = useState(initialDraftId);
  const [base, setBase] = useState(null);
  const [form, setForm] = useState(null);
  const [files, setFiles] = useState([]);
  const [selected, setSelected] = useState('app.py');
  const [remark, setRemark] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [saved, setSaved] = useState(false);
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
        } else {
          setForm({ scriptId: 0, baseVersion: 0, name: '', bizCode: '', entry: 'app.py',
            capabilities: [], descr: '' });
          setFiles(TEMPLATE);
          setBase([]);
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

  const change = (key, value) => { setForm((f) => ({ ...f, [key]: value })); setSaved(false); };
  const changeFile = (content) => {
    setFiles((current) => current.map((f) => f.path === selected ? { ...f, content } : f));
    setSaved(false);
  };
  const validate = (forPublish = false) => {
    if (!/^[A-Za-z0-9_\-]{2,64}$/.test(form.name)) return '包标识需为 2-64 位字母、数字、下划线或横线';
    if (!form.bizCode) return '请选择业务';
    if (forPublish && !files.some((f) => f.path === form.entry)) return `缺少入口文件 ${form.entry}`;
    if (files.length > 100) return '文件数不能超过 100';
    if (files.some((f) => !PATH.test(f.path) || f.path.split('/').some((p) => !p || p === '.' || p === '..'))) return '文件路径不合法';
    return '';
  };
  const payload = () => ({ id: draftId, scriptId: form.scriptId, baseVersion: form.baseVersion,
    name: form.name, bizCode: form.bizCode, entry: form.entry,
    capabilities: form.capabilities.join(',') || 'none', descr: form.descr, filesJson: JSON.stringify(files) });
  const saveDraft = async () => {
    const issue = validate();
    if (issue) { setError(issue); return 0; }
    setBusy(true); setError('');
    try {
      const result = await api('Script.DraftSave', payload(), { post: true });
      setDraftId(result.id); setSaved(true); onSaved();
      return result.id;
    } catch (e) { setError(e.message); return 0; }
    finally { setBusy(false); }
  };
  const publish = async () => {
    const issue = validate(true);
    if (issue) { setError(issue); return; }
    const id = await saveDraft();
    if (!id) return;
    setBusy(true);
    try {
      await api('Script.DraftPublish', { id, remark }, { post: true });
      onSaved(); onClose();
    } catch (e) { setError(e.message); }
    finally { setBusy(false); }
  };
  const applyPath = () => {
    const path = pathDialog.value.trim();
    if (pathDialog.mode === 'rename' && path === selected) { setPathDialog(null); return; }
    if (!PATH.test(path) || path.split('/').some((p) => !p || p === '.' || p === '..') || files.some((f) => f.path === path)) {
      setPathDialog((d) => ({ ...d, error: '文件路径无效或已存在' })); return;
    }
    if (pathDialog.mode === 'new') {
      setFiles((current) => [...current, { path, content: '' }]);
    } else {
      setFiles((current) => current.map((f) => f.path === selected ? { ...f, path } : f));
      if (form.entry === selected) change('entry', path);
    }
    setSelected(path); setSaved(false); setPathDialog(null);
  };
  const removeFile = () => {
    if (selected === form.entry) { setError('请先更换入口文件'); return; }
    setFiles((current) => current.filter((f) => f.path !== selected));
    setSelected(files.find((f) => f.path !== selected)?.path || ''); setSaved(false);
  };
  const importZip = async (file) => {
    if (!file) return;
    if (file.size > 4 * 1024 * 1024) { setError('ZIP 超过 4MB'); return; }
    const issue = form.name && form.bizCode ? '' : '请先填写包标识与业务';
    if (issue) { setError(issue); return; }
    setBusy(true); setError('');
    try {
      const bytes = new Uint8Array(await file.arrayBuffer());
      let binary = '';
      for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
      const result = await api('Script.DraftSave', { ...payload(), filesJson: '', zipB64: btoa(binary) }, { post: true });
      const d = await api('Script.DraftInfo', { id: result.id });
      setDraftId(result.id); setFiles(d.files); setSelected(d.entry); setSaved(true); onSaved();
    } catch (e) { setError(e.message); }
    finally { setBusy(false); }
  };
  const selectedFile = files.find((f) => f.path === selected);
  const old = new Map((base || []).map((f) => [f.path, f.content]));
  const changes = files.filter((f) => !old.has(f.path) || old.get(f.path) !== f.content)
    .map((f) => `${old.has(f.path) ? '修改' : '新增'} ${f.path}`);
  for (const path of old.keys()) if (!files.some((f) => f.path === path)) changes.push(`删除 ${path}`);

  return <Dialog open onClose={onClose} fullWidth maxWidth="xl">
    <DialogTitle>{form?.scriptId ? `编辑脚本项目：${form.name}` : '新建脚本项目'}{draftId ? ` · 草稿 #${draftId}` : ''}</DialogTitle>
    <DialogContent>
      {error && <Alert severity="error" sx={{ mb: 2 }} onClose={() => setError('')}>{error}</Alert>}
      {!form ? <Typography>加载中…</Typography> : <Stack spacing={2}>
        <Stack direction="row" spacing={2}>
          <TextField label="包标识" value={form.name} onChange={(e) => change('name', e.target.value)} fullWidth />
          <TextField select label="业务" value={form.bizCode} onChange={(e) => change('bizCode', e.target.value)} fullWidth>
            {bizs.map((b) => <MenuItem key={b.code} value={b.code}>{b.code}（{b.name}）</MenuItem>)}
          </TextField>
          <TextField label="入口文件" value={form.entry} onChange={(e) => change('entry', e.target.value)} fullWidth />
        </Stack>
        <Stack direction="row" spacing={2} alignItems="center">
          <TextField label="说明" value={form.descr} onChange={(e) => change('descr', e.target.value)} fullWidth />
          {CAPS.map((cap) => <FormControlLabel key={cap} label={cap === 'hook' ? 'HOOK' : '无障碍'}
            control={<Checkbox checked={form.capabilities.includes(cap)} onChange={() => change('capabilities',
              form.capabilities.includes(cap) ? form.capabilities.filter((c) => c !== cap) : [...form.capabilities, cap])} />} />)}
        </Stack>
        <Stack direction="row" spacing={2} sx={{ minHeight: '52vh' }}>
          <Box sx={{ width: 250, border: 1, borderColor: 'divider', borderRadius: 1, p: 1, overflow: 'auto' }}>
            <Stack direction="row" spacing={0.5} sx={{ mb: 1 }}>
              <Button size="small" onClick={() => setPathDialog({ mode: 'new', value: '' })}>新建</Button>
              <Button size="small" disabled={!selectedFile}
                onClick={() => setPathDialog({ mode: 'rename', value: selected })}>改名</Button>
              <Button size="small" color="error" disabled={!selectedFile} onClick={removeFile}>删除</Button>
            </Stack>
            {[...files].sort((a, b) => a.path.localeCompare(b.path)).map((f) =>
              <Button key={f.path} fullWidth size="small" sx={{ justifyContent: 'flex-start', textTransform: 'none' }}
                variant={selected === f.path ? 'contained' : 'text'} onClick={() => setSelected(f.path)}>{f.path}</Button>)}
          </Box>
          {selectedFile ? <Suspense fallback={<Box sx={{ flex: 1, p: 2 }}>正在加载代码编辑器…</Box>}>
            <ScriptCodeEditor path={selected} value={selectedFile.content} files={files}
              onChange={changeFile} onSave={saveDraft} />
          </Suspense> : <Box sx={{ flex: 1, p: 2 }}>左侧选择文件开始编辑</Box>}
        </Stack>
        {selectedFile && old.get(selected) !== selectedFile.content && <Box component="details"
          sx={{ border: 1, borderColor: 'divider', borderRadius: 1, p: 1 }}>
          <Typography component="summary" variant="body2" sx={{ cursor: 'pointer' }}>
            对比 {selected} 的已发布内容与草稿内容
          </Typography>
          <Stack direction="row" spacing={1} sx={{ mt: 1 }}>
            {[['已发布', old.get(selected) ?? '（新文件）'], ['草稿', selectedFile.content]].map(([label, content]) =>
              <Box key={label} sx={{ flex: 1, minWidth: 0 }}>
                <Typography variant="caption">{label}</Typography>
                <Box component="pre" sx={{ maxHeight: 240, overflow: 'auto', whiteSpace: 'pre-wrap', fontSize: 12,
                  p: 1, bgcolor: 'action.hover' }}>{content}</Box>
              </Box>)}
          </Stack>
        </Box>}
        <Stack direction="row" spacing={2} alignItems="center">
          <Button component="label" variant="outlined">导入 ZIP 覆盖草稿<input hidden type="file" accept=".zip"
            onChange={(e) => { importZip(e.target.files?.[0]); e.target.value = ''; }} /></Button>
          <Button variant="outlined" onClick={() => downloadProjectZip(files, form.name)}>导出 ZIP</Button>
          <Typography variant="body2" color="text.secondary">{files.length} 个文件 · {changes.length} 处文件变化 · {saved ? '已保存草稿' : '有未保存修改'}</Typography>
        </Stack>
        <Box sx={{ border: 1, borderColor: 'divider', borderRadius: 1, p: 1 }}>
          <Typography variant="subtitle2">发布预览</Typography>
          <Typography variant="body2" sx={{ whiteSpace: 'pre-wrap' }}>{changes.join('\n') || '文件无变化'}
            {base && `\n入口：${form.entry} · 能力：${form.capabilities.join(', ') || '无'}`}</Typography>
        </Box>
        <TextField label="发布备注" value={remark} onChange={(e) => setRemark(e.target.value)} />
        <Alert severity="info">发布前检查入口、文件路径和大小；安卓页面与 HOOK 的实际行为仍需在测试设备验证。</Alert>
      </Stack>}
    </DialogContent>
    <DialogActions>
      <Button onClick={onClose}>关闭</Button>
      <Button disabled={!form || busy} onClick={saveDraft}>保存草稿</Button>
      <Button variant="contained" disabled={!form || busy} onClick={publish}>发布完整版本</Button>
    </DialogActions>
    <Dialog open={!!pathDialog} onClose={() => setPathDialog(null)} fullWidth maxWidth="xs">
      <DialogTitle>{pathDialog?.mode === 'new' ? '新建文件' : '重命名文件'}</DialogTitle>
      <DialogContent>
        {pathDialog?.error && <Alert severity="error" sx={{ mb: 1 }}>{pathDialog.error}</Alert>}
        <TextField autoFocus fullWidth label="项目内路径，例如 pages/detail.py" sx={{ mt: 1 }}
          value={pathDialog?.value || ''} onChange={(e) => setPathDialog((d) => ({ ...d, value: e.target.value }))}
          onKeyDown={(e) => { if (e.key === 'Enter') applyPath(); }} />
      </DialogContent>
      <DialogActions>
        <Button onClick={() => setPathDialog(null)}>取消</Button>
        <Button variant="contained" onClick={applyPath}>确定</Button>
      </DialogActions>
    </Dialog>
  </Dialog>;
}
