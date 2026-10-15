import { useEffect, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Checkbox, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, Divider, FormControlLabel, IconButton, Stack, TextField, Tooltip,
  Typography,
} from '@mui/material';
import AddIcon from '@mui/icons-material/Add';
import SecurityIcon from '@mui/icons-material/Security';
import EditIcon from '@mui/icons-material/Edit';
import DeleteIcon from '@mui/icons-material/Delete';
import { DataGrid } from '@mui/x-data-grid';
import { api, fetchApis } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';
import { useToast, useConfirm } from '../../feedback.jsx';

/** 权限组管理：新建组、改说明、删组；每组可勾选可用的接口（设置权限） */
export default function Groups() {
  const toast = useToast();
  const confirm = useConfirm();
  const [rows, setRows] = useState(null);
  const [users, setUsers] = useState(null); // null=未加载完（用户数列显示占位）
  const [err, setErr] = useState('');
  const [addOpen, setAddOpen] = useState(false);
  const [form, setForm] = useState({ name: '', desc: '' });
  const [addErr, setAddErr] = useState('');
  const [addLoading, setAddLoading] = useState(false);
  const [descFor, setDescFor] = useState(null);
  const [desc, setDesc] = useState('');
  const [descErr, setDescErr] = useState('');
  const [descLoading, setDescLoading] = useState(false);

  // 设置权限弹窗：全部可配置接口（按类分组）+ 当前勾选
  const [permFor, setPermFor] = useState(null); // 目标权限组
  const [permClasses, setPermClasses] = useState(null); // [{cls,title,methods:[{service,title}]}]
  const [selected, setSelected] = useState(new Set());
  const [permErr, setPermErr] = useState('');
  const [saving, setSaving] = useState(false);

  const reload = () => {
    api('Admin.GroupList').then(setRows).catch((e) => setErr(e.message));
    api('Admin.UserList').then(setUsers).catch(() => {});
  };
  // 显式包一层，防 reload 被改成返回 Promise 时被 React 当清理函数调用
  useEffect(() => { reload(); }, []);

  const openAdd = () => {
    setForm({ name: '', desc: '' });
    setAddErr('');
    setAddOpen(true);
  };

  const add = async () => {
    setAddLoading(true);
    setAddErr('');
    try {
      await api('Admin.GroupAdd', { name: form.name.trim(), desc: form.desc });
      setAddOpen(false);
      toast(`权限组「${form.name.trim()}」已创建`);
      reload();
    } catch (e) {
      setAddErr(e.message); // 显示在弹窗内（页面级 Alert 会被弹窗遮住）
    } finally {
      setAddLoading(false);
    }
  };

  const del = async (name) => {
    if (!(await confirm({
      title: '删除权限组',
      content: `确定删除权限组「${name}」？\n组下仍有用户时会被拒绝。`,
      danger: true,
      confirmText: '删除',
    }))) return;
    try {
      await api('Admin.GroupDel', { name });
      toast(`权限组「${name}」已删除`);
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const openDesc = (row) => {
    setDescFor(row.name);
    setDesc(row.desc || '');
    setDescErr('');
  };

  const saveDesc = async () => {
    setDescLoading(true);
    setDescErr('');
    try {
      await api('Admin.GroupSetDesc', { name: descFor, desc });
      setDescFor(null);
      toast('组说明已更新');
      reload();
    } catch (e) {
      setDescErr(e.message); // 显示在弹窗内
    } finally {
      setDescLoading(false);
    }
  };

  /** 打开设置权限：拉全部接口清单（过滤掉权限由框架内置固定的），按组当前勾选预填 */
  const openPerm = async (group) => {
    setPermFor(group);
    setSelected(new Set());
    setPermErr('');
    let classes = permClasses;
    if (!classes) {
      try {
        const raw = await fetchApis();
        classes = raw
          .map((c) => ({
            cls: c.class,
            title: c.title,
            methods: c.methods.filter((m) => !(m.access && String(m.access.source || '').startsWith('内置'))),
          }))
          .filter((c) => c.methods.length > 0);
        setPermClasses(classes);
      } catch (e) {
        setPermErr(`接口清单加载失败：${e.message}`);
        return;
      }
    }
    const s = new Set();
    for (const p of group.apis || []) {
      if (p === '*') {
        classes.forEach((c) => c.methods.forEach((m) => s.add(m.service)));
      } else if (p.endsWith('.*')) {
        const cls = p.slice(0, -2).toLowerCase();
        classes.filter((c) => c.cls.toLowerCase() === cls)
          .forEach((c) => c.methods.forEach((m) => s.add(m.service)));
      } else {
        s.add(p);
      }
    }
    setSelected(s);
  };

  const toggle = (service) => setSelected((prev) => {
    const n = new Set(prev);
    if (n.has(service)) n.delete(service);
    else n.add(service);
    return n;
  });

  const toggleClass = (c) => setSelected((prev) => {
    const n = new Set(prev);
    const all = c.methods.every((m) => n.has(m.service));
    c.methods.forEach((m) => (all ? n.delete(m.service) : n.add(m.service)));
    return n;
  });

  const savePerm = async () => {
    if (!permClasses || !permFor) return;
    setSaving(true);
    setPermErr('');
    try {
      // 仍被勾选完整覆盖的通配符授权（* / 类.*）按原样保留，避免一次「打开→保存」
      // 把通配符静默替换成固定清单，丢失对未来新增接口的覆盖；
      // 不再完整覆盖的通配符降级为当前勾选的具体清单（与取消勾选的语义一致）
      const result = new Set();
      for (const p of permFor.apis || []) {
        if (p === '*') {
          if (permClasses.every((c) => c.methods.every((m) => selected.has(m.service)))) {
            result.add('*');
          }
        } else if (p.endsWith('.*')) {
          const cls = p.slice(0, -2).toLowerCase();
          const target = permClasses.filter((c) => c.cls.toLowerCase() === cls);
          // 该类没有可配置接口时无法在界面上表达，保守保留原授权
          if (target.length === 0 || target.every((c) => c.methods.every((m) => selected.has(m.service)))) {
            result.add(p);
          }
        } else if (selected.has(p)) {
          result.add(p);
        }
      }
      for (const svc of selected) {
        if (result.has('*')) break;
        const cls = svc.split('.')[0].toLowerCase();
        if ([...result].some((p) => p.endsWith('.*') && p.slice(0, -2).toLowerCase() === cls)) continue;
        result.add(svc);
      }
      await api('Admin.GroupSetApis', { name: permFor.name, apis: [...result].join(',') });
      setPermFor(null);
      toast(`已保存「${permFor.name}」的接口权限（${result.size} 项）`);
      reload();
    } catch (e) {
      setPermErr(e.message); // 显示在弹窗内
    } finally {
      setSaving(false);
    }
  };

  const columns = [
    { field: 'name', headerName: '组名', width: 180, renderCell: (p) => (
      <Stack direction="row" spacing={1} sx={{ alignItems: 'center' }}>
        <Typography variant="body2" component="span">{p.value}</Typography>
        {p.value === 'admin' && <Chip label="内置超管" color="warning" variant="outlined" />}
      </Stack>
    ) },
    { field: 'desc', headerName: '说明', flex: 1 },
    { field: 'apis', headerName: '接口权限', width: 160, valueGetter: (v, row) =>
      (row.name === 'admin' ? '全部（超管默认）' : `${(row.apis || []).length} 个接口`) },
    { field: 'count', headerName: '用户数', width: 90, valueGetter: (v, row) =>
      (users ? users.filter((u) => u.group === row.name).length : '…') },
    { field: 'op', headerName: '操作', width: 150, sortable: false, renderCell: (p) => (
      <Stack direction="row" spacing={0.5}>
        <Tooltip title="设置接口权限"><span>
          <IconButton size="small" color="primary" disabled={p.row.name === 'admin'}
            onClick={() => openPerm(p.row)}>
            <SecurityIcon fontSize="small" />
          </IconButton>
        </span></Tooltip>
        <Tooltip title="修改组说明">
          <IconButton size="small" onClick={() => openDesc(p.row)}>
            <EditIcon fontSize="small" />
          </IconButton>
        </Tooltip>
        <Tooltip title="删除权限组（组下仍有用户时不可删）"><span>
          <IconButton size="small" color="error" disabled={p.row.name === 'admin'}
            onClick={() => del(p.row.name)}>
            <DeleteIcon fontSize="small" />
          </IconButton>
        </span></Tooltip>
      </Stack>
    ) },
  ];

  return (
    <Stack spacing={2}>
      <PageHeader
        title="权限组管理"
        subtitle="每个权限组勾选可用的接口；组内用户登录后可调用勾选的接口；未被任何组勾选的接口默认公开；admin 默认拥有全部权限"
        action={<Button variant="contained" startIcon={<AddIcon />} onClick={openAdd}>新建权限组</Button>}
      />
      {err && <Alert severity="error" onClose={() => setErr('')}>{err}</Alert>}
      <Card>
        <CardContent sx={{ height: 520, display: 'flex', flexDirection: 'column' }}>
          {!rows ? (
            <Box sx={{ flexGrow: 1, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
              <CircularProgress />
            </Box>
          ) : (
            <DataGrid
              rows={rows.map((g) => ({ ...g, id: g.name }))}
              columns={columns}
              pageSizeOptions={[10, 25]}
              sx={{ flex: 1, minWidth: 0 }}
            />
          )}
        </CardContent>
      </Card>

      <Dialog open={addOpen} onClose={() => setAddOpen(false)} maxWidth="xs">
        <DialogTitle>新建权限组</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2 }}>
          {addErr && <Alert severity="error">{addErr}</Alert>}
          <TextField label="组名（如：爬虫组）" value={form.name}
            onChange={(e) => setForm({ ...form, name: e.target.value })} />
          <TextField label="说明（可选）" value={form.desc}
            onChange={(e) => setForm({ ...form, desc: e.target.value })} />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setAddOpen(false)}>取消</Button>
          <Button variant="contained" onClick={add} disabled={!form.name.trim() || addLoading}>
            {addLoading ? '创建中...' : '创建'}
          </Button>
        </DialogActions>
      </Dialog>

      <Dialog open={!!descFor} onClose={() => setDescFor(null)} maxWidth="xs">
        <DialogTitle>修改说明：{descFor}</DialogTitle>
        <DialogContent>
          {descErr && <Alert severity="error" sx={{ mb: 2 }}>{descErr}</Alert>}
          <TextField label="组说明" fullWidth value={desc} onChange={(e) => setDesc(e.target.value)} />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setDescFor(null)}>取消</Button>
          <Button variant="contained" onClick={saveDesc} disabled={descLoading}>
            {descLoading ? '保存中...' : '保存'}
          </Button>
        </DialogActions>
      </Dialog>

      <Dialog open={!!permFor} onClose={() => setPermFor(null)} maxWidth="md">
        <DialogTitle>设置接口权限：{permFor?.name}</DialogTitle>
        <DialogContent dividers sx={{ maxHeight: 480, overflow: 'auto' }}>
          {permErr && <Alert severity="error" sx={{ mb: 2 }}>{permErr}</Alert>}
          <Typography variant="body2" color="text.secondary" sx={{ mb: 2 }}>
            勾选该组可用的接口（支持整类全选）。接口一旦被任何组勾选，就只有勾选它的组（登录后）能调用；
            未被任何组勾选的接口对所有人公开；admin 组默认全部权限，无需在此设置。
          </Typography>
          {!permClasses ? (permErr ? null : <CircularProgress size={24} />) : permClasses.map((c) => (
            <Box key={c.cls} sx={{ mb: 2 }}>
              <Stack direction="row" spacing={1} sx={{ mb: 0.5, alignItems: 'center' }}>
                <Checkbox size="small"
                  checked={c.methods.every((m) => selected.has(m.service))}
                  indeterminate={c.methods.some((m) => selected.has(m.service))
                    && !c.methods.every((m) => selected.has(m.service))}
                  onChange={() => toggleClass(c)} />
                <Typography variant="subtitle2">{c.cls}</Typography>
                <Typography variant="caption" color="text.secondary">{c.title}（整类全选）</Typography>
              </Stack>
              <Box sx={{ pl: 4, display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(320px, 1fr))' }}>
                {c.methods.map((m) => (
                  <FormControlLabel key={m.service} sx={{ m: 0 }}
                    label={(
                      <Typography variant="body2" noWrap>
                        <code>{m.service}</code>
                        {m.title && m.title !== m.service ? ` — ${m.title}` : ''}
                      </Typography>
                    )}
                    control={<Checkbox size="small" checked={selected.has(m.service)} onChange={() => toggle(m.service)} />} />
                ))}
              </Box>
              <Divider />
            </Box>
          ))}
          {permClasses && !permClasses.length && (
            <Typography variant="body2" color="text.secondary">
              暂无可配置接口（登录/管理/数据库等接口权限由框架内置固定）
            </Typography>
          )}
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setPermFor(null)}>取消</Button>
          <Button variant="contained" onClick={savePerm} disabled={saving || !permClasses}>
            {saving ? '保存中...' : `保存${selected.size > 0 ? `（已选 ${selected.size} 个）` : '（清空权限）'}`}
          </Button>
        </DialogActions>
      </Dialog>
    </Stack>
  );
}
