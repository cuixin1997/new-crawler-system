import { useEffect, useState } from 'react';
import {
  Box, Card, CardContent, CircularProgress, Typography, Chip, Stack, Alert,
} from '@mui/material';
import PeopleIcon from '@mui/icons-material/People';
import GroupWorkIcon from '@mui/icons-material/GroupWork';
import RuleIcon from '@mui/icons-material/Rule';
import OnlinePredictionIcon from '@mui/icons-material/OnlinePrediction';
import { BarChart } from '@mui/x-charts/BarChart';
import { api, fetchApis } from '../api.js';

const ACCESS_LABEL = { public: '公开', login: '需登录', groups: '限权限组' };

function StatCard({ icon, label, value, color = 'primary' }) {
  return (
    <Card sx={{ flex: '1 1 200px', minWidth: 200 }}>
      <CardContent sx={{ display: 'flex', alignItems: 'center', gap: 2 }}>
        <Box sx={{ color: `${color}.main` }}>{icon}</Box>
        <Box>
          <Typography variant="h5" fontWeight={700}>{value}</Typography>
          <Typography variant="body2" color="text.secondary">{label}</Typography>
        </Box>
      </CardContent>
    </Card>
  );
}

export default function Dashboard() {
  const [overview, setOverview] = useState(null);
  const [overviewErr, setOverviewErr] = useState('');
  const [apis, setApis] = useState([]);

  useEffect(() => {
    // 权限概览（仅 admin 组）：非管理员显示权限提示，正好演示权限体系
    api('Admin.Overview')
      .then(setOverview)
      .catch((e) => setOverviewErr(e.message));
    fetchApis().then(setApis).catch(() => {});
  }, []);

  // 接口权限分布（/apis 公开数据，任何登录用户可看）
  const dist = { public: 0, login: 0, groups: 0 };
  apis.forEach((c) => c.methods.forEach((m) => {
    const a = m.access?.access;
    if (dist[a] != null) dist[a] += 1;
  }));

  return (
    <Stack spacing={3}>
      <Box>
        <Typography variant="h6">数据概览</Typography>
        <Typography variant="body2" color="text.secondary">
          爬虫任务与平台运行情况（爬虫业务接口就绪后，此处接入任务/数据统计）
        </Typography>
      </Box>

      {overviewErr ? (
        <Alert severity="info">
          权限概览需要 admin 组账号（当前账号无权查看：{overviewErr}）——这正是接口权限管控在工作
        </Alert>
      ) : !overview ? (
        <CircularProgress size={28} />
      ) : (
        <Box sx={{ display: 'flex', gap: 2, flexWrap: 'wrap' }}>
          <StatCard icon={<PeopleIcon />} label="平台用户" value={overview.users} />
          <StatCard icon={<GroupWorkIcon color="warning" />} label="权限组" value={overview.groups} color="warning" />
          <StatCard icon={<RuleIcon color="success" />} label="接口级规则" value={overview.serviceRules} color="success" />
          <StatCard icon={<OnlinePredictionIcon color="secondary" />} label="在线会话" value={overview.online} color="secondary" />
        </Box>
      )}

      <Card>
        <CardContent>
          <Typography variant="subtitle1" fontWeight={600} gutterBottom>
            接口权限分布
          </Typography>
          <Typography variant="body2" color="text.secondary" sx={{ mb: 1 }}>
            当前 {apis.length} 个接口类、{Object.values(dist).reduce((a, b) => a + b, 0)} 个接口的访问级别分布
          </Typography>
          <BarChart
            height={300}
            borderRadius={8}
            xAxis={[{ data: Object.keys(dist).map((k) => ACCESS_LABEL[k]), scaleType: 'band' }]}
            series={[{ data: Object.values(dist), label: '接口数', barLabel: 'value' }]}
          />
          <Stack direction="row" spacing={1} sx={{ mt: 2 }}>
            <Chip size="small" color="success" label={`🌐 公开 ${dist.public}`} />
            <Chip size="small" color="warning" label={`🔒 需登录 ${dist.login}`} />
            <Chip size="small" color="error" label={`👥 限权限组 ${dist.groups}`} />
          </Stack>
        </CardContent>
      </Card>
    </Stack>
  );
}
