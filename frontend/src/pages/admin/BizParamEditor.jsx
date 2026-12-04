import { useState } from 'react';
import {
  Alert, Box, Button, Checkbox, Dialog, DialogActions, DialogContent, DialogTitle,
  FormControlLabel, MenuItem, Stack, Tab, Tabs, TextField, Typography,
} from '@mui/material';

const scopeNames = { common: '共用', 0: '0 级（跟任务）', 1: '1 级', 2: '2 级' };
const scopes = ['common', '0', '1', '2'];
const numberPattern = /^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/;
const blankField = (key = '', label = '') => ({ key, label, type: 'text', required: false });

function cleanFields(fields, scope) {
  const seen = new Set();
  return fields.map((field, index) => {
    const prefix = `${scopeNames[scope]} · 第 ${index + 1} 个字段`;
    const key = field.key.trim();
    const label = field.label.trim();
    if (!key) throw new Error(`${prefix} 缺少参数 key`);
    if (seen.has(key)) throw new Error(`${prefix} 的 key「${key}」重复`);
    if (!label) throw new Error(`${prefix} 缺少显示名称`);
    seen.add(key);
    const result = { key, label, type: field.type, required: field.required };
    if (Object.hasOwn(field, 'defaultValue')) {
      if (field.type === 'text') {
        result.defaultValue = String(field.defaultValue);
        if (field.required && !result.defaultValue.trim()) throw new Error(`${prefix}「${label}」的必填文本默认值不能为空`);
      } else {
        const raw = String(field.defaultValue).trim();
        const value = Number(raw);
        if (!numberPattern.test(raw) || !Number.isFinite(value)) {
          throw new Error(`${prefix}「${label}」需要有效数字默认值`);
        }
        if (Number.isInteger(value) && !Number.isSafeInteger(value)) {
          throw new Error(`${prefix}「${label}」的默认值超出安全整数范围，超长编号请使用文本类型`);
        }
        result.defaultValue = value;
      }
    }
    return result;
  });
}

export function encodeBizSchema(schema) {
  const levels = {};
  for (const [scope, fields] of Object.entries(schema.levels)) levels[scope] = cleanFields(fields, scope);
  return JSON.stringify({ common: cleanFields(schema.common, 'common'), levels });
}

function pasteFields(text, fields) {
  const seen = new Set(fields.map((field) => field.key.trim()));
  const added = [];
  for (const [i, line] of text.split(/\r\n?|\n/).entries()) {
    if (!line.trim()) continue;
    const columns = line.includes('\t')
      ? line.split('\t').map((cell) => cell.trim())
      : line.trim().match(/^(\S+)(?:\s+([\s\S]+))?$/).slice(1);
    if (columns.length > 2) throw new Error(`第 ${i + 1} 行超过两列，请粘贴 key 和显示名称`);
    const [key, label] = columns;
    if (!key) throw new Error(`第 ${i + 1} 行缺少 key`);
    if (seen.has(key)) throw new Error(`第 ${i + 1} 行的 key「${key}」重复`);
    seen.add(key);
    added.push(blankField(key, label || key));
  }
  if (!added.length) throw new Error('请至少填写一个参数 key');
  return added;
}

