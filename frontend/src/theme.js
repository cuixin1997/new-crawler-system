import { createTheme } from '@mui/material/styles';
import { gridLocaleText } from './gridLocale.js';

/**
 * 全局主题与组件默认值。
 * 原则：全站一致的配置只在这里定义一次，页面里只写「与默认值不同」的部分。
 * 当前全局默认：DataGrid（中文文案/分页 10·25·50/初始每页 25/点行不选中/无边框）、
 * TextField size="small"、Dialog fullWidth、Chip size="small"、DialogContent 顶部间距 16px。
 */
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
    // 全站表格统一：中文文案、分页档位、初始每页 25、点行不选中、去外框、单元格与表头一律居中。
    // 需要不同的页面显式传参覆盖（如 Groups 用 [10, 25]）；个别列要左/右对齐需用 sx 显式覆盖
    MuiDataGrid: {
      defaultProps: {
        localeText: gridLocaleText,
        pageSizeOptions: [10, 25, 50],
        initialState: { pagination: { paginationModel: { page: 0, pageSize: 25 } } },
        disableRowSelectionOnClick: true,
      },
      styleOverrides: {
        root: {
          border: 'none',
          // 与内置 .cell--textLeft 同结构选择器，styleOverrides 注入在后故稳定生效。
          // v9 单元格默认 display:block，内容贴顶——改 flex 才能水平+垂直双向居中
          '& .MuiDataGrid-cell': {
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'center',
            textAlign: 'center',
            // renderCell 里的块级 Stack 不吃 text-align：撑满格宽后自身居中，自定义内容同样自动居中
            '& > .MuiStack-root': {
              width: '100%',
              justifyContent: 'center',
            },
          },
          '& .MuiDataGrid-columnHeaderTitleContainer': {
            justifyContent: 'center',
          },
        },
      },
    },
    // 管理台密度：输入框统一小尺寸（个别需要大的显式传 size）
    MuiTextField: {
      defaultProps: { size: 'small' },
    },
    // 弹窗统一贴边撑满，宽度档位由各弹窗的 maxWidth 决定
    MuiDialog: {
      defaultProps: { fullWidth: true },
    },
    MuiChip: {
      defaultProps: { size: 'small' },
    },
  },
});
