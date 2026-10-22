import {
  AppBar, Box, Button, Drawer, IconButton, List, ListItemButton,
  ListItemIcon, ListItemText, Toolbar, Typography,
} from '@mui/material';
import DashboardIcon from '@mui/icons-material/Dashboard';
import TableChartIcon from '@mui/icons-material/TableChart';
import AssignmentIcon from '@mui/icons-material/Assignment';
import LogoutIcon from '@mui/icons-material/Logout';
import BugReportIcon from '@mui/icons-material/BugReport';
import AdminPanelSettingsIcon from '@mui/icons-material/AdminPanelSettings';
import CableIcon from '@mui/icons-material/Cable';
import { Outlet, useLocation, useNavigate } from 'react-router-dom';
import { api, clearLogin, getLoginUser } from '../api.js';
import ChangePasswordButton from '../ChangePassword.jsx';

const DRAWER_W = 220;

const NAV = [
  { to: '/user/dashboard', label: '数据概览', icon: <DashboardIcon /> },
  { to: '/user/tasks', label: '任务管理', icon: <AssignmentIcon /> },
  { to: '/user/data', label: '数据展示', icon: <TableChartIcon /> },
  { to: '/user/mcp', label: 'MCP 接入', icon: <CableIcon /> },
];

/** 用户门户布局：任何登录用户；admin 组用户多一个「管理后台」入口 */
export default function UserLayout() {
  const nav = useNavigate();
  const { pathname } = useLocation();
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
    <Box sx={{ display: 'flex' }}>
      <AppBar position="fixed" sx={{ zIndex: (t) => t.zIndex.drawer + 1 }}>
        <Toolbar>
          <BugReportIcon sx={{ mr: 1.5 }} />
          <Typography variant="h6" noWrap sx={{ flexGrow: 1 }}>
            爬虫系统 · 数据平台
          </Typography>
          <Typography variant="body2" sx={{ mr: 2, opacity: 0.85 }}>
            {user.username || ''}（{user.group || '-'}）
          </Typography>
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
