import { useRef, useState } from 'react';
import { Alert, Box, Button, Checkbox, FormControlLabel, MenuItem, Stack, TextField, Typography } from '@mui/material';
import { expressionBlock, expressionDraft, inputBlock, setInput, defaultValue, valueCode } from './scriptCommandList.js';
import { labelFor, parameterLabels } from './scriptCommandLabels.js';
import { VISUAL_COMMANDS, sdkBlockType } from './visualPython.js';

const modes = [['text', '文本'], ['number', '数字'], ['boolean', '是 / 否'], ['none', '空值'], ['expression', '变量 / 表达式']];
const argumentKinds = [['positional', '位置参数'], ['keyword', '关键字参数'], ['star', '展开列表 *'], ['kwstar', '展开字典 **']];
const sdkTypes = new Map(VISUAL_COMMANDS.map((command) => [sdkBlockType(command), command]));
const titles = { py_call: '函数 / 方法调用', py_member: '对象属性', py_subscript: '读取下标', py_unary: '一元运算',
  py_binary: '算术运算', py_compare: '比较判断', py_logic: '逻辑判断', py_conditional: '条件取值', py_group: '括号分组', py_docstring: '函数说明' };
const operators = { py_binary: ['+', '-', '*', '/', '//', '%', '**', '<<', '>>', '&', '|', '^', '@'],
  py_compare: ['==', '!=', '<', '<=', '>', '>=', 'in', 'not in', 'is', 'is not'], py_logic: ['and', 'or'], py_unary: ['not', '+', '-', '~'] };
const keywords = new Set('False None True and as assert async await break class continue def del elif else except finally for from global if import in is lambda nonlocal not or pass raise return try while with yield'.split(' '));
const validName = (value) => /^[A-Za-z_]\w*$/.test(value) && !keywords.has(value);
const clone = (value) => value ? structuredClone(value) : value;

function safeDraft(block) {
  try { return { ...expressionDraft(block), error: '' }; }
  catch (failure) { return { mode: 'expression', value: block?.fields?.CODE || '', error: failure.message }; }
}

function LiteralField({ label, block, description, disabled, onChange }) {
  const [draft, setDraft] = useState(() => safeDraft(block));
  const [error, setError] = useState(draft.error || '');
  function change(next) {
    setDraft(next);
    try { onChange(expressionBlock(next.mode, next.value), ''); setError(''); }
    catch (failure) { setError(failure.message); onChange(null, failure.message); }
  }
  return <Box sx={{ py: 0.5, minWidth: 0 }}>
    <Box sx={{ display: 'flex', flexWrap: 'wrap', gap: 0.7, minWidth: 0 }}>
      <TextField select size="small" label="值类型" value={draft.mode} disabled={disabled || !!error} sx={{ width: 112, maxWidth: '100%', flexShrink: 1 }}
        onChange={(event) => change({ mode: event.target.value,
          value: event.target.value === 'boolean' ? 'True' : event.target.value === 'number' ? '1' : draft.value })}>
        {modes.map(([id, title]) => <MenuItem key={id} value={id}>{title}</MenuItem>)}
      </TextField>
      <TextField size="small" fullWidth label={label} value={draft.mode === 'none' ? 'None' : draft.value} sx={{ minWidth: 0 }}
        select={draft.mode === 'boolean'} disabled={disabled || draft.mode === 'none'} error={!!error}
        onChange={(event) => change({ ...draft, value: event.target.value })}>
        {draft.mode === 'boolean' ? [<MenuItem key="True" value="True">是（True）</MenuItem>, <MenuItem key="False" value="False">否（False）</MenuItem>] : null}
      </TextField>
    </Box>
    <Typography variant="caption" sx={{ display: 'block', mt: 0.4, lineHeight: 1.5, overflowWrap: 'anywhere' }} color={error ? 'error' : 'text.secondary'}>
      {error || description || (draft.mode === 'text' ? '直接填写文字，无需引号。' : draft.mode === 'expression' ? '填写 Python 变量或一行表达式。' : '')}
    </Typography>
  </Box>;
}

