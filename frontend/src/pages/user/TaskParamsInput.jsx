import { TextField, Typography } from '@mui/material';

export default function TaskParamsInput({ editor, onChange }) {
  if (!editor.fields) {
    return <TextField label={editor.originalText === undefined ? '参数（留空用业务默认参数）' : '参数（留空恢复为业务默认参数）'}
      multiline minRows={2} value={editor.text} placeholder={'url=https://example.com/\npages=3'}
      helperText="每行填写一个「参数名=值」，也可以直接粘贴 JSON 对象"
      onChange={(event) => onChange({ ...editor, text: event.target.value })} />;
  }
  if (!editor.fields.length) return <Typography variant="body2" color="text.secondary">此级别无需填写业务参数</Typography>;
  return editor.fields.map(({ key, label, type, required }) => (
    <TextField key={key} label={label} required={required} fullWidth
      type={type === 'number' ? 'number' : 'text'}
      helperText={editor.numberDefaults.has(key) && (!required || editor.implicitDefaults.has(key))
        ? '留空时使用平台保存的业务默认值' : undefined}
      slotProps={{ htmlInput: type === 'number' ? { step: 'any' } : {} }}
      value={Object.hasOwn(editor.changes, key) ? editor.changes[key] : editor.values[key]}
      onChange={(event) => onChange({ ...editor, changes: { ...editor.changes, [key]: event.target.value } })} />
  ));
}
