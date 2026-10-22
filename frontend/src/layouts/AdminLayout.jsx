import {
  AppBar, Box, Button, Chip, Divider, Drawer, IconButton, List, ListItemButton,
  ListItemIcon, ListItemText, Toolbar, Typography,
} from '@mui/material';
import DashboardIcon from '@mui/icons-material/Dashboard';
import PeopleIcon from '@mui/icons-material/People';
import GroupWorkIcon from '@mui/icons-material/GroupWork';
import AssignmentIcon from '@mui/icons-material/Assignment';
import DevicesIcon from '@mui/icons-material/Devices';
import CategoryIcon from '@mui/icons-material/Category';
import FolderZipIcon from '@mui/icons-material/FolderZip';
import TuneIcon from '@mui/icons-material/Tune';
import LogoutIcon from '@mui/icons-material/Logout';
import BugReportIcon from '@mui/icons-material/BugReport';
import SwitchAccountIcon from '@mui/icons-material/SwitchAccount';
import CableIcon from '@mui/icons-material/Cable';
import { Outlet, useLocation, useNavigate } from 'react-router-dom';
import { api, clearLogin, getLoginUser } from '../api.js';
import ChangePasswordButton from '../ChangePassword.jsx';

const DRAWER_W = 230;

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
  const { pathname } = useLocation();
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
    <Box sx={{ display: 'flex' }}>
      <AppBar position="fixed" sx={{ zIndex: (t) => t.zIndex.drawer + 1 }}>
        <Toolbar>
          <BugReportIcon sx={{ mr: 1.5 }} />
          <Typography variant="h6" noWrap sx={{ flexGrow: 1 }}>
            爬虫系统 · 管理后台
          </Typography>
          <Chip label="admin" color="warning" sx={{ mr: 1.5 }} />
          <Typography variant="body2" sx={{ mr: 2, opacity: 0.85 }}>
            {user.username || ''}
          </Typography>
          <Button color="inherit" size="small" startIcon={<SwitchAccountIcon />}
            onClick={() => nav('/user/dashboard')}>
            用户视图
          </Button>
          <ChangePasswordButton />
          <Button color="inherit" size="small" startIcon={<LogoutIcon />} onClick={logout}>
            退出
          </Button>
        </Toolbar>
      </AppBar>

      <Drawer
        variant="permanent"
        sx={{ width: DRAWER_W, flexShrink: 0, '& .MuiDrawer-paper': { width: DRAWER_W, boxSizing: 'border-box' } }}
      >
        <Toolbar />
        <Box sx={{ overflow: 'auto', mt: 1 }}>
          <List>
            {NAV.map((n) => (
              <ListItemButton key={n.to} selected={pathname === n.to} onClick={() => nav(n.to)}>
                <ListItemIcon>{n.icon}</ListItemIcon>
                <ListItemText primary={n.label} />
              </ListItemButton>
            ))}
          </List>
        </Box>
      </Drawer>

      <Box component="main" sx={{ flexGrow: 1, p: 3, minWidth: 0 }}>
        <Toolbar />
        <Outlet />
      </Box>
    </Box>
  );
}
