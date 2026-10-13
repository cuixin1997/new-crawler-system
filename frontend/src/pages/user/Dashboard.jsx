import { useEffect, useState } from 'react';
import {
  Alert, Box, Card, CardContent, Chip, CircularProgress, Stack, Typography,
} from '@mui/material';
import PeopleIcon from '@mui/icons-material/People';
import GroupWorkIcon from '@mui/icons-material/GroupWork';
import RuleIcon from '@mui/icons-material/Rule';
import OnlinePredictionIcon from '@mui/icons-material/OnlinePrediction';
import { BarChart } from '@mui/x-charts/BarChart';
import { api, fetchApis } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';
import { useNavigate } from 'react-router-dom';
import CrawlerStats from '../../CrawlerStats.jsx';

// 图表三色与下方 chips 语义一致：公开=绿 需登录=橙 限权限组=红
const ACCESS_META = {
  public: { label: '公开', color: '#27ae60' },
  login: { label: '需登录', color: '#e67e22' },
  groups: { label: '限权限组', color: '#c0392b' },
};

function StatCard({ icon, label, value, color = 'primary' }) {
  return (
    <Card sx={{ flex: '1 1 200px', minWidth: 200 }}>
      <CardContent sx={{ display: 'flex', alignItems: 'center', gap: 2 }}>
        <Box sx={{ color: `${color}.main` }}>{icon}</Box>
        <Box>
          <Typography variant="h5" sx={{ fontWeight: 700 }}>{value == null ? '–' : value}</Typography>
          <Typography variant="body2" color="text.secondary">{label}</Typography>
        </Box>
      </CardContent>
    </Card>
  );
}

export default function Dashboard() {
  const nav = useNavigate();
  const [overview, setOverview] = useState(null);
  const [overviewErr, setOverviewErr] = useState('');
  const [overviewErrRet, setOverviewErrRet] = useState(null);
  const [apis, setApis] = useState(null); // null=加载中
  const [apisErr, setApisErr] = useState('');

  useEffect(() => {
    // 权限概览（仅 admin 组）：普通用户 403，正好演示权限体系
    api('Admin.Overview')
      .then(setOverview)
      .catch((e) => {
        setOverviewErr(e.message);
        setOverviewErrRet(e.ret ?? null);
      });
    fetchApis()
      .then((r) => { setApis(r); setApisErr(''); })
      .catch((e) => setApisErr(e.message));
  }, []);

  // 接口权限分布（/apis 公开数据，任何登录用户可看）
  const dist = { public: 0, login: 0, groups: 0 };
  (apis || []).forEach((c) => c.methods.forEach((m) => {
    const a = m.access?.access;
    if (dist[a] != null) dist[a] += 1;
  }));
  const totalApis = (apis || []).reduce((n, c) => n + c.methods.length, 0);

  return (
    <Stack spacing={3}>
      <PageHeader title="数据概览" subtitle="任务执行与平台运行情况（普通用户看到的是自己提交的任务）" />

      {/* 任务/设备统计：所有登录用户可见（普通用户为自己提交的任务） */}
      <CrawlerStats onNav={(t) => nav(t === 'tasks' ? '/user/tasks' : '/user/data')} />

      {/* 平台统计：接口总数所有人可见；用户/组/会话仅 admin（非 admin 显示权限提示） */}
      <Box sx={{ display: 'flex', gap: 2, flexWrap: 'wrap' }}>
        <StatCard icon={<RuleIcon />} label="接口总数" value={apis == null || apisErr ? '–' : totalApis} color="success" />
        {overview && (
          <>
            <StatCard icon={<PeopleIcon />} label="平台用户" value={overview.users} />
            <StatCard icon={<GroupWorkIcon color="warning" />} label="权限组" value={overview.groups} color="warning" />
            <StatCard icon={<OnlinePredictionIcon color="secondary" />} label="在线会话" value={overview.online} color="secondary" />
          </>
        )}
      </Box>
      {overviewErr && (
        <Alert severity={overviewErrRet === 403 ? 'info' : 'warning'}>
          {overviewErrRet === 403
            ? '平台用户 / 权限组 / 在线会话统计仅 admin 组可见——这正是接口权限管控在工作'
            : `权限概览加载失败：${overviewErr}`}
        </Alert>
      )}

      <Card>
        <CardContent>
          <Typography variant="subtitle1" sx={{ fontWeight: 600 }} gutterBottom>
            接口权限分布
          </Typography>
          {apisErr ? (
            <Alert severity="warning">接口清单加载失败：{apisErr}</Alert>
          ) : !apis ? (
            <Box sx={{ display: 'flex', justifyContent: 'center', py: 4 }}><CircularProgress size={28} /></Box>
          ) : (
            <>
              <Typography variant="body2" color="text.secondary" sx={{ mb: 1 }}>
                当前 {apis.length} 个接口类、{Object.values(dist).reduce((a, b) => a + b, 0)} 个接口的访问级别分布
              </Typography>
              <BarChart
                height={300}
                borderRadius={8}
                xAxis={[{ data: Object.keys(dist).map((k) => ACCESS_META[k].label), scaleType: 'band' }]}
                series={Object.keys(dist).map((k) => ({
                  label: ACCESS_META[k].label,
                  color: ACCESS_META[k].color,
                  stack: 'total',
                  data: Object.keys(dist).map((key) => (key === k ? dist[key] : null)),
                  barLabel: 'value',
                }))}
              />
              <Stack direction="row" spacing={1} sx={{ mt: 2 }}>
                <Chip size="small" color="success" label={`🌐 公开 ${dist.public}`} />
                <Chip size="small" color="warning" label={`🔒 需登录 ${dist.login}`} />
                <Chip size="small" color="error" label={`👥 限权限组 ${dist.groups}`} />
              </Stack>
            </>
          )}
        </CardContent>
      </Card>
    </Stack>
  );
}
