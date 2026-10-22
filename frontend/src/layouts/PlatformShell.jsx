import { useState } from 'react';
import {
  AppBar, Box, Drawer, IconButton, List, ListItemButton, ListItemIcon,
  ListItemText, Stack, Toolbar, Typography,
} from '@mui/material';
import MenuIcon from '@mui/icons-material/Menu';
import CloseIcon from '@mui/icons-material/Close';
import HubOutlinedIcon from '@mui/icons-material/HubOutlined';
import { Outlet, useLocation, useNavigate } from 'react-router-dom';

const DRAWER_W = 216;

/** 两个门户共用外观，路由、账号和操作由原布局提供。 */
export default function PlatformShell({ title, items, account, actions }) {
  const [menuOpen, setMenuOpen] = useState(false);
  const { pathname } = useLocation();
  const navigate = useNavigate();
  const selected = items.find((item) => pathname === item.to || pathname.startsWith(`${item.to}/`));
  const drawer = (
    <Box sx={{ display: 'flex', flexDirection: 'column', height: '100%' }}>
      <Stack direction="row" spacing={1.25} sx={{ alignItems: 'center', px: 3, height: 72, flexShrink: 0 }}>
        <Box sx={{ display: 'grid', placeItems: 'center', width: 32, height: 32, borderRadius: 1, bgcolor: 'primary.main', color: 'primary.contrastText' }}>
          <HubOutlinedIcon fontSize="small" />
        </Box>
        <Typography sx={{ fontWeight: 600, fontSize: 16, flexGrow: 1 }}>爬虫系统</Typography>
        <IconButton aria-label="关闭导航" size="small" onClick={() => setMenuOpen(false)} sx={{ display: { sm: 'none' } }}><CloseIcon fontSize="small" /></IconButton>
      </Stack>
      <Typography variant="caption" color="text.secondary" sx={{ px: 3, pt: 2, pb: 1 }}>工作空间</Typography>
      <List component="nav" aria-label={title} sx={{ py: 0 }}>
        {items.map((item) => (
          <ListItemButton key={item.to} selected={selected?.to === item.to} aria-current={selected?.to === item.to ? 'page' : undefined}
            onClick={() => { navigate(item.to); setMenuOpen(false); }}>
            <ListItemIcon>{item.icon}</ListItemIcon><ListItemText primary={item.label} />
          </ListItemButton>
        ))}
      </List>
      <Box sx={{ mt: 'auto', mx: 3, py: 2.5, borderTop: 1, borderColor: 'divider' }}>
        <Typography variant="caption" color="text.secondary">{title}</Typography>
      </Box>
    </Box>
  );
  return (
    <Box sx={{ display: 'flex', minHeight: '100vh' }}>
      <Drawer variant="permanent" sx={{ display: { xs: 'none', sm: 'block' }, width: DRAWER_W, flexShrink: 0,
        '& .MuiDrawer-paper': { width: DRAWER_W, boxSizing: 'border-box' } }}>{drawer}</Drawer>
      <Drawer variant="temporary" open={menuOpen} onClose={() => setMenuOpen(false)}
        sx={{ display: { sm: 'none' }, '& .MuiDrawer-paper': { width: DRAWER_W, boxSizing: 'border-box' } }}>{drawer}</Drawer>
      <Box sx={{ flex: 1, minWidth: 0 }}>
        <AppBar position="sticky" sx={{ zIndex: (theme) => theme.zIndex.drawer - 1 }}>
          <Toolbar sx={{ minHeight: { sm: 72 }, px: { xs: 1.5, sm: 3 }, py: { xs: 1, sm: 0 }, gap: 1, flexWrap: 'wrap' }}>
            <IconButton aria-label="打开导航" onClick={() => setMenuOpen(true)} sx={{ display: { sm: 'none' } }}><MenuIcon /></IconButton>
            <Box sx={{ flexGrow: 1 }}>
              <Typography variant="body2" color="text.secondary" sx={{ display: { xs: 'none', md: 'block' } }}>
                {title}<Box component="span" sx={{ mx: 1.5, color: 'text.disabled' }}>/</Box><Box component="span" sx={{ color: 'text.primary' }}>{selected?.label || title}</Box>
              </Typography>
              <Typography sx={{ display: { md: 'none' }, fontWeight: 600 }}>{selected?.label || title}</Typography>
            </Box>
            {account}
            <Stack direction="row" spacing={0.25} sx={{ width: { xs: '100%', md: 'auto' }, justifyContent: 'flex-end',
              '& .MuiButton-root': { color: 'text.secondary', whiteSpace: 'nowrap', px: 1, minWidth: 0 } }}>{actions}</Stack>
          </Toolbar>
        </AppBar>
        <Box component="main" sx={{ p: { xs: 2, md: 3.5 }, minWidth: 0 }}><Outlet /></Box>
      </Box>
    </Box>
  );
}
