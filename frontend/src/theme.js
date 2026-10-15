import { createTheme } from '@mui/material/styles';

export default createTheme({
  palette: {
    mode: 'light',
    primary: { main: '#1663c7' },
    success: { main: '#27ae60' },
    warning: { main: '#e67e22' },
    error: { main: '#c0392b' },
    background: { default: '#f5f7fa' },
    // 接入指引终端块配色（Devices.jsx），业务侧用 'terminal.bg'/'terminal.text' 引用，勿写裸 hex
    terminal: { bg: '#1e242c', text: '#a9dc76' },
  },
  typography: {
    fontFamily: '"Microsoft YaHei","PingFang SC",Arial,sans-serif',
  },
  shape: { borderRadius: 10 },
  components: {
    // DialogContent 紧跟 DialogTitle 时官方默认把 paddingTop 归零，该规则特异度高于 sx 单类，
    // 业务里只能靠 !important 对抗——统一在这里放开到 16px，各弹窗不再自行覆盖
    MuiDialogContent: {
      styleOverrides: {
        root: {
          paddingTop: 16,
          '.MuiDialogTitle-root + &': { paddingTop: 16 },
        },
      },
    },
  },
});
