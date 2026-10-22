import { useEffect, useState } from 'react';
import {
  Box, Button, Card, CardContent, TextField, Typography, Alert,
} from '@mui/material';
import LoginIcon from '@mui/icons-material/Login';
import HubOutlinedIcon from '@mui/icons-material/HubOutlined';
import { useNavigate } from 'react-router-dom';
import { api, getToken, setLogin } from '../api.js';
import { homePath } from '../App.jsx';

export default function Login() {
  const nav = useNavigate();
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [err, setErr] = useState('');
  const [loading, setLoading] = useState(false);
  // 会话过期/被踢后由 api.js 留下的一次性提示（读走即清）
  const [hint, setHint] = useState(() => {
    try {
      const h = sessionStorage.getItem('login_hint') || '';
      sessionStorage.removeItem('login_hint');
      return h;
    } catch {
      return '';
    }
  });

  // 已登录再访问登录页：直接回对应首页（退出登录会清 token，不受影响）
  useEffect(() => {
    if (getToken()) nav(homePath(), { replace: true });
  }, [nav]);

  const submit = async (e) => {
    e.preventDefault();
    if (!username || !password) {
      setErr('请输入用户名和密码');
      return;
    }
    setLoading(true);
    setErr('');
    try {
      const data = await api('Auth.Login', { username, password }, { silent: true });
      setLogin(data.token, { username: data.username, group: data.group });
      // 按权限组分流：admin 组进管理后台，普通用户进数据门户
      nav(homePath(), { replace: true });
    } catch (ex) {
      setErr(ex.message);
    } finally {
      setLoading(false);
    }
  };

  return (
    <Box sx={{ minHeight: '100vh', display: 'flex', alignItems: 'center', justifyContent: 'center', p: 2 }}>
      <Card sx={{ width: 400, maxWidth: '100%' }}>
        <CardContent sx={{ p: { xs: 3, sm: 4 }, '&:last-child': { pb: { xs: 3, sm: 4 } } }}>
          <Box sx={{ display: 'flex', alignItems: 'center', gap: 1.25, mb: 4 }}>
            <Box sx={{ display: 'grid', placeItems: 'center', width: 34, height: 34, borderRadius: 1, bgcolor: 'primary.main', color: 'primary.contrastText' }}><HubOutlinedIcon fontSize="small" /></Box>
            <Typography sx={{ fontWeight: 600, fontSize: 17 }}>爬虫系统</Typography>
          </Box>
          <Typography variant="h5" gutterBottom>
            登录数据平台
          </Typography>
          <Typography variant="body2" color="text.secondary" sx={{ mb: 3 }}>
            登录后查看与导出爬取数据（账号由管理员分配）
          </Typography>
          {hint && <Alert severity="warning" sx={{ mb: 2 }}>{hint}</Alert>}
          <form onSubmit={submit}>
            <TextField
              label="用户名" fullWidth autoFocus autoComplete="username" sx={{ mb: 2 }}
              value={username} onChange={(e) => setUsername(e.target.value)}
            />
            <TextField
              label="密码" type="password" autoComplete="current-password" fullWidth
              value={password} onChange={(e) => setPassword(e.target.value)}
            />
            {err && <Alert severity="error" sx={{ mt: 2 }}>{err}</Alert>}
            <Button
              type="submit" fullWidth variant="contained" size="large"
              startIcon={<LoginIcon />} disabled={loading} sx={{ mt: 3 }}
            >
              {loading ? '登录中...' : '登录'}
            </Button>
          </form>
        </CardContent>
      </Card>
    </Box>
  );
}
