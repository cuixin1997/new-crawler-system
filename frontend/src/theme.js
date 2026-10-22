import { alpha, createTheme } from '@mui/material/styles';
import { gridLocaleText } from './gridLocale.js';

// 雾白科技蓝：品牌色用于主操作，语义色表达状态，公共组件在此统一维护。
const colors = {
  primary: '#3b5ccc', background: '#f6f8fb', paper: '#ffffff',
  ink: '#1d2939', muted: '#667085', line: '#e4e7ec',
  success: '#127a5b', warning: '#9a6700', error: '#b42318', info: '#355bb5',
};

export default createTheme({
  palette: {
    mode: 'light',
    primary: { main: colors.primary, light: '#eef2ff', dark: '#2d48a8', contrastText: '#fff' },
    secondary: { main: colors.muted, light: '#f2f4f7' },
    success: { main: colors.success, light: '#eaf7f1', contrastText: '#fff' },
    warning: { main: colors.warning, light: '#fff7e0', contrastText: '#fff' },
    error: { main: colors.error, light: '#feeceb', contrastText: '#fff' },
    info: { main: colors.info, light: '#edf3ff', contrastText: '#fff' },
    text: { primary: colors.ink, secondary: colors.muted, disabled: '#8c96a7' },
    divider: colors.line,
    background: { default: colors.background, paper: colors.paper },
    action: { hover: '#f0f3fa', selected: '#eef2ff', focus: '#e7ecfc' },
    DataGrid: { bg: colors.paper, pinnedBg: colors.background, headerBg: colors.background },
    terminal: { bg: '#1d2939', text: '#e4e7ec' },
    preview: { canvas: '#eef1f6', selection: '#b423181a' },
  },
  typography: {
    fontFamily: '"Segoe UI","PingFang SC","Microsoft YaHei",Arial,sans-serif',
    fontSize: 13,
    h5: { fontWeight: 600, letterSpacing: '-0.02em' },
    h6: { fontWeight: 600, fontSize: '1.15rem' },
    button: { textTransform: 'none', fontWeight: 500 },
  },
  shape: { borderRadius: 8 },
  components: {
    MuiCssBaseline: { styleOverrides: { body: { backgroundColor: colors.background }, '::selection': { backgroundColor: '#dce5ff' } } },
    MuiAppBar: {
      defaultProps: { color: 'inherit', elevation: 0 },
      styleOverrides: { root: { backgroundColor: colors.paper, color: colors.ink, borderBottom: `1px solid ${colors.line}` } },
    },
    MuiPaper: { styleOverrides: { root: { backgroundImage: 'none' } } },
    MuiCard: {
      defaultProps: { variant: 'outlined' },
      styleOverrides: { root: { borderColor: colors.line, boxShadow: 'none' } },
    },
    MuiCardContent: { styleOverrides: { root: { padding: 20, '&:last-child': { paddingBottom: 20 } } } },
    MuiButton: {
      defaultProps: { disableElevation: true },
      styleOverrides: {
        root: { borderRadius: 6, paddingInline: 14 },
        outlined: ({ ownerState, theme }) => (ownerState.color === 'primary' || !ownerState.color ? {
          borderColor: colors.line, color: colors.ink,
          '&:hover': { borderColor: '#c5cddb', backgroundColor: theme.palette.action.hover },
        } : {}),
      },
    },
    MuiIconButton: { styleOverrides: { root: { borderRadius: 6 } } },
    MuiDrawer: { styleOverrides: { paper: { backgroundColor: '#fbfcfe', borderColor: colors.line } } },
    MuiListItemButton: {
      styleOverrides: {
        root: ({ theme }) => ({
          borderRadius: 6, margin: '3px 12px', padding: '10px 12px', color: colors.muted,
          '& .MuiListItemIcon-root': { color: 'inherit', minWidth: 34 },
          '& .MuiListItemText-primary': { fontSize: 13, fontWeight: 500 },
          '&.Mui-selected': { backgroundColor: theme.palette.action.selected, color: colors.primary },
          '&.Mui-selected:hover': { backgroundColor: '#e5ebff' },
          '&.Mui-selected .MuiListItemText-primary': { fontWeight: 600 },
        }),
      },
    },
    MuiOutlinedInput: {
      styleOverrides: {
        root: { borderRadius: 6, backgroundColor: colors.paper, '& .MuiOutlinedInput-notchedOutline': { borderColor: '#d9dfea' } },
        input: ({ ownerState }) => (ownerState.multiline ? {} : { paddingTop: 10, paddingBottom: 10 }),
      },
    },
    MuiTextField: { defaultProps: { size: 'small' } },
    MuiInputLabel: { styleOverrides: { root: { color: colors.muted } } },
    MuiTabs: { styleOverrides: { root: { minHeight: 44 }, indicator: { height: 2 } } },
    MuiTab: { styleOverrides: { root: { minHeight: 44, minWidth: 68, padding: '10px 16px', fontWeight: 500, textTransform: 'none' } } },
    MuiChip: {
      defaultProps: { size: 'small' },
      styleOverrides: {
        root: ({ ownerState, theme }) => {
          const palette = theme.palette[ownerState.color];
          const colored = ownerState.color !== 'default' && palette?.main;
          return {
            borderRadius: 5, fontSize: 12, fontWeight: 500,
            ...(colored ? {
              color: palette.main, backgroundColor: palette.light || alpha(palette.main, 0.08),
              ...(ownerState.variant === 'outlined' ? { borderColor: alpha(palette.main, 0.2) } : {}),
              '&.MuiChip-clickable:hover': { backgroundColor: alpha(palette.main, 0.15) },
            } : {
              color: colors.muted, backgroundColor: colors.background,
              ...(ownerState.variant === 'outlined' ? { borderColor: colors.line } : {}),
            }),
          };
        },
      },
    },
    MuiAlert: {
      styleOverrides: {
        root: { borderRadius: 6 },
        standardSuccess: { backgroundColor: '#eaf7f1', color: colors.success },
        standardWarning: { backgroundColor: '#fff7e0', color: colors.warning },
        standardError: { backgroundColor: '#feeceb', color: colors.error },
        standardInfo: { backgroundColor: '#edf3ff', color: colors.info },
      },
    },
    MuiDialog: {
      defaultProps: { fullWidth: true },
      styleOverrides: { paper: { border: `1px solid ${colors.line}`, boxShadow: '0 16px 64px rgba(29,41,57,0.16)' } },
    },
    MuiDialogTitle: { styleOverrides: { root: { fontSize: 18, fontWeight: 600, padding: '20px 24px 16px' } } },
    MuiDialogContent: { styleOverrides: { root: { paddingTop: 16, '.MuiDialogTitle-root + &': { paddingTop: 16 } } } },
    MuiDialogActions: { styleOverrides: { root: { padding: '12px 24px 20px', gap: 4 } } },
    MuiMenu: { styleOverrides: { paper: { border: `1px solid ${colors.line}`, boxShadow: '0 8px 28px rgba(29,41,57,0.10)' } } },
    MuiTooltip: { styleOverrides: { tooltip: { backgroundColor: colors.ink, borderRadius: 5, fontSize: 12 } } },
    MuiDataGrid: {
      defaultProps: {
        localeText: gridLocaleText, pageSizeOptions: [10, 25, 50],
        initialState: { pagination: { paginationModel: { page: 0, pageSize: 25 } } },
        disableRowSelectionOnClick: true,
      },
      styleOverrides: {
        root: {
          border: 'none', color: colors.ink, '--DataGrid-rowBorderColor': colors.line,
          '& .MuiDataGrid-columnHeader': { backgroundColor: colors.background, color: colors.muted },
          '& .MuiDataGrid-columnHeaderTitle': { fontWeight: 500, fontSize: 12 },
          '& .MuiDataGrid-columnSeparator': { color: colors.line },
          '& .MuiDataGrid-cell': {
            display: 'flex', alignItems: 'center', justifyContent: 'center', textAlign: 'center',
            '& > .MuiStack-root': { width: '100%', justifyContent: 'center' },
          },
          '& .MuiDataGrid-columnHeaderTitleContainer': { justifyContent: 'center' },
          '& .MuiDataGrid-footerContainer': { borderColor: colors.line, color: colors.muted },
        },
      },
    },
  },
});
