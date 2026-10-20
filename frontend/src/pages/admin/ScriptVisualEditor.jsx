import { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Box, Button, MenuItem, Stack, TextField, Typography } from '@mui/material';
import { useConfirm } from '../../feedback.jsx';
import { Blockly, registerVisualBlocks, visualToolbox } from './visualBlocks.js';
import { listPythonTargets, pythonToWorkspace, workspaceToPython, validateWorkspace, replaceTargetBody,
  visualPath, readVisualMetadata } from './visualPython.js';

registerVisualBlocks();

export default function ScriptVisualEditor({ path, value, files, readOnly, onCommit, registerFlush }) {
  const confirm = useConfirm();
  const hostRef = useRef(null), workspaceRef = useRef(null), liveRef = useRef({ value, files, onCommit });
  liveRef.current = { value, files, onCommit };
  const savedRef = useRef(null), baseRef = useRef(''), originalRef = useRef(''), pendingRef = useRef(false), flushRef = useRef(() => true);
  const [error, setError] = useState(''), [preview, setPreview] = useState(''), [pending, setPending] = useState(false), [revision, setRevision] = useState(0);
  const parsed = useMemo(() => { try { return { targets: listPythonTargets(value) }; } catch (failure) { return { targets: [], error: failure.message }; } }, [value]);
  const [targetId, setTargetId] = useState(() => ['run', 'collect', 'initialize'].map((name) => parsed.targets.find((target) => target.name === name)?.id).find(Boolean) || parsed.targets[0]?.id || '');
  const target = parsed.targets.find((item) => item.id === targetId);
  const stale = !!workspaceRef.current && (!target || target.body !== baseRef.current);

  function metadata() {
    const file = liveRef.current.files.find((item) => item.path === visualPath(path));
    return readVisualMetadata(file?.content);
  }
  function snapshot(finalize = false) {
    const workspace = workspaceRef.current;
    if (!workspace || readOnly) return true;
    try {
      if (finalize) Blockly.hideChaff();
      const state = Blockly.serialization.workspaces.save(workspace);
      validateWorkspace(state);
      let generated = '', generationError = '';
      try { generated = workspaceToPython(state); } catch (failure) { generationError = failure.message; }
      const changed = pendingRef.current || !!generationError || generated !== originalRef.current;
      const record = { baseBody: baseRef.current, generated, workspace: state, pending: changed };
      const meta = metadata(); meta.targets[targetId] = record;
      // Merely opening a visual view must not create or rewrite project files.
      if (JSON.stringify(record) === savedRef.current) return true;
      const committed = liveRef.current.onCommit({ path, expectedCode: liveRef.current.value, metadata: meta });
      if (!committed) return false;
      savedRef.current = JSON.stringify(record); pendingRef.current = changed;
      setPending(changed); setPreview(generated); setError(generationError);
      return true;
    } catch (failure) { setError(failure.message); return false; }
  }
  flushRef.current = () => snapshot(true);
  useEffect(() => { registerFlush?.(() => flushRef.current()); return () => registerFlush?.(null); }, [registerFlush]);

  useEffect(() => {
    if (!targetId || !hostRef.current) return;
    let workspace, observer, listener, active = true;
    try {
      const current = listPythonTargets(liveRef.current.value).find((item) => item.id === targetId);
      if (!current) throw new Error('当前代码找不到所选函数，请选择其它函数或继续代码编辑。');
      const stored = metadata().targets[targetId];
      const converted = stored ? { workspace: validateWorkspace(stored.workspace) } : pythonToWorkspace(liveRef.current.value, targetId);
      baseRef.current = stored ? stored.baseBody : current.body;
      if (typeof baseRef.current !== 'string') throw new Error('图形元数据缺少源码基线，不能应用。');
      originalRef.current = stored?.generated ?? workspaceToPython(converted.workspace);
      pendingRef.current = !!stored?.pending;
      setPending(pendingRef.current); setError(''); setPreview(originalRef.current);
      workspace = Blockly.inject(hostRef.current, { toolbox: readOnly ? undefined : visualToolbox(current.receiver),
        readOnly, renderer: 'zelos', media: `${import.meta.env.BASE_URL}blockly-media/`,
        trashcan: !readOnly, disable: false, grid: { spacing: 24, length: 2, colour: '#d7e0eb', snap: true },
        zoom: { controls: true, wheel: false, startScale: 0.8, maxScale: 1.5, minScale: 0.3, scaleSpeed: 1.15 },
        move: { scrollbars: true, drag: true, wheel: true }, sounds: false });
      Blockly.serialization.workspaces.load(converted.workspace, workspace);
      workspaceRef.current = workspace;
      const normalized = Blockly.serialization.workspaces.save(workspace);
      savedRef.current = JSON.stringify({ baseBody: baseRef.current, generated: originalRef.current, workspace: normalized, pending: pendingRef.current });
      listener = (event) => {
        if (!active || event.isUiEvent || event.type === Blockly.Events.FINISHED_LOADING || event.type === Blockly.Events.VIEWPORT_CHANGE) return;
        snapshot();
      };
      workspace.addChangeListener(listener);
      observer = new ResizeObserver(() => { if (active) Blockly.svgResize(workspace); });
      observer.observe(hostRef.current);
      Blockly.svgResize(workspace);
    } catch (failure) { setError(failure.message); }
    return () => { active = false; observer?.disconnect(); if (listener) workspace?.removeChangeListener(listener);
      workspaceRef.current = null; workspace?.dispose(); };
    // Source changes intentionally do not reload an older graph over current edits.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [path, targetId, readOnly, revision]);

  async function rebuild() {
    if (readOnly) return;
    if (pendingRef.current && !(await confirm({ title: '重新生成积木', content: '将放弃此函数尚未应用的图形改动，按当前 Python 代码重新生成。其它函数和源码保持原样。', confirmText: '从代码重新生成' }))) return;
    try {
      const converted = pythonToWorkspace(liveRef.current.value, targetId);
      const generated = workspaceToPython(converted.workspace), meta = metadata();
      meta.targets[targetId] = { baseBody: converted.target.body, generated, workspace: converted.workspace, pending: false };
      if (liveRef.current.onCommit({ path, expectedCode: liveRef.current.value, metadata: meta })) setRevision((number) => number + 1);
    } catch (failure) { setError(failure.message); }
  }
  function apply() {
    if (readOnly || !workspaceRef.current) return;
    try {
      Blockly.hideChaff();
      const state = Blockly.serialization.workspaces.save(workspaceRef.current), generated = workspaceToPython(state);
      const replaced = replaceTargetBody(liveRef.current.value, targetId, baseRef.current, generated), meta = metadata();
      const record = { baseBody: replaced.body, generated, workspace: state, pending: false };
      meta.targets[targetId] = record;
      if (!liveRef.current.onCommit({ path, expectedCode: liveRef.current.value, code: replaced.code, metadata: meta })) return;
      baseRef.current = replaced.body; originalRef.current = generated; pendingRef.current = false; savedRef.current = JSON.stringify(record);
      setPending(false); setPreview(generated); setError('');
    } catch (failure) { setError(failure.message); }
  }
  async function clearMetadata() {
    if (readOnly || !(await confirm({ title: '保留代码并清除图形草稿', content: '只清除此文件保存的图形布局和未应用改动，Python 代码不会修改。之后可以重新转换。', confirmText: '保留代码，清除图形' }))) return;
    if (liveRef.current.onCommit({ path, expectedCode: liveRef.current.value, metadata: null })) {
      pendingRef.current = false; setPending(false); setRevision((number) => number + 1);
    }
  }

  return <Box sx={{ display: 'flex', flexDirection: 'column', flex: 1, minHeight: 0, minWidth: 0 }}>
    <Stack direction="row" useFlexGap spacing={1} sx={{ p: 1, flexWrap: 'wrap', alignItems: 'center', borderBottom: 1, borderColor: 'divider' }}>
      <TextField size="small" select label="图形编辑的函数" value={target ? targetId : ''} disabled={readOnly}
        onChange={(event) => { if (snapshot(true)) setTargetId(event.target.value); }} sx={{ minWidth: 180, flex: 1 }}>
        {parsed.targets.map((item) => <MenuItem key={item.id} value={item.id}>{item.id}</MenuItem>)}
      </TextField>
      <Button size="small" onClick={rebuild} disabled={readOnly || !target}>代码转图形</Button>
      <Button size="small" variant="contained" onClick={apply} disabled={readOnly || !target || stale || !workspaceRef.current}>应用到代码</Button>
      <Button size="small" onClick={clearMetadata} disabled={readOnly}>保留代码，清除图形</Button>
    </Stack>
    <Typography variant="caption" sx={{ px: 1, py: 0.4 }} color="text.secondary">
      拖动左侧积木并连接到入口。可将命令的结果接入“设置变量”或条件输入；图形修改后点击“应用到代码”，只替换所选函数体。
    </Typography>
    {(parsed.error || error) && <Alert severity="warning" sx={{ py: 0 }}>{parsed.error || error}</Alert>}
    {!parsed.error && !parsed.targets.length && <Alert severity="info">当前文件没有可编辑的多行函数。请在代码中定义 run / collect / initialize 等函数；其它代码保持原样。</Alert>}
    {stale && <Alert severity="warning">当前代码已变化；旧图形暂停应用。点击“代码转图形”重新转换，或继续使用代码。</Alert>}
    {pending && !stale && <Alert severity="info" sx={{ py: 0 }}>图形改动尚未应用到 Python。可以保存草稿；发布前须应用，或保留代码并清除图形草稿。</Alert>}
    <Box ref={hostRef} aria-label="图形编程工作区" sx={{ flex: 1, minHeight: 160, minWidth: 0, position: 'relative',
      '& > .blocklySvg': { position: 'absolute', inset: 0 }, '& .blocklyToolbox': { fontFamily: 'inherit' } }} />
    <Box component="details" sx={{ borderTop: 1, borderColor: 'divider', px: 1, maxHeight: '30%', overflow: 'auto' }}>
      <Typography component="summary" variant="caption" sx={{ cursor: 'pointer', py: 0.5 }}>自动生成的 Python 预览{pending ? '（待应用）' : ''}</Typography>
      <Box component="pre" sx={{ fontSize: 12, whiteSpace: 'pre-wrap', my: 0.5 }}>{preview || '积木连接完整后显示预览'}</Box>
    </Box>
  </Box>;
}
