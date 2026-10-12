import { useEffect, useMemo, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Chip, CircularProgress, Dialog, DialogActions,
  DialogContent, DialogTitle, FormControlLabel, Radio, RadioGroup, Checkbox, Stack,
  Tab, Tabs, Typography,
} from '@mui/material';
import { DataGrid } from '@mui/x-data-grid';
import { api, fetchApis } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';

const ACCESS_TEXT = { public: '🌐 公开', login: '🔒 需登录', groups: '👥 限组' };

function AccessChip({ access, allowGroups, source }) {
  if (!access || access === 'public') return <Chip size="small" color="success" label="🌐 公开" variant="outlined" />;
  if (access === 'login') return <Chip size="small" color="warning" label="🔒 需登录" variant="outlined" />;
  return <Chip size="small" color="error" label={`👥 ${(allowGroups || []).join('/')}`} variant="outlined" />;
}

/** 配置对话框：radio 访问级别 + 组勾选（复用 API 分组页的表单逻辑） */
function RuleDialog({ open, target, rule, groups, onClose, onSave }) {
  const [access, setAccess] = useState(rule ? rule.access : 'none');
  const [picked, setPicked] = useState(rule?.allowGroups || []);
  useEffect(() => {
    setAccess(rule ? rule.access : 'none');
    setPicked(rule?.allowGroups || []);
  }, [target, rule]);
  const toggle = (g) => setPicked((p) => (p.includes(g) ? p.filter((x) => x !== g) : [...p, g]));

  return (
    <Dialog open={open} onClose={onClose} maxWidth="xs" fullWidth>
      <DialogTitle>配置接口权限：<code>{target}</code></DialogTitle>
      <DialogContent sx={{ pt: '16px !important' }}>
        <RadioGroup value={access} onChange={(e) => setAccess(e.target.value)}>
          <FormControlLabel value="none" control={<Radio size="small" />} label="跟随默认（删除接口级规则）" />
          <FormControlLabel value="public" control={<Radio size="small" />} label="🌐 公开" />
          <FormControlLabel value="login" control={<Radio size="small" />} label="🔒 需登录" />
          <FormControlLabel value="groups" control={<Radio size="small" />} label="👥 限权限组" />
        </RadioGroup>
        {access === 'groups' && (
          <Box sx={{ display: 'flex', flexWrap: 'wrap', gap: 0.5, mt: 1 }}>
            {groups.map((g) => (
              <FormControlLabel key={g.name} control={<Checkbox size="small"
                checked={picked.includes(g.name)} onChange={() => toggle(g.name)} />} label={g.name} />
            ))}
          </Box>
        )}
      </DialogContent>
      <DialogActions>
        <Button onClick={onClose}>取消</Button>
        <Button variant="contained" disabled={access === 'groups' && picked.length === 0}
          onClick={() => onSave(access, picked)}>保存</Button>
      </DialogActions>
    </Dialog>
  );
}

export default function Authorize() {
  const [apis, setApis] = useState([]);
  const [rules, setRules] = useState({ serviceRules: [], apiGroupRules: [] });
  const [groups, setGroups] = useState([]);
  const [err, setErr] = useState('');
  const [tab, setTab] = useState(0);
  const [target, setTarget] = useState(null); // 当前配置的 service

  const reload = () => {
    api('Admin.RuleList').then(setRules).catch(() => {});
    api('Admin.GroupList').then(setGroups).catch(() => {});
  };
  useEffect(() => {
    fetchApis().then(setApis).catch((e) => setErr(e.message));
    reload();
  }, []);

  const ruleMap = useMemo(() => {
    const m = {};
    (rules.serviceRules || []).forEach((r) => { m[r.target.toLowerCase()] = r; });
    return m;
  }, [rules]);

  const save = async (access, picked) => {
    try {
      if (access === 'none') await api('Admin.RuleDelService', { service: target });
      else await api('Admin.RuleSetService', { service: target, access, allowGroups: picked.join(',') });
      setTarget(null);
      reload();
    } catch (e) {
      setErr(e.message);
      setTarget(null);
    }
  };

  // 按接口类分组渲染多个表
  const classes = apis;
  const current = classes[tab] || { class: '', methods: [] };
  const ruleOf = (svc) => ruleMap[svc.toLowerCase()];

  const columns = [
    { field: 'service', headerName: '接口', width: 220 },
    { field: 'title', headerName: '标题', width: 160 },
    { field: 'access', headerName: '生效权限', width: 180, renderCell: (p) => (
      <Stack>
        <AccessChip access={p.row.acc?.access} allowGroups={p.row.acc?.allowGroups} />
        <Typography variant="caption" color="text.secondary">{p.row.acc?.source}</Typography>
      </Stack>
    ) },
    { field: 'hasRule', headerName: '接口级规则', width: 120, valueGetter: (v, row) => (ruleOf(row.service) ? '已配置' : '—'),
      renderCell: (p) => p.value === '已配置'
        ? <Chip size="small" color="primary" label="已配置" />
        : <Typography variant="body2" color="text.secondary">—</Typography> },
    { field: 'op', headerName: '操作', width: 120, sortable: false, renderCell: (p) => (
      <Button size="small" variant="outlined" onClick={() => setTarget(p.row.service)}>配置</Button>
    ) },
  ];

  return (
    <Stack spacing={2}>
      <PageHeader
        title="接口授权"
        subtitle="精确配置单个接口的访问权限（优先级最高，覆盖 API 分组规则）；未配置的接口走分组规则或默认公开"
      />
      {err && <Alert severity="error" onClose={() => setErr('')}>{err}</Alert>}
      <Tabs value={tab} onChange={(_, v) => setTab(v)}>
        {classes.map((c) => (
          <Tab key={c.class} label={`${c.class}（${c.methods.length}）`} />
        ))}
      </Tabs>
      <Card>
        <CardContent sx={{ height: 620 }}>
          {!apis.length ? (
            <CircularProgress />
          ) : (
            <DataGrid
              rows={current.methods.map((m) => ({ ...m, id: m.service, acc: m.access }))}
              columns={columns}
              pageSizeOptions={[10, 25, 50]}
              initialState={{ pagination: { paginationModel: { page: 0, pageSize: 25 } } }}
              sx={{ border: 'none', height: 540 }}
            />
          )}
        </CardContent>
      </Card>
      <RuleDialog open={!!target} target={target} groups={groups} rule={target ? ruleOf(target) : null}
        onClose={() => setTarget(null)} onSave={save} />
    </Stack>
  );
}
