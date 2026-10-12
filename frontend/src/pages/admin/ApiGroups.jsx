import { useEffect, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Checkbox, Chip, CircularProgress, Dialog,
  DialogActions, DialogContent, DialogTitle, FormControlLabel, Radio, RadioGroup,
  Stack, TextField, Typography,
} from '@mui/material';
import AddIcon from '@mui/icons-material/Add';
import { api } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';

/** 授权表单：radio 访问级别 + 组勾选 + 保存（kind: 'service' | 'apiGroup'） */
function RuleForm({ groups, rule, onSave }) {
  const [access, setAccess] = useState(rule?.access || 'none');
  const [picked, setPicked] = useState(rule?.allowGroups || []);
  const toggle = (g) => setPicked((p) => (p.includes(g) ? p.filter((x) => x !== g) : [...p, g]));

  return (
    <Stack spacing={1} sx={{ mt: 1 }}>
      <RadioGroup row value={access} onChange={(e) => setAccess(e.target.value)}>
        <FormControlLabel value="none" control={<Radio size="small" />} label="跟随默认（删除规则）" />
        <FormControlLabel value="public" control={<Radio size="small" />} label="🌐 公开" />
        <FormControlLabel value="login" control={<Radio size="small" />} label="🔒 需登录" />
        <FormControlLabel value="groups" control={<Radio size="small" />} label="👥 限权限组" />
      </RadioGroup>
      {access === 'groups' && (
        <Box sx={{ display: 'flex', flexWrap: 'wrap', gap: 0.5 }}>
          {groups.map((g) => (
            <FormControlLabel key={g.name} sx={{ mr: 1 }}
              control={<Checkbox size="small" checked={picked.includes(g.name)}
                onChange={() => toggle(g.name)} />}
              label={g.name} />
          ))}
        </Box>
      )}
      <Button variant="contained" size="small" sx={{ alignSelf: 'flex-start' }}
        onClick={() => onSave(access, picked)}
        disabled={access === 'groups' && picked.length === 0}>
        保存授权
      </Button>
    </Stack>
  );
}

