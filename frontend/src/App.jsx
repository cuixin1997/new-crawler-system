import { useState } from 'react';
import {
  AppBar, Box, Button, Divider, Drawer, IconButton, List, ListItemButton,
  ListItemIcon, ListItemText, Toolbar, Typography,
} from '@mui/material';
import DashboardIcon from '@mui/icons-material/Dashboard';
import TableChartIcon from '@mui/icons-material/TableChart';
import LogoutIcon from '@mui/icons-material/Logout';
import BugReportIcon from '@mui/icons-material/BugReport';
import MenuBookIcon from '@mui/icons-material/MenuBook';
import AdminPanelSettingsIcon from '@mui/icons-material/AdminPanelSettings';
import { clearLogin, getToken, getLoginUser, api } from './api.js';
import Login from './pages/Login.jsx';
import Dashboard from './pages/Dashboard.jsx';
import DataList from './pages/DataList.jsx';

const NAV = [
  { key: 'dashboard', label: '数据概览', icon: <DashboardIcon />, View: Dashboard },
  { key: 'data', label: '数据展示', icon: <TableChartIcon />, View: DataList },
];

const DRAWER_W = 220;

export default function App() {
  const [logged, setLogged] = useState(!!getToken());
  const [nav, setNav] = useState('dashboard');
  const user = getLoginUser();

  if (!logged) {
    return <Login onOk={() => setLogged(true)} />;
  }

  const logout = async () => {
    try {
      await api('Auth.Logout', {});
    } catch {
      /* token 已失效也无妨 */
    }
    clearLogin();
    setLogged(false);
  };

  const Current = NAV.find((n) => n.key === nav)?.View ?? Dashboard;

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
          <Button color="inherit" size="small" startIcon={<LogoutIcon />} onClick={logout}>
            退出
          </Button>
        </Toolbar>
      </AppBar>

      <Drawer
        variant="permanent"
        sx={{
          width: DRAWER_W,
          flexShrink: 0,
          '& .MuiDrawer-paper': { width: DRAWER_W, boxSizing: 'border-box' },
        }}
      >
        <Toolbar />
        <Box sx={{ overflow: 'auto', mt: 1 }}>
          <List>
            {NAV.map((n) => (
              <ListItemButton key={n.key} selected={nav === n.key} onClick={() => setNav(n.key)}>
                <ListItemIcon>{n.icon}</ListItemIcon>
                <ListItemText primary={n.label} />
              </ListItemButton>
            ))}
          </List>
          <Divider sx={{ my: 1 }} />
          <List dense>
            {[
              ['接口文档', '/docs', <MenuBookIcon fontSize="small" />],
              ['权限管理', '/admin', <AdminPanelSettingsIcon fontSize="small" />],
            ].map(([label, href, icon]) => (
              <ListItemButton key={label} component="a" href={href} target="_blank">
                <ListItemIcon sx={{ minWidth: 36 }}>{icon}</ListItemIcon>
                <ListItemText primary={label} primaryTypographyProps={{ fontSize: 13, color: 'text.secondary' }} />
              </ListItemButton>
            ))}
          </List>
        </Box>
      </Drawer>

      <Box component="main" sx={{ flexGrow: 1, p: 3, minWidth: 0 }}>
        <Toolbar />
        <Current />
      </Box>
    </Box>
  );
}
