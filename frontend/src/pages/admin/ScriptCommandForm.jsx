import { useEffect, useRef, useState } from 'react';
import { Alert, Box, Button, Checkbox, FormControlLabel, MenuItem, Stack, TextField, Typography } from '@mui/material';
import { parameterLabels } from './scriptCommandLabels.js';
import { describeCommand, inputBlock, setInput, defaultValue, branchKeys } from './scriptCommandList.js';
import ScriptExpressionField from './ScriptExpressionField.jsx';

export default function ScriptCommandForm({ initial, existing, readOnly, onAccept, onCancel, registerFlush, onError }) {
  const [block, setBlock] = useState(() => structuredClone(initial));
  const stateRef = useRef(block), errorsRef = useRef({}), dirtyRef = useRef(false);
  const [error, setError] = useState('');
  const { command, call, title, result } = describeCommand(block);
  function change(mutator, key = '', errorMessage = '') {
    const next = structuredClone(stateRef.current); mutator(next);
    if (key) { if (errorMessage) errorsRef.current[key] = errorMessage; else delete errorsRef.current[key]; }
    stateRef.current = next; dirtyRef.current = true; setBlock(next); setError('');
  }
  function submit() {
    try {
      if (readOnly) return true;
      const failure = Object.values(errorsRef.current)[0]; if (failure) throw new Error(failure);
      if (!onAccept(stateRef.current)) return false;
      dirtyRef.current = false; return true;
    } catch (failure) { setError(failure.message); onError(failure.message); return false; }
  }
  const flushRef = useRef(null);
  flushRef.current = () => {
    if (!dirtyRef.current) return true;
    if (existing) return submit();
    const message = '参数尚未插入，请点击“插入命令”或“取消”。'; setError(message); onError(message); return false;
  };
  useEffect(() => { registerFlush(() => flushRef.current()); return () => registerFlush(null); }, [registerFlush]);
  const fields = block.fields || {};
  const field = (key, label, options) => <TextField size="small" fullWidth label={label} value={fields[key] || ''} disabled={readOnly}
    select={!!options} onChange={(event) => change((next) => { next.fields ||= {}; next.fields[key] = event.target.value; })}>
    {options?.map((option) => <MenuItem key={option} value={option}>{option}</MenuItem>)}
  </TextField>;
  const value = (key, label, optional = false, fallback, description, owner = false) => <ScriptExpressionField key={`${command?.id || block.type}-${key}`} label={label}
    block={inputBlock(owner ? call : block, key)} optional={optional} fallback={fallback} description={description} disabled={readOnly}
    onChange={(nextValue, failure) => change((next) => { if (!failure) setInput(owner ? describeCommand(next).call : next, key, nextValue); }, key, failure)} />;
  return <Box sx={{ p: 1.5, minWidth: 0 }}>
    <Typography fontWeight={600} sx={{ mb: 1 }}>{existing ? '修改命令' : '插入命令'} · {title}</Typography>
    {error && <Alert severity="warning" sx={{ mb: 1 }}>{error}</Alert>}
    <Stack spacing={1}>
      {command ? <>
        {command.parameters.map((parameter, index) => value(`ARG${index}`, parameterLabels[parameter.name] || parameter.name,
          parameter.label.includes('='), defaultValue(parameter), parameter.description, true))}
        <TextField size="small" label="结果保存到变量（可留空）" value={result} disabled={readOnly} helperText="例如 result；后续命令可选择“变量 / 表达式”使用它。"
          onChange={(event) => change((next) => {
            const current = describeCommand(next).call;
            next.type = event.target.value ? 'py_assign' : 'py_execute';
            next.fields = event.target.value ? { NAME: event.target.value } : {};
            next.inputs = { VALUE: { block: current } };
          })} />
        <Box component="details"><Typography component="summary" variant="caption" sx={{ cursor: 'pointer' }}>命令说明与示例</Typography>
          <Typography variant="body2" sx={{ mt: 1 }}>{command.description}</Typography>
          <Typography variant="caption" sx={{ display: 'block', mt: 0.7 }}>{command.notes}</Typography>
          <Box component="pre" sx={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', fontSize: 12 }}>{command.example}</Box>
        </Box>
      </> : <>
        {['py_assign', 'py_update', 'py_for'].includes(block.type) && field('NAME', block.type === 'py_for' ? '循环变量' : '变量名')}
        {block.type === 'py_update' && field('OP', '更新方式', ['+=', '-=', '*=', '/=', '//=', '%='])}
        {['py_if', 'py_while'].includes(block.type) && value('TEST', '条件表达式')}
        {block.type === 'py_for' && value('ITER', '遍历的数据 / 次数表达式', false, null, '固定次数填写 range(10)；遍历列表填写变量名或 [1, 2, 3]。')}
        {['py_execute', 'py_assign', 'py_update', 'py_return', 'py_raise'].includes(block.type) && value('VALUE', block.type === 'py_execute' ? '表达式' : '值', ['py_return', 'py_raise'].includes(block.type), { type: 'py_none' })}
        {block.type === 'py_comment' && field('TEXT', '注释内容')}
        {block.type === 'py_try' && <>
          <FormControlLabel control={<Checkbox checked={fields.CATCH === 'TRUE' || fields.CATCH === true} disabled={readOnly}
            onChange={(_, checked) => change((next) => { next.fields.CATCH = checked ? 'TRUE' : 'FALSE'; })} />} label="捕获异常" />
          {field('TYPE', '异常类型（空白表示所有异常）')}{field('NAME', '异常变量（可留空）')}
        </>}
        {!!branchKeys(block).length && <Typography variant="caption" color="text.secondary">插入后点击列表中的“在此添加…”行，为判断、循环或异常处理添加内部命令。</Typography>}
      </>}
      <Stack direction="row" spacing={1}>
        <Button variant="contained" size="small" disabled={readOnly} onClick={submit}>{existing ? '更新此行' : '插入命令'}</Button>
        <Button size="small" onClick={onCancel}>取消</Button>
      </Stack>
    </Stack>
  </Box>;
}
