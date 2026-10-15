import { useEffect, useMemo, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, IconButton,
  InputAdornment, Stack, Tab, Tabs, TextField, Typography,
} from '@mui/material';
import DownloadIcon from '@mui/icons-material/Download';
import RefreshIcon from '@mui/icons-material/Refresh';
import SearchIcon from '@mui/icons-material/Search';
import ClearIcon from '@mui/icons-material/Clear';
import { DataGrid } from '@mui/x-data-grid';
import { api, fetchApis, getLoginUser } from '../../api.js';
import { gridLocaleText, centerCols } from '../../gridLocale.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast } from '../../feedback.jsx';

// 数据源定义：爬虫业务接口就绪后，在这里加一个 tab 即可接入新数据表
const SOURCES = [
  {
    key: 'apis',
    label: '接口数据',
    desc: '全部对外接口及生效权限（数据来自公开端点 /apis，任何登录用户可看）',
    load: async () => {
      const classes = await fetchApis();
      return classes.flatMap((c) =>
        c.methods.map((m) => ({
          id: m.service,
          service: m.service,
          title: m.title,
          cls: c.class,
          desc: m.desc,
          access: m.access?.access === 'public' ? '公开'
            : m.access?.access === 'login' ? '需登录'
            : `限组：${(m.access?.allowGroups || []).join('/')}`,
        })),
      );
    },
    columns: [
      { field: 'service', headerName: '接口', width: 210 },
      { field: 'title', headerName: '标题', width: 150 },
      { field: 'cls', headerName: '接口类', width: 110 },
      { field: 'access', headerName: '生效权限', width: 160 },
      { field: 'desc', headerName: '说明', flex: 1, sortable: false },
    ],
  },
  {
    key: 'users',
    label: '平台用户',
    adminOnly: true, // Admin.UserList 仅 admin 可调，普通用户不显示该 Tab
    desc: '用户与所属权限组（Admin.UserList，仅 admin 组可见）',
    load: async () => {
      const users = await api('Admin.UserList');
      return users.map((u) => ({
        id: u.username,
        username: u.username,
        group: u.group,
        createdAt: u.createdAt || null, // 原始秒级时间戳，保证按时间排序；展示用 valueFormatter
      }));
    },
    columns: [
      { field: 'username', headerName: '用户名', width: 180 },
      { field: 'group', headerName: '权限组', width: 160 },
      { field: 'createdAt', headerName: '创建时间', flex: 1, valueFormatter: (v) =>
        v ? new Date(v * 1000).toLocaleString() : '-' },
    ],
  },
];

function AccessChip({ value }) {
  const color = value === '公开' ? 'success' : value === '需登录' ? 'warning' : 'error';
  return <Chip label={value} color={color} size="small" variant="outlined" />;
}

/** 当前表格数据导出 CSV（带 UTF-8 BOM，Excel 直接打开不乱码）；导出值与表格展示一致（走列的 valueFormatter） */
function exportCsv(source, rows) {
  const esc = (v) => {
    const s = v == null ? '' : String(v);
    return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  };
  const cell = (r, c) => (c.valueFormatter ? c.valueFormatter(r[c.field], r) : r[c.field]);
  const lines = [
    source.columns.map((c) => esc(c.headerName)).join(','),
    ...rows.map((r) => source.columns.map((c) => esc(cell(r, c))).join(',')),
  ];
  const blob = new Blob(['\uFEFF' + lines.join('\r\n')], { type: 'text/csv;charset=utf-8' });
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = `${source.label}.csv`;
  a.click();
  URL.revokeObjectURL(a.href);
}

