import { useState } from 'react';
import { Alert, Button, Dialog, DialogActions, DialogContent, DialogTitle, TextField } from '@mui/material';
import PasswordIcon from '@mui/icons-material/Password';
import { api } from './api.js';
import { useToast } from './feedback.jsx';

/**
 * 「修改密码」按钮 + 弹窗，顶栏共用（用户门户 / 管理后台）。
 * 调后端 Auth.ChangePassword（验证旧密码），当前登录态保持有效。
 */
export default function ChangePasswordButton() {
  const toast = useToast();
  const [open, setOpen] = useState(false);
  const [form, setForm] = useState({ old: '', neo: '' });
  const [err, setErr] = useState('');
  const [saving, setSaving] = useState(false);

  const submit = async () => {
    setSaving(true);
    setErr('');
    try {
      await api('Auth.ChangePassword', { oldPassword: form.old, newPassword: form.neo });
      setOpen(false);
      toast('密码已修改，下次登录请使用新密码');
    } catch (e) {
      setErr(e.message); // 显示在弹窗内
    } finally {
      setSaving(false);
    }
  };

  return (
    <>
      <Button color="inherit" size="small" startIcon={<PasswordIcon />} onClick={() => { setForm({ old: '', neo: '' }); setErr(''); setOpen(true); }}>
        修改密码
      </Button>
      <Dialog open={open} onClose={() => setOpen(false)} maxWidth="xs" fullWidth>
        <DialogTitle>修改密码</DialogTitle>
        <DialogContent sx={{ pt: '16px !important', display: 'grid', gap: 2 }}>
          {err && <Alert severity="error">{err}</Alert>}
          <TextField label="旧密码" size="small" type="password" value={form.old}
            onChange={(e) => setForm({ ...form, old: e.target.value })} />
          <TextField label="新密码（至少 6 位）" size="small" type="password" value={form.neo}
            onChange={(e) => setForm({ ...form, neo: e.target.value })} />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setOpen(false)}>取消</Button>
          <Button variant="contained" onClick={submit}
            disabled={!form.old || form.neo.length < 6 || saving}>
            {saving ? '提交中...' : '确认修改'}
          </Button>
        </DialogActions>
      </Dialog>
    </>
  );
}
