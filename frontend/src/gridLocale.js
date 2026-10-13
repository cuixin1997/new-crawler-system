import { zhCN } from '@mui/x-data-grid/locales';

/** DataGrid 自带文案汉化（分页 / 选中 / 无数据等），各表格统一引用 */
export const gridLocaleText = zhCN.components.MuiDataGrid.defaultProps.localeText;

/** 表格列统一居中（表头 + 单元格内容），用法：columns={centerCols(columns)} */
export const centerCols = (cols) => cols.map((c) => ({ ...c, align: 'center', headerAlign: 'center' }));
