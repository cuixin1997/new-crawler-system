import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Box, Button, List, ListItemButton, TextField, MenuItem, Typography } from '@mui/material';
import { useConfirm } from '../../feedback.jsx';
import ScriptCommandForm from './ScriptCommandForm.jsx';
import { commandLibrary, createCommand, describeCommand, commandSummary, branchKeys, workspaceToList, listToWorkspace, findLine, editList } from './scriptCommandList.js';
import { listPythonTargets, pythonToWorkspace, workspaceToPython, replaceTargetBody, visualPath, readVisualMetadata } from './visualPython.js';

const branchLabels = { DO: '执行内容', ELSE: '否则', EXCEPT: '发生异常', FINALLY: '最后执行' };
const parserVersion = 2;

export default function ScriptCommandEditor({ path, value, files, readOnly, onCommit, registerFlush }) {
  const confirm = useConfirm();
  const live = useRef({ value, files, onCommit }); live.current = { value, files, onCommit };
  const listRef = useRef([]), baseRef = useRef(''), formFlushRef = useRef(null), loadedRef = useRef(false);
  const [items, setItems] = useState([]), [error, setError] = useState(''), [pending, setPending] = useState(false);
  const [legacyExpressions, setLegacyExpressions] = useState(false);
  const [selection, setSelection] = useState({ id: '', branch: '' }), [form, setForm] = useState(null), [revision, setRevision] = useState(0);
  const [search, setSearch] = useState(''), [libraryOpen, setLibraryOpen] = useState(false);
  const parsed = useMemo(() => { try { return { targets: listPythonTargets(value) }; } catch (failure) { return { targets: [], error: failure.message }; } }, [value]);
  const [targetId, setTargetId] = useState(() => ['run', 'collect', 'initialize'].map((name) => parsed.targets.find((target) => target.name === name)?.id).find(Boolean) || parsed.targets[0]?.id || '');
  const target = parsed.targets.find((item) => item.id === targetId);
  const stale = loadedRef.current && (!target || target.body !== baseRef.current);
  const canEdit = !readOnly && loadedRef.current && !stale;
  const library = commandLibrary(target?.receiver || 'self');
  const registerFormFlush = useCallback((fn) => { formFlushRef.current = fn; }, []);
  const flush = () => !formFlushRef.current || formFlushRef.current();
  const flushRef = useRef(flush); flushRef.current = flush;
  useEffect(() => { registerFlush?.(() => flushRef.current()); return () => registerFlush?.(null); }, [registerFlush]);
  function metadata() { return readVisualMetadata(live.current.files.find((file) => file.path === visualPath(path))?.content); }
  useEffect(() => {
    loadedRef.current = false; listRef.current = []; setItems([]); setForm(null); setSelection({ id: '', branch: '' }); setPending(false); setError(''); setLegacyExpressions(false);
    try {
      if (!targetId) return;
      const current = listPythonTargets(live.current.value).find((item) => item.id === targetId);
      if (!current) throw new Error('代码中找不到此函数，请选择其它函数或切换 Python 代码。');
      const stored = metadata().targets[targetId];
      if (stored && typeof stored.baseBody !== 'string') throw new Error('旧草稿缺少源码基线，请保留代码并清除命令草稿。');
      const workspace = stored?.workspace || pythonToWorkspace(live.current.value, targetId).workspace;
      const next = workspaceToList(workspace);
      function hasLegacyExpression(block) {
        return block?.type === 'py_expression' && !block.fields?.REASON
          || Object.values(block?.inputs || {}).some((input) => hasLegacyExpression(input.block || input.shadow))
          || !!block?.next && hasLegacyExpression(block.next.block || block.next.shadow);
      }
      setLegacyExpressions(!!stored && stored.parserVersion !== parserVersion && workspace.blocks.blocks.some(hasLegacyExpression));
      baseRef.current = stored ? stored.baseBody : current.body;
      listRef.current = next; loadedRef.current = true; setItems(next); setPending(!!stored?.pending);
    } catch (failure) { setError(failure.message); }
    // Rebuild only on explicit conversion; never replace a list with stale source while editing.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [path, targetId, revision]);

  function commit(next) {
    if (readOnly || !loadedRef.current) return false;
    try {
      const workspace = listToWorkspace(next), generated = workspaceToPython(workspace);
      const replaced = replaceTargetBody(live.current.value, targetId, baseRef.current, generated);
      const meta = metadata();
      meta.targets[targetId] = { baseBody: replaced.body, generated, workspace, pending: false, parserVersion: legacyExpressions ? 1 : parserVersion };
      if (!live.current.onCommit({ path, expectedCode: live.current.value, code: replaced.code, metadata: meta })) return false;
      // Parent state updates are synchronous through refs; keep our source fresh before another flush in the same event.
      live.current = { ...live.current, value: replaced.code,
        files: live.current.files.filter((file) => file.path !== visualPath(path)).concat({ path: visualPath(path), content: JSON.stringify(meta) }) };
      baseRef.current = replaced.body; listRef.current = next; setItems(next); setPending(false); setError(''); return true;
    } catch (failure) { setError(failure.message); return false; }
  }
  function accept(block) {
    const next = editList(listRef.current, { type: form?.existing ? 'update' : 'insert', id: form?.existing ? form.id : selection.id,
      branch: form?.existing ? '' : selection.branch, block });
    if (!commit(next.items)) return false;
    setSelection({ id: next.id, branch: '' });
    // Keep the parameter form mounted during automatic flushes so click targets remain stable.
    if (!form?.existing) setForm({ key: next.id, id: next.id, existing: true, block });
    return true;
  }
  function select(id, branch = '') {
    if (!flush()) return;
    setError(''); setSelection({ id, branch });
    if (branch) setForm(null);
    else { const found = findLine(listRef.current, id); setForm(found ? { key: `${id}-${Date.now()}`, id, existing: true, block: found.item.block } : null); }
  }
  function choose(command) {
    if (!flush()) return;
    setError(''); setForm({ key: `new-${command.id}-${Date.now()}`, existing: false, block: createCommand(command.id, target?.receiver) });
    setLibraryOpen(false);
  }
  function action(type, offset) {
    if (!canEdit || !selection.id || selection.branch || !flush()) return;
    const next = editList(listRef.current, { type, id: selection.id, offset });
    if (!commit(next.items)) return;
    setSelection({ id: next.id, branch: '' });
    const found = findLine(next.items, next.id);
    setForm(found ? { key: `${next.id}-${Date.now()}`, id: next.id, existing: true, block: found.item.block } : null);
  }
  async function rebuild() {
    if (readOnly) return;
    if ((pending || form) && !(await confirm({ title: '从 Python 重新读取', content: '将使用当前 Python 重新生成此函数的命令列表。尚未插入的参数和旧的未应用草稿会被放弃。', confirmText: '重新读取' }))) return;
    try {
      const converted = pythonToWorkspace(live.current.value, targetId), meta = metadata();
      meta.targets[targetId] = { baseBody: converted.target.body, generated: workspaceToPython(converted.workspace), workspace: converted.workspace, pending: false, parserVersion };
      if (live.current.onCommit({ path, expectedCode: live.current.value, metadata: meta })) setRevision((number) => number + 1);
    } catch (failure) { setError(failure.message); }
  }
  async function clear() {
    if (readOnly || !(await confirm({ title: '保留 Python 并清除命令草稿', content: '清除此文件的编辑辅助数据和旧的未应用草稿，Python 源码保留。', confirmText: '保留代码并清除' }))) return;
    if (live.current.onCommit({ path, expectedCode: live.current.value, metadata: null })) setRevision((number) => number + 1);
  }
  const selected = findLine(items, selection.id);
  let number = 0;
  const rows = (list, depth = 0) => list.map((item) => {
    const line = ++number, title = describeCommand(item.block).title, branches = branchKeys(item.block);
    return <Box key={item.id}>
      <ListItemButton component="div" role="button" aria-label={`第 ${line} 行 ${title}`} selected={selection.id === item.id && !selection.branch}
        onClick={() => select(item.id)} sx={{ pl: 1 + depth * 2, py: 0.85, borderBottom: 1, borderColor: 'divider', alignItems: 'flex-start', gap: 1 }}>
        <Typography variant="caption" color="text.secondary" sx={{ minWidth: 24, pt: 0.2 }}>{line}</Typography>
        <Box sx={{ minWidth: 0 }}><Typography variant="body2" fontWeight={500}>{title}</Typography>
          <Typography variant="caption" color="text.secondary" sx={{ display: 'block', whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>{commandSummary(item.block)}</Typography></Box>
      </ListItemButton>
      {branches.map((key) => <Box key={key} sx={{ borderLeft: 2, borderColor: 'divider', ml: 2 + depth * 2 }}>
        <ListItemButton component="div" role="button" aria-label={`在${title}的${branchLabels[key]}中添加命令`}
          selected={selection.id === item.id && selection.branch === key} onClick={() => select(item.id, key)} sx={{ py: 0.5 }}>
          <Typography variant="caption" color="primary">＋ 在此添加：{branchLabels[key]}</Typography>
        </ListItemButton>
        {rows(item.branches[key] || [], depth + 1)}
      </Box>)}
      {!!branches.length && <Typography variant="caption" color="text.secondary" sx={{ display: 'block', pl: 5 + depth * 2, py: 0.4, bgcolor: 'action.hover' }}>
        {item.block.type === 'py_if' ? '判断结束' : item.block.type === 'py_try' ? '异常处理结束' : '循环结束'}
      </Typography>}
    </Box>;
  });
  return <Box sx={{ display: 'flex', flexDirection: 'column', minWidth: 0, minHeight: 0, flex: 1 }}>
    <Box sx={{ display: 'flex', flexWrap: 'wrap', gap: 1, alignItems: 'center', p: 1, borderBottom: 1, borderColor: 'divider' }}>
      <TextField select size="small" label="编辑函数" value={target ? targetId : ''} sx={{ minWidth: 150, flex: 1 }}
        onChange={(event) => { if (flush()) setTargetId(event.target.value); }}>
        {parsed.targets.map((item) => <MenuItem key={item.id} value={item.id}>{item.id}</MenuItem>)}
      </TextField>
      <Button size="small" onClick={rebuild} disabled={readOnly || !target}>从 Python 读取</Button>
      <Box component="details"><Typography component="summary" variant="caption" sx={{ cursor: 'pointer' }}>更多</Typography><Button size="small" onClick={clear} disabled={readOnly}>保留代码并清除草稿</Button></Box>
    </Box>
    {(parsed.error || error) && <Alert severity="warning" sx={{ py: 0 }}>{parsed.error || error}</Alert>}
    {legacyExpressions && !stale && <Alert severity="info" sx={{ py: 0 }} action={<Button size="small" disabled={readOnly} onClick={rebuild}>重新识别</Button>}>
      此列表使用旧版识别结果。重新识别可展开常用 Python 操作；尚未应用的草稿会先提示确认。
    </Alert>}
    {!parsed.error && !parsed.targets.length && <Alert severity="info">当前文件没有可编辑的多行函数，请切换 Python 代码编辑。</Alert>}
    {stale && <Alert severity="warning">Python 已修改，请点击“从 Python 读取”刷新命令列表。</Alert>}
    {pending && !stale && <Alert severity="info">已恢复旧的未应用草稿。<Button size="small" disabled={!canEdit} onClick={() => commit(listRef.current)}>应用到 Python</Button></Alert>}
    <Box sx={{ display: 'flex', flex: 1, minHeight: 0, minWidth: 0, flexDirection: 'column', overflow: 'auto', '@container scriptpane (min-width: 760px)': { flexDirection: 'row', overflow: 'hidden' } }}>
      <Box sx={{ width: '100%', flexShrink: 0, borderRight: 1, borderColor: 'divider', display: libraryOpen ? 'block' : 'none', maxHeight: 240, overflow: 'auto',
        '@container scriptpane (min-width: 760px)': { display: 'block', width: 160, maxHeight: 'none' } }}>
        <TextField size="small" label="搜索命令" value={search} onChange={(event) => setSearch(event.target.value)} sx={{ m: 1, width: 'calc(100% - 16px)' }} />
        {library.map((group) => {
          const commands = group.commands.filter((command) => `${command.title} ${command.name || ''} ${command.description || ''}`.toLowerCase().includes(search.toLowerCase()));
          return commands.length ? <Box component="details" open={!!search || group.id === 'flow'} key={group.id}>
            <Typography component="summary" variant="body2" sx={{ p: 1, cursor: 'pointer', fontWeight: 600 }}>{group.title}</Typography>
            <List dense disablePadding>{commands.map((command) => <ListItemButton key={command.id} disabled={!canEdit} onClick={() => choose(command)} sx={{ py: 0.7, pl: 2 }}>
              <Typography variant="body2">{command.title}</Typography></ListItemButton>)}</List>
          </Box> : null;
        })}
        {search && !library.some((group) => group.commands.some((command) => `${command.title} ${command.name || ''} ${command.description || ''}`.toLowerCase().includes(search.toLowerCase()))) && <Typography variant="caption" sx={{ p: 1 }}>没有匹配的命令</Typography>}
      </Box>
      <Box sx={{ flex: 1, minWidth: 0, minHeight: 160, display: 'flex', flexDirection: 'column' }}>
        <Box sx={{ display: 'flex', flexWrap: 'wrap', gap: 0.2, p: 0.5, borderBottom: 1, borderColor: 'divider' }}>
          <Button size="small" onClick={() => setLibraryOpen(!libraryOpen)} sx={{ '@container scriptpane (min-width: 760px)': { display: 'none' } }}>选择命令</Button>
          <Button size="small" onClick={() => select('')}>末尾插入</Button>
          <Button size="small" disabled={!canEdit || !selected || !!selection.branch || selected.index === 0} onClick={() => action('move', -1)}>上移</Button>
          <Button size="small" disabled={!canEdit || !selected || !!selection.branch || selected.index === selected.siblings.length - 1} onClick={() => action('move', 1)}>下移</Button>
          <Button size="small" disabled={!canEdit || !selected || !!selection.branch} onClick={() => action('duplicate')}>复制</Button>
          <Button size="small" color="error" disabled={!canEdit || !selected || !!selection.branch} onClick={() => action('delete')}>删除</Button>
        </Box>
        <Typography variant="caption" color="text.secondary" sx={{ px: 1, py: 0.5 }}>选命令 → 填参数 → 插入。修改自动同步到 Python。</Typography>
        <List disablePadding aria-label="脚本命令列表" sx={{ flex: 1, overflow: 'auto' }}>{rows(items)}
          {!items.length && <Typography variant="body2" color="text.secondary" sx={{ p: 2 }}>从命令栏选择第一条命令。</Typography>}
        </List>
      </Box>
      <Box aria-label="命令参数" sx={{ flexShrink: 0, width: '100%', minWidth: 0, borderTop: 1, borderColor: 'divider', overflow: 'auto',
        '@container scriptpane (min-width: 760px)': { width: 320, borderTop: 0, borderLeft: 1 } }}>
        {form ? <ScriptCommandForm key={form.key} initial={form.block} existing={form.existing} readOnly={!canEdit} onAccept={accept} onError={setError}
          registerFlush={registerFormFlush} onCancel={() => { setForm(null); setError(''); }} />
          : <Box sx={{ p: 2 }}><Typography variant="body2">命令参数</Typography><Typography variant="body2" color="text.secondary" sx={{ mt: 1 }}>
            {selection.branch ? `新命令将插入“${branchLabels[selection.branch]}”内部。` : selection.id ? '选择命令后，将插入当前行的后面。' : '选择左侧命令，在这里填写参数；点击中间已有命令可以修改。'}
          </Typography></Box>}
      </Box>
    </Box>
  </Box>;
}