export default function DataList() {
  const toast = useToast();
  const isAdmin = getLoginUser().group === 'admin';
  const sources = useMemo(() => SOURCES.filter((s) => !s.adminOnly || isAdmin), [isAdmin]);
  const [tab, setTab] = useState(0);
  const [rows, setRows] = useState(null);
  const [err, setErr] = useState('');
  const [q, setQ] = useState('');
  const [updatedAt, setUpdatedAt] = useState(0);
  const source = sources[Math.min(tab, sources.length - 1)];

  const load = () => {
    setRows(null);
    setErr('');
    source.load()
      .then((r) => { setRows(r); setUpdatedAt(Date.now()); })
      .catch((e) => setErr(e.message));
  };
  useEffect(() => { load(); }, [source]);

  const columns = useMemo(
    () =>
      source.key === 'apis'
        ? source.columns.map((c) =>
            c.field === 'access'
              ? { ...c, renderCell: (p) => <AccessChip value={p.value} /> }
              : c,
          )
        : source.columns,
    [source],
  );

  // 页面级快速筛选：任一列的展示值包含关键字即命中
  const qTrim = q.trim().toLowerCase();
  const visible = !rows ? [] : rows.filter((r) => !qTrim
    || source.columns.some((c) => String(c.valueFormatter ? c.valueFormatter(r[c.field], r) : r[c.field] ?? '')
      .toLowerCase()
      .includes(qTrim)));

  return (
    <Stack>
      <PageHeader
        title="数据展示"
        subtitle="表格支持排序 / 筛选 / 分页，可导出当前数据为 CSV（爬虫业务接口就绪后在 SOURCES 中加一个数据源即可）"
        action={
          <Stack direction="row" spacing={1}>
            <Button variant="outlined" startIcon={<RefreshIcon />} onClick={load}>刷新</Button>
            <Button variant="outlined" startIcon={<DownloadIcon />} disabled={!rows}
              onClick={() => { exportCsv(source, rows); toast(`已导出 ${rows.length} 行到 CSV`); }}>
              导出 CSV
            </Button>
          </Stack>
        }
      />
      <Tabs value={Math.min(tab, sources.length - 1)} onChange={(_, v) => { setTab(v); setQ(''); }} sx={{ mb: 2 }}>
        {sources.map((s) => (
          <Tab key={s.key} label={s.label} />
        ))}
      </Tabs>
      <Card>
        <CardContent sx={{ height: 620, display: 'flex', flexDirection: 'column' }}>
          {err ? (
            <Alert severity="error" sx={{ mt: 2 }}>加载失败：{err}</Alert>
          ) : !rows ? (
            <Box sx={{ flexGrow: 1, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
              <CircularProgress />
            </Box>
          ) : (
            <>
              <Stack direction="row" spacing={2} sx={{ mb: 1, alignItems: 'center', flexWrap: 'wrap' }}>
                <Typography variant="caption" color="text.secondary">
                  {source.desc}
                </Typography>
                <Typography variant="caption" color="text.disabled" sx={{ ml: 'auto' }}>
                  共 {rows.length} 条{qTrim ? `，匹配 ${visible.length} 条` : ''}
                  {updatedAt ? ` · 更新于 ${new Date(updatedAt).toLocaleTimeString()}` : ''}
                </Typography>
                <TextField
                  size="small" placeholder="快速筛选…" sx={{ width: 200 }} value={q}
                  onChange={(e) => setQ(e.target.value)}
                  slotProps={{
                    input: {
                      startAdornment: <InputAdornment position="start"><SearchIcon fontSize="small" /></InputAdornment>,
                      endAdornment: q && (
                        <InputAdornment position="end">
                          <IconButton size="small" onClick={() => setQ('')}><ClearIcon fontSize="small" /></IconButton>
                        </InputAdornment>
                      ),
                    },
                  }}
                />
              </Stack>
              <DataGrid
                rows={visible}
                columns={centerCols(columns)}
                pageSizeOptions={[10, 25, 50]}
                initialState={{
                  pagination: { paginationModel: { page: 0, pageSize: 25 } },
                }}
                localeText={gridLocaleText}
                disableRowSelectionOnClick
                sx={{ border: 'none', flex: 1, minWidth: 900 }}
              />
            </>
          )}
        </CardContent>
      </Card>
    </Stack>
  );
}