function ExpressionField({ label, block, optional, fallback, description, disabled, onChange, path = 'value', depth = 0 }) {
  const [node, setNode] = useState(() => clone(block || fallback) || { type: 'py_expression', fields: { CODE: '' } });
  const nodeRef = useRef(node), errorsRef = useRef(new Map());
  const [present, setPresent] = useState(!!block), presentRef = useRef(!!block);
  const [errors, setErrors] = useState([]);
  const command = sdkTypes.get(node.type), title = command ? labelFor(command) : titles[node.type];
  const structured = !!title;
  const inactive = disabled || (optional && !present);

  function errorEntry(key, message, errorPath = `${path}.${key}`) {
    if (message) errorsRef.current.set(key, { message, path: errorPath });
    else errorsRef.current.delete(key);
  }
  function publish(next = nodeRef.current) {
    // The component keeps a complete local candidate while any sibling still has
    // an unfinished draft. The form may reject updates until every error clears.
    if (!optional || presentRef.current) {
      try {
        valueCode(next);
        errorEntry('node', '');
      } catch (failure) { errorEntry('node', failure.message); }
    }
    const failures = [...errorsRef.current.values()];
    setErrors(failures);
    const first = failures[0];
    onChange(optional && !presentRef.current ? undefined : clone(next), first?.message || '', first?.path || path);
  }
  function update(mutator, key, failure = '', errorPath) {
    const next = clone(nodeRef.current);
    mutator(next);
    if (key) errorEntry(key, failure, errorPath);
    nodeRef.current = next;
    setNode(next);
    publish(next);
  }
  function field(key, fieldLabel, options, validator) {
    const hiddenNameError = key.startsWith('KIND') && errorsRef.current.has(`field:NAME${key.slice(4)}`);
    return <TextField key={key} size="small" fullWidth select={!!options} label={fieldLabel}
      value={node.fields?.[key] ?? ''} disabled={inactive || hiddenNameError}
      onChange={(event) => {
        const value = event.target.value;
        update((next) => { next.fields ||= {}; next.fields[key] = value; }, `field:${key}`, validator?.(value) || '', `${path}.${key}`);
      }}>
      {options?.map((option) => {
        const [value, optionLabel] = Array.isArray(option) ? option : [option, option];
        return <MenuItem key={value} value={value}>{optionLabel}</MenuItem>;
      })}
    </TextField>;
  }
  function child(key, childLabel, childOptional = false, childFallback, childDescription) {
    return <ExpressionField key={key} label={childLabel} block={inputBlock(node, key)} optional={childOptional} fallback={childFallback}
      description={childDescription} disabled={inactive} depth={depth + 1} path={`${path}.${key}`}
      onChange={(nextValue, failure, errorPath) => update((next) => { if (nextValue !== null) setInput(next, key, nextValue); },
        `input:${key}`, failure, errorPath)} />;
  }
  function asRaw() {
    if (errorsRef.current.size) return;
    try {
      const code = valueCode(nodeRef.current);
      const next = { type: 'py_expression', fields: { CODE: code } };
      nodeRef.current = next; setNode(next); publish(next);
    } catch (failure) { errorEntry('node', failure.message); publish(); }
  }
  function literalChanged(nextValue, failure) {
    errorEntry('literal', failure, path);
    if (nextValue) { nodeRef.current = nextValue; setNode(nextValue); }
    publish();
  }
  const parsedCount = Number(node.fields?.COUNT);
  const validCount = Number.isInteger(parsedCount) && parsedCount >= 0 && parsedCount <= 1000;
  const count = validCount ? parsedCount : 0;

  return <Box sx={{ py: 0.4, minWidth: 0 }}>
    {optional && <FormControlLabel sx={{ m: 0, mb: 0.5 }}
      control={<Checkbox size="small" checked={present} disabled={disabled || errors.length > 0}
        onChange={(_, checked) => {
          presentRef.current = checked; setPresent(checked);
          if (!checked) errorsRef.current.clear();
          publish();
        }} />}
      label={<Typography variant="caption">设置{label}（不勾选则使用默认值）</Typography>} />}
    {structured && depth < 6 ? <Box sx={{ border: 1, borderColor: 'divider', borderRadius: 1, p: depth ? 0.8 : 1, minWidth: 0 }}>
      <Stack direction="row" spacing={0.5} sx={{ mb: 0.8, alignItems: 'center', justifyContent: 'space-between' }}>
        <Typography variant="caption" fontWeight={600}>{label} · {title}</Typography>
        {node.type !== 'py_docstring' && <Button size="small" sx={{ flexShrink: 0, p: 0.3, fontSize: 11 }} disabled={inactive || errors.length > 0} onClick={asRaw}>改为表达式</Button>}
      </Stack>
      {description && <Typography variant="caption" color="text.secondary" sx={{ display: 'block', mb: 0.6 }}>{description}</Typography>}
      <Stack spacing={0.8}>
        {command && <>
          <TextField select size="small" label="调用对象" value={node.fields?.RECEIVER || (command.group === 'init' ? 'ctx' : 'self')} disabled={inactive}
            onChange={(event) => update((next) => { next.fields ||= {}; next.fields.RECEIVER = event.target.value; })}>
            {(command.group === 'init' ? ['ctx'] : ['self', 'self.task', 'task']).map((receiver) => <MenuItem key={receiver} value={receiver}>{receiver}</MenuItem>)}
          </TextField>
          {command.parameters.map((parameter, index) => child(`ARG${index}`, parameterLabels[parameter.name] || parameter.name,
            parameter.label.includes('='), defaultValue(parameter), parameter.description))}
          {command.kind === 'property' && <Typography variant="caption" color="text.secondary">{command.description}</Typography>}
        </>}
        {node.type === 'py_call' && <>
          {child('CALLEE', '调用的函数 / 方法')}
          {Array.from({ length: count }, (_, index) => <Box key={index} sx={{ borderTop: 1, borderColor: 'divider', pt: 0.8 }}>
            <Typography variant="caption" fontWeight={600}>参数 {index + 1}</Typography>
            {field(`KIND${index}`, `参数 ${index + 1} 类型`, argumentKinds)}
            {node.fields?.[`KIND${index}`] === 'keyword' && field(`NAME${index}`, `参数 ${index + 1} 名称`, null,
              (value) => validName(value) ? '' : '关键字参数名须为有效 Python 名称。')}
            {child(`ARG${index}`, `参数 ${index + 1} 的值`)}
          </Box>)}
          <Stack direction="row" useFlexGap spacing={0.5} sx={{ flexWrap: 'wrap' }}>
            <Button size="small" disabled={inactive || errors.length > 0 || !validCount || count >= 1000} onClick={() => update((next) => {
              const named = Array.from({ length: count }, (_, index) => next.fields?.[`KIND${index}`]).some((kind) => ['keyword', 'kwstar'].includes(kind));
              next.fields ||= {}; next.fields.COUNT = count + 1; next.fields[`KIND${count}`] = named ? 'keyword' : 'positional';
              if (named) {
                const usedNames = new Set(Array.from({ length: count }, (_, index) => next.fields[`NAME${index}`]));
                let name = `arg_${count + 1}`; while (usedNames.has(name)) name += '_';
                next.fields[`NAME${count}`] = name;
              }
              setInput(next, `ARG${count}`, { type: 'py_none' });
            })}>添加参数</Button>
            <Button size="small" disabled={inactive || errors.length > 0 || !validCount || count === 0} onClick={() => update((next) => {
              next.fields.COUNT = count - 1; delete next.fields[`KIND${count - 1}`]; delete next.fields[`NAME${count - 1}`]; setInput(next, `ARG${count - 1}`, undefined);
            })}>删除末尾参数</Button>
          </Stack>
        </>}
        {node.type === 'py_member' && <>{child('OBJECT', '对象')}{field('NAME', '属性 / 方法名', null,
          (value) => validName(value) ? '' : '属性名须为有效 Python 名称。')}</>}
        {node.type === 'py_subscript' && <>{child('OBJECT', '对象')}{child('INDEX', '下标 / 键')}</>}
        {node.type === 'py_unary' && <>{field('OP', '运算方式', operators.py_unary)}{child('VALUE', '值')}</>}
        {node.type === 'py_group' && child('VALUE', '括号中的值')}
        {['py_binary', 'py_compare', 'py_logic'].includes(node.type) && <>
          {child('A', '左侧值')}{field('OP', '运算方式', operators[node.type])}{child('B', '右侧值')}
        </>}
        {node.type === 'py_conditional' && <>{child('TEST', '判断条件')}{child('THEN', '满足条件时的值')}{child('ELSE', '否则的值')}</>}
        {node.type === 'py_docstring' && field('CODE', '函数说明（三引号字符串）')}
      </Stack>
      {errors.length > 0 && <Alert severity="warning" sx={{ mt: 0.8, py: 0 }}>{errors[0].message}</Alert>}
    </Box> : <>
      {structured && <Typography variant="caption" color="text.secondary">{title}嵌套较深，可在下方编辑整体表达式；未修改时保留原结构。</Typography>}
      {node.type === 'py_expression' && node.fields?.REASON && <Typography variant="caption" color="text.secondary" sx={{ display: 'block', mb: 0.3 }}>{node.fields.REASON}</Typography>}
      <LiteralField label={label} block={node} description={description} disabled={inactive} onChange={literalChanged} />
    </>}
  </Box>;
}

export default ExpressionField;
