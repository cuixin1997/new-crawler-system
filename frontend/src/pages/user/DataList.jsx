import { useEffect, useMemo, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Stack, Tab, Tabs, Typography,
} from '@mui/material';
import DownloadIcon from '@mui/icons-material/Download';
import { DataGrid } from '@mui/x-data-grid';
import { api, fetchApis } from '../../api.js';
import { gridLocaleText, centerCols } from '../../gridLocale.js';
import PageHeader from '../../PageHeader.jsx';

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
    desc: '用户与所属权限组（Admin.UserList，需要 admin 权限——普通账号会看到权限提示）',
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

/** 当前表格数据导出 CSV（带 UTF-8 BOM，Excel 直接打开不乱码） */
function exportCsv(source, rows) {
  const esc = (v) => {
    const s = v == null ? '' : String(v);
    return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  };
  const lines = [
    source.columns.map((c) => esc(c.headerName)).join(','),
    ...rows.map((r) => source.columns.map((c) => esc(r[c.field])).join(',')),
  ];
  const blob = new Blob(['\uFEFF' + lines.join('\r\n')], { type: 'text/csv;charset=utf-8' });
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = `${source.label}.csv`;
  a.click();
  URL.revokeObjectURL(a.href);
}

export default function DataList() {
  const [tab, setTab] = useState(0);
  const [rows, setRows] = useState(null);
  const [err, setErr] = useState('');
  const source = SOURCES[tab];

  useEffect(() => {
    setRows(null);
    setErr('');
    source.load().then(setRows).catch((e) => setErr(e.message));
  }, [source]);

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

  return (
    <Stack>
      <PageHeader
        title="数据展示"
        subtitle="表格支持排序 / 快速筛选 / 分页，右上角可导出当前数据为 CSV（爬虫业务接口就绪后在 SOURCES 中加一个数据源即可）"
        action={
          <Button
            variant="outlined"
            startIcon={<DownloadIcon />}
            disabled={!rows}
            onClick={() => exportCsv(source, rows)}
          >
            导出 CSV
          </Button>
        }
      />
      <Tabs value={tab} onChange={(_, v) => setTab(v)} sx={{ mb: 2 }}>
        {SOURCES.map((s) => (
          <Tab key={s.key} label={s.label} />
        ))}
      </Tabs>
      <Card>
        <CardContent sx={{ height: 620 }}>
          {err ? (
            <Alert severity="error" sx={{ mt: 2 }}>加载失败：{err}</Alert>
          ) : !rows ? (
            <Box sx={{ display: 'flex', justifyContent: 'center', pt: 10 }}>
              <CircularProgress />
            </Box>
          ) : (
            <>
              <Typography variant="caption" color="text.secondary" sx={{ mb: 1, display: 'block' }}>
                {source.desc}
              </Typography>
              <DataGrid
                rows={rows}
                columns={centerCols(columns)}
                pageSizeOptions={[10, 25, 50]}
                initialState={{
                  pagination: { paginationModel: { page: 0, pageSize: 25 } },
                }}
                localeText={gridLocaleText}
                disableRowSelectionOnClick
                sx={{ border: 'none', height: 540 }}
              />
            </>
          )}
        </CardContent>
      </Card>
    </Stack>
  );
}
