import { Avatar, Button, Chip, Stack, Typography } from '@mui/material';
import DashboardIcon from '@mui/icons-material/Dashboard';
import TableChartIcon from '@mui/icons-material/TableChart';
import AssignmentIcon from '@mui/icons-material/Assignment';
import LogoutIcon from '@mui/icons-material/Logout';
import AdminPanelSettingsIcon from '@mui/icons-material/AdminPanelSettings';
import CableIcon from '@mui/icons-material/Cable';
import { useNavigate } from 'react-router-dom';
import { api, clearLogin, getLoginUser } from '../api.js';
import ChangePasswordButton from '../ChangePassword.jsx';
import PlatformShell from './PlatformShell.jsx';

const NAV = [
  { to: '/user/dashboard', label: '数据概览', icon: <DashboardIcon /> },
  { to: '/user/tasks', label: '任务管理', icon: <AssignmentIcon /> },
  { to: '/user/data', label: '数据展示', icon: <TableChartIcon /> },
  { to: '/user/mcp', label: 'MCP 接入', icon: <CableIcon /> },
];

/** 用户门户布局：任何登录用户；admin 组用户多一个「管理后台」入口 */
export default function UserLayout() {
  const nav = useNavigate();
  const user = getLoginUser();
  const isAdmin = user.group === 'admin';

  const logout = async () => {
    try {
      await api('Auth.Logout', {});
    } catch {
      /* token 已失效也无妨 */
    }
    clearLogin();
    nav('/login', { replace: true });
  };

  return (
    <PlatformShell title="数据平台" items={NAV}
      account={<Stack direction="row" spacing={1} sx={{ alignItems: 'center' }}>
        <Chip label={user.group || '用户'} variant="outlined" sx={{ display: { xs: 'none', lg: 'inline-flex' } }} />
        <Typography variant="body2" color="text.secondary" noWrap sx={{ maxWidth: 120 }}>{user.username || ''}</Typography>
        <Avatar sx={{ width: 28, height: 28, fontSize: 12, bgcolor: 'primary.light', color: 'primary.main' }}>{(user.username || 'U').slice(0, 1).toUpperCase()}</Avatar>
      </Stack>}
      actions={<>
          {isAdmin && (
            <Button color="inherit" size="small" startIcon={<AdminPanelSettingsIcon />}
              onClick={() => nav('/admin/overview')}>
              管理后台
            </Button>
          )}
          <ChangePasswordButton />
          <Button color="inherit" size="small" startIcon={<LogoutIcon />} onClick={logout}>
            退出
          </Button>
      </>}
    />
  );
}
