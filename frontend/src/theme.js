import { createTheme } from '@mui/material/styles';

export default createTheme({
  palette: {
    mode: 'light',
    primary: { main: '#1663c7' },
    success: { main: '#27ae60' },
    warning: { main: '#e67e22' },
    error: { main: '#c0392b' },
    background: { default: '#f5f7fa' },
  },
  typography: {
    fontFamily: '"Microsoft YaHei","PingFang SC",Arial,sans-serif',
  },
  shape: { borderRadius: 10 },
});
