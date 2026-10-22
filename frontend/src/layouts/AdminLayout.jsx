import { Avatar, Button, Chip, Stack, Typography } from '@mui/material';
import DashboardIcon from '@mui/icons-material/Dashboard';
import PeopleIcon from '@mui/icons-material/People';
import GroupWorkIcon from '@mui/icons-material/GroupWork';
import AssignmentIcon from '@mui/icons-material/Assignment';
import DevicesIcon from '@mui/icons-material/Devices';
import CategoryIcon from '@mui/icons-material/Category';
import FolderZipIcon from '@mui/icons-material/FolderZip';
import TuneIcon from '@mui/icons-material/Tune';
import LogoutIcon from '@mui/icons-material/Logout';
import SwitchAccountIcon from '@mui/icons-material/SwitchAccount';
import CableIcon from '@mui/icons-material/Cable';
import { useNavigate } from 'react-router-dom';
import { api, clearLogin, getLoginUser } from '../api.js';
import ChangePasswordButton from '../ChangePassword.jsx';
import PlatformShell from './PlatformShell.jsx';

const NAV = [
  { to: '/admin/overview', label: '系统概览', icon: <DashboardIcon /> },
  { to: '/admin/tasks', label: '任务管理', icon: <AssignmentIcon /> },
  { to: '/admin/devices', label: '设备管理', icon: <DevicesIcon /> },
  { to: '/admin/bizs', label: '业务管理', icon: <CategoryIcon /> },
  { to: '/admin/scripts', label: '脚本管理', icon: <FolderZipIcon /> },
  { to: '/admin/collector', label: '采集调度', icon: <TuneIcon /> },
  { to: '/admin/users', label: '用户管理', icon: <PeopleIcon /> },
  { to: '/admin/groups', label: '权限组', icon: <GroupWorkIcon /> },
  { to: '/admin/mcp', label: 'MCP 接入', icon: <CableIcon /> },
];

/** 管理后台布局：仅 admin 组（App 路由守卫保证） */
export default function AdminLayout() {
  const nav = useNavigate();
  const user = getLoginUser();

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
    <PlatformShell title="管理后台" items={NAV}
      account={<Stack direction="row" spacing={1} sx={{ alignItems: 'center' }}>
        <Chip label="管理员" variant="outlined" sx={{ display: { xs: 'none', lg: 'inline-flex' } }} />
        <Typography variant="body2" color="text.secondary" noWrap sx={{ maxWidth: 120 }}>{user.username || ''}</Typography>
        <Avatar sx={{ width: 28, height: 28, fontSize: 12, bgcolor: 'primary.light', color: 'primary.main' }}>{(user.username || 'A').slice(0, 1).toUpperCase()}</Avatar>
      </Stack>}
      actions={<>
          <Button color="inherit" size="small" startIcon={<SwitchAccountIcon />}
            onClick={() => nav('/user/dashboard')}>
            用户视图
          </Button>
          <ChangePasswordButton />
          <Button color="inherit" size="small" startIcon={<LogoutIcon />} onClick={logout}>
            退出
          </Button>
      </>}
    />
  );
}
