import { zhCN } from '@mui/x-data-grid/locales';

/** DataGrid 全局默认文案（中文：分页 / 选中 / 无数据等）——由 theme.js 的 MuiDataGrid.defaultProps 引用 */
export const gridLocaleText = zhCN.components.MuiDataGrid.defaultProps.localeText;

// 注：表格列居中已全局化（theme.js 的 MuiDataGrid.styleOverrides），页面无需再包 centerCols