export default function ApiGroups() {
  const [list, setList] = useState(null);
  const [rules, setRules] = useState({ serviceRules: [], apiGroupRules: [] });
  const [groups, setGroups] = useState([]);
  const [err, setErr] = useState('');
  const [addOpen, setAddOpen] = useState(false);
  const [form, setForm] = useState({ name: '', apis: '', desc: '' });
  const [editFor, setEditFor] = useState(null); // { name, apis }
  const [apisText, setApisText] = useState('');

  const reload = () => {
    api('Admin.ApiGroupList').then(setList).catch((e) => setErr(e.message));
    api('Admin.RuleList').then(setRules).catch(() => {});
    api('Admin.GroupList').then(setGroups).catch(() => {});
  };
  useEffect(reload, []);

  const ruleOf = (name) => (rules.apiGroupRules || []).find((r) => r.target === name);

  const add = async () => {
    try {
      await api('Admin.ApiGroupAdd', { ...form, apis: form.apis });
      setAddOpen(false);
      setForm({ name: '', apis: '', desc: '' });
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const saveApis = async () => {
    try {
      await api('Admin.ApiGroupSetApis', { name: editFor, apis: apisText });
      setEditFor(null);
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const del = async (name) => {
    if (!window.confirm(`确定删除 API 分组 ${name}？其授权规则一并删除`)) return;
    try {
      await api('Admin.ApiGroupDel', { name });
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  const saveRule = async (name, access, picked) => {
    try {
      if (access === 'none') await api('Admin.RuleDelApiGroup', { apiGroup: name });
      else await api('Admin.RuleSetApiGroup', { apiGroup: name, access, allowGroups: picked.join(',') });
      reload();
    } catch (e) {
      setErr(e.message);
    }
  };

  return (
    <Stack spacing={2}>
      <PageHeader
        title="API 分组"
        subtitle="把一批接口（支持 类.方法 精确与 类.* 通配）归组批量授权；接口若有接口级规则则优先生效"
        action={<Button variant="contained" startIcon={<AddIcon />} onClick={() => setAddOpen(true)}>新建 API 分组</Button>}
      />
      {err && <Alert severity="error" onClose={() => setErr('')}>{err}</Alert>}
      {!list ? (
        <CircularProgress />
      ) : list.length === 0 ? (
        <Card><CardContent><Typography color="text.secondary">还没有 API 分组，点右上角新建</Typography></CardContent></Card>
      ) : (
        list.map((g) => {
          const rule = ruleOf(g.name);
          return (
            <Card key={g.name}>
              <CardContent>
                <Stack direction="row" alignItems="center" spacing={1} sx={{ mb: 1 }}>
                  <Typography variant="subtitle1" fontWeight={600}>{g.name}</Typography>
                  {rule && (
                    <Chip size="small" color={rule.access === 'public' ? 'success' : rule.access === 'login' ? 'warning' : 'error'}
                      label={rule.access === 'public' ? '已授权：公开' : rule.access === 'login' ? '已授权：需登录' : `已授权：限组 ${rule.allowGroups.join('/')}`}
                      variant="outlined" />
                  )}
                  {!rule && <Chip size="small" label="未配置（默认公开）" variant="outlined" />}
                  <Box sx={{ flexGrow: 1 }} />
                  <Button size="small" variant="outlined"
                    onClick={() => { setEditFor(g.name); setApisText(g.apis.join(',')); }}>编辑成员</Button>
                  <Button size="small" variant="outlined" color="error" onClick={() => del(g.name)}>删除分组</Button>
                </Stack>
                {g.desc && <Typography variant="body2" color="text.secondary" sx={{ mb: 1 }}>{g.desc}</Typography>}
                <Typography variant="body2">
                  成员：<Typography component="code" sx={{ background: '#f2f4f7', px: 0.5, borderRadius: 0.5, fontSize: 13 }}>
                    {g.apis.join(', ')}
                  </Typography>
                </Typography>
                <Typography variant="subtitle2" sx={{ mt: 2, mb: -1 }}>分组授权（对组内全部接口生效）：</Typography>
                <RuleForm groups={groups} rule={rule} onSave={(a, p) => saveRule(g.name, a, p)} />
              </CardContent>
            </Card>
          );
        })
      )}

      <Dialog open={addOpen} onClose={() => setAddOpen(false)} maxWidth="sm" fullWidth>
        <DialogTitle>新建 API 分组</DialogTitle>
        <DialogContent sx={{ pt: '16px !important', display: 'grid', gap: 2 }}>
          <TextField label="分组名（如：爬虫接口）" size="small" value={form.name}
            onChange={(e) => setForm({ ...form, name: e.target.value })} />
          <TextField label="接口列表（逗号分隔，如 Crawler.*,Report.Export）" size="small"
            value={form.apis} onChange={(e) => setForm({ ...form, apis: e.target.value })}
            helperText="支持 类.方法 精确匹配与 类.* 整类通配（忽略大小写）" />
          <TextField label="说明（可选）" size="small" value={form.desc}
            onChange={(e) => setForm({ ...form, desc: e.target.value })} />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setAddOpen(false)}>取消</Button>
          <Button variant="contained" onClick={add} disabled={!form.name.trim() || !form.apis.trim()}>创建</Button>
        </DialogActions>
      </Dialog>

      <Dialog open={!!editFor} onClose={() => setEditFor(null)} maxWidth="sm" fullWidth>
        <DialogTitle>编辑成员：{editFor}</DialogTitle>
        <DialogContent sx={{ pt: '16px !important' }}>
          <TextField label="接口列表（逗号分隔）" size="small" fullWidth value={apisText}
            onChange={(e) => setApisText(e.target.value)} />
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setEditFor(null)}>取消</Button>
          <Button variant="contained" onClick={saveApis}>保存</Button>
        </DialogActions>
      </Dialog>
    </Stack>
  );
}