export default function BizParamEditor({ schema, onChange }) {
  const [scope, setScope] = useState('common');
  const [paste, setPaste] = useState(null);
  const [pasteError, setPasteError] = useState('');
  const [restored, setRestored] = useState({});
  const inherited = scope !== 'common' && !Object.hasOwn(schema.levels, scope);
  const fields = scope === 'common' || inherited ? schema.common : schema.levels[scope];
  const updateFields = (next) => onChange(scope === 'common' ? { ...schema, common: next }
    : { ...schema, levels: { ...schema.levels, [scope]: next } });
  const updateField = (index, patch) => updateFields(fields.map((field, i) => i === index ? { ...field, ...patch } : field));
  const setDefault = (index, enabled) => updateFields(fields.map((field, i) => {
    if (i !== index) return field;
    const updated = { ...field };
    if (enabled) updated.defaultValue = '';
    else delete updated.defaultValue;
    return updated;
  }));
  const restore = () => {
    setRestored({ ...restored, [scope]: fields });
    const levels = { ...schema.levels };
    delete levels[scope];
    onChange({ ...schema, levels });
  };
  const importFields = () => {
    try {
      updateFields([...fields, ...pasteFields(paste, fields)]);
      setPaste(null);
    } catch (error) { setPasteError(error.message); }
  };
  return <Stack spacing={1.5} sx={{ minWidth: 0 }}>
    <Typography variant="subtitle1" component="h3">任务参数字段</Typography>
    <Tabs value={scope} onChange={(_, value) => setScope(value)} variant="scrollable" scrollButtons="auto"
      aria-label="字段适用级别">
      {scopes.map((key) => <Tab key={key} value={key} label={scopeNames[key]} />)}
    </Tabs>
    {scope === 'common' ? <Typography variant="body2" color="text.secondary">
      共用字段适用于所有继承的级别。没有共用字段、且所有级别均继承时，任务使用原有参数输入方式。
    </Typography> : <Stack direction="row" spacing={1} sx={{ alignItems: 'center', flexWrap: 'wrap', rowGap: 1 }}>
      <Typography variant="body2" color="text.secondary">{inherited ? '当前继承共用字段' : '当前级别使用独立字段列表'}</Typography>
      {inherited ? <>
        <Button size="small" onClick={() => updateFields([...fields])}>单独配置此级别</Button>
        {Object.hasOwn(restored, scope) && <Button size="small" onClick={() => updateFields(restored[scope])}>撤销恢复</Button>}
      </> : <Button size="small" onClick={restore}>恢复继承</Button>}
    </Stack>}
    {!fields.length && scope !== 'common' && <Typography variant="body2" color="text.secondary">
      {inherited ? '共用字段为空。' : '此级别的独立字段列表为空。'}
    </Typography>}
    {fields.map((field, i) => <Box key={i} sx={{ border: '1px solid', borderColor: 'divider', borderRadius: 1.5, p: 1.5 }}>
      <Box sx={{ display: 'grid', gridTemplateColumns: { xs: '1fr', sm: 'minmax(0,1fr) minmax(0,1fr) 100px' }, gap: 1.5 }}>
        <TextField size="small" label="参数 key" disabled={inherited} value={field.key} onChange={(e) => updateField(i, { key: e.target.value })} />
        <TextField size="small" label="显示名称" disabled={inherited} value={field.label} onChange={(e) => updateField(i, { label: e.target.value })} />
        <TextField select size="small" label="类型" disabled={inherited} value={field.type} onChange={(e) => updateField(i, { type: e.target.value })}>
          <MenuItem value="text">文本</MenuItem><MenuItem value="number">数字</MenuItem>
        </TextField>
      </Box>
      <Stack direction="row" useFlexGap spacing={1} sx={{ alignItems: 'center', flexWrap: 'wrap', mt: 1 }}>
        <FormControlLabel sx={{ m: 0 }} label="必填" control={<Checkbox size="small" disabled={inherited}
          checked={field.required} onChange={(e) => updateField(i, { required: e.target.checked })} />} />
        <FormControlLabel sx={{ m: 0 }} label="设置默认值" control={<Checkbox size="small" disabled={inherited}
          checked={Object.hasOwn(field, 'defaultValue')} onChange={(e) => setDefault(i, e.target.checked)} />} />
        {Object.hasOwn(field, 'defaultValue') && <TextField label="默认值" size="small" disabled={inherited}
          value={field.defaultValue} sx={{ flex: '1 1 120px', minWidth: 0 }}
          onChange={(e) => updateField(i, { defaultValue: e.target.value })} />}
        {!inherited && <Button size="small" color="error" sx={{ ml: 'auto' }} onClick={() => updateFields(fields.filter((_, n) => n !== i))}>移除</Button>}
      </Stack>
    </Box>)}
    {!inherited && <Stack direction="row" spacing={1}>
      <Button size="small" variant="outlined" onClick={() => updateFields([...fields, blankField()])}>添加字段</Button>
      <Button size="small" onClick={() => { setPaste(''); setPasteError(''); }}>批量添加 key</Button>
    </Stack>}
    <Dialog open={paste !== null} fullWidth maxWidth="sm" onClose={() => setPaste(null)}>
      <DialogTitle>批量添加字段 · {scopeNames[scope]}</DialogTitle>
      <DialogContent sx={{ display: 'grid', gap: 1.5 }}>
        {pasteError && <Alert severity="error">{pasteError}</Alert>}
        <TextField label="参数列表" multiline minRows={5} value={paste ?? ''} autoFocus sx={{ mt: 1 }}
          placeholder={'keyword 搜索词\npage 页码'} helperText="每行填写 key，可在空格后填写显示名称，也可粘贴 Excel 的两列。"
          onChange={(e) => { setPaste(e.target.value); setPasteError(''); }} />
      </DialogContent>
      <DialogActions><Button onClick={() => setPaste(null)}>取消</Button>
        <Button variant="contained" onClick={importFields}>添加到当前列表</Button></DialogActions>
    </Dialog>
  </Stack>;
}
