import { useEffect, useState } from 'react';
import {
  Box, Button, Card, CardContent, CircularProgress, Stack, Typography,
} from '@mui/material';
import PeopleIcon from '@mui/icons-material/People';
import GroupWorkIcon from '@mui/icons-material/GroupWork';
import OnlinePredictionIcon from '@mui/icons-material/OnlinePrediction';
import ScheduleIcon from '@mui/icons-material/Schedule';
import { useNavigate } from 'react-router-dom';
import { api } from '../../api.js';
import PageHeader from '../../PageHeader.jsx';

function StatCard({ icon, label, value, onClick }) {
  return (
    <Card sx={{ flex: '1 1 200px', minWidth: 200, cursor: onClick ? 'pointer' : 'default' }}
      onClick={onClick}>
      <CardContent sx={{ display: 'flex', alignItems: 'center', gap: 2 }}>
        <Box sx={{ color: 'primary.main' }}>{icon}</Box>
        <Box>
          <Typography variant="h5" fontWeight={700}>{value}</Typography>
          <Typography variant="body2" color="text.secondary">{label}</Typography>
        </Box>
      </CardContent>
    </Card>
  );
}

export default function Overview() {
  const nav = useNavigate();
  const [ov, setOv] = useState(null);

  useEffect(() => {
    api('Admin.Overview').then(setOv).catch(() => {});
  }, []);

  return (
    <Stack spacing={3}>
      <PageHeader title="系统概览" subtitle="用户 / 权限组 / 在线会话统计（点击卡片直达管理页）" />
      {!ov ? (
        <CircularProgress size={28} />
      ) : (
        <Box sx={{ display: 'flex', gap: 2, flexWrap: 'wrap' }}>
          <StatCard icon={<PeopleIcon />} label="平台用户" value={ov.users} onClick={() => nav('/admin/users')} />
          <StatCard icon={<GroupWorkIcon />} label="权限组" value={ov.groups} onClick={() => nav('/admin/groups')} />
          <StatCard icon={<OnlinePredictionIcon />} label="在线会话" value={ov.online} />
          <StatCard icon={<ScheduleIcon />} label="token 有效期(时)" value={ov.tokenExpireHours} />
        </Box>
      )}
      <Card>
        <CardContent>
          <Typography variant="subtitle1" fontWeight={600} gutterBottom>权限模型速览</Typography>
          <Typography variant="body2" sx={{ lineHeight: 2, color: 'text.secondary' }}>
            在「权限组」里为每个组<b>勾选可用的接口</b>：接口被某组勾选后，仅该组用户（登录后）可调用；
            未被任何组勾选的接口默认公开。<br />
            admin 组为超级管理员，默认拥有全部权限、无需配置；登录/管理/数据库等接口的权限由框架内置固定。<br />
            改组、重置密码、删用户均立即生效；服务重启后所有登录态失效需重新登录。
          </Typography>
        </CardContent>
      </Card>
    </Stack>
  );
}
