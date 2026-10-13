import { useEffect, useState } from 'react';
import {
  Alert, Box, Button, Card, CardContent, Stack, Typography,
} from '@mui/material';
import PeopleIcon from '@mui/icons-material/People';
import GroupWorkIcon from '@mui/icons-material/GroupWork';
import OnlinePredictionIcon from '@mui/icons-material/OnlinePrediction';
import RuleIcon from '@mui/icons-material/Rule';
import RefreshIcon from '@mui/icons-material/Refresh';
import { useNavigate } from 'react-router-dom';
import { api, fetchApis } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';
import CrawlerStats from '../../CrawlerStats.jsx';

function StatCard({ icon, label, value, onClick }) {
  return (
    <Card sx={{ flex: '1 1 200px', minWidth: 200, cursor: onClick ? 'pointer' : 'default' }}
      onClick={onClick}>
      <CardContent sx={{ display: 'flex', alignItems: 'center', gap: 2 }}>
        <Box sx={{ color: 'primary.main' }}>{icon}</Box>
        <Box>
          <Typography variant="h5" sx={{ fontWeight: 700 }}>{value}</Typography>
          <Typography variant="body2" color="text.secondary">{label}</Typography>
        </Box>
      </CardContent>
    </Card>
  );
}

export default function Overview() {
  const nav = useNavigate();
  const [ov, setOv] = useState(null);
  const [ovErr, setOvErr] = useState('');
  const [apis, setApis] = useState(null);

  const load = () => {
    setOvErr('');
    api('Admin.Overview').then(setOv).catch((e) => setOvErr(e.message));
    fetchApis().then(setApis).catch(() => setApis(null));
  };
  useEffect(() => { load(); }, []);

  const totalApis = (apis || []).reduce((n, c) => n + c.methods.length, 0);

  return (
    <Stack spacing={3}>
      <PageHeader title="系统概览" subtitle="任务执行 / 设备在线 / 用户与会话统计（点击卡片直达管理页）" />

      {/* 任务/设备运行情况：爬虫平台首页最该先看到的信息 */}
      <CrawlerStats onNav={(t) => nav(t === 'tasks' ? '/admin/tasks' : '/admin/devices')} />

      {ovErr ? (
        <Alert severity="error"
          action={<Button color="inherit" size="small" startIcon={<RefreshIcon />} onClick={load}>重试</Button>}>
          平台统计加载失败：{ovErr}
        </Alert>
      ) : (
        <Box sx={{ display: 'flex', gap: 2, flexWrap: 'wrap' }}>
          <StatCard icon={<PeopleIcon />} label="平台用户" value={ov?.users ?? '–'} onClick={() => nav('/admin/users')} />
          <StatCard icon={<GroupWorkIcon />} label="权限组" value={ov?.groups ?? '–'} onClick={() => nav('/admin/groups')} />
          <StatCard icon={<OnlinePredictionIcon />} label="在线会话" value={ov?.online ?? '–'} />
          <StatCard icon={<RuleIcon color="success" />} label="接口总数" value={apis == null ? '–' : totalApis} />
        </Box>
      )}

      <Card>
        <CardContent>
          <Typography variant="subtitle1" sx={{ fontWeight: 600 }} gutterBottom>权限模型速览</Typography>
          <Typography variant="body2" sx={{ lineHeight: 2, color: 'text.secondary' }}>
            在「权限组」里为每个组<b>勾选可用的接口</b>：接口被某组勾选后，仅该组用户（登录后）可调用；
            未被任何组勾选的接口默认公开。<br />
            admin 组为超级管理员，默认拥有全部权限、无需配置；登录/管理/数据库等接口的权限由框架内置固定。
            登录 token 有效期 {ov ? `${ov.tokenExpireHours} 小时` : '见 Admin.Overview'}。<br />
            改组、重置密码、删用户均立即生效；服务重启后所有登录态失效需重新登录。
          </Typography>
        </CardContent>
      </Card>
    </Stack>
  );
}
