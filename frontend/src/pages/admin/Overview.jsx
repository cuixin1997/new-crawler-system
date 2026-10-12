import { useEffect, useState } from 'react';
import {
  Box, Button, Card, CardContent, CircularProgress, Stack, Typography,
} from '@mui/material';
import PeopleIcon from '@mui/icons-material/People';
import GroupWorkIcon from '@mui/icons-material/GroupWork';
import FolderIcon from '@mui/icons-material/Folder';
import RuleIcon from '@mui/icons-material/Rule';
import OnlinePredictionIcon from '@mui/icons-material/OnlinePrediction';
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
      <PageHeader title="系统概览" subtitle="用户 / 权限组 / 规则统计与在线会话（点击卡片直达管理页）" />
      {!ov ? (
        <CircularProgress size={28} />
      ) : (
        <Box sx={{ display: 'flex', gap: 2, flexWrap: 'wrap' }}>
          <StatCard icon={<PeopleIcon />} label="平台用户" value={ov.users} onClick={() => nav('/admin/users')} />
          <StatCard icon={<GroupWorkIcon />} label="权限组" value={ov.groups} onClick={() => nav('/admin/groups')} />
          <StatCard icon={<FolderIcon />} label="API 分组" value={ov.apiGroups} onClick={() => nav('/admin/apigroups')} />
          <StatCard icon={<RuleIcon />} label="接口级规则" value={ov.serviceRules} onClick={() => nav('/admin/authorize')} />
          <StatCard icon={<OnlinePredictionIcon />} label="在线会话" value={ov.online} />
          <StatCard icon={<RuleIcon />} label="分组级规则" value={ov.apiGroupRules} onClick={() => nav('/admin/apigroups')} />
          <StatCard icon={<OnlinePredictionIcon />} label="token 有效期(时)" value={ov.tokenExpireHours} />
        </Box>
      )}
      <Card>
        <CardContent>
          <Typography variant="subtitle1" fontWeight={600} gutterBottom>权限模型速览</Typography>
          <Typography variant="body2" sx={{ lineHeight: 2, color: 'text.secondary' }}>
            接口生效权限按优先级判定：<b>接口级规则</b>（精确到 类.方法）&gt; <b>API 分组规则</b>（批量，命中多条取并集）&gt; <b>默认公开</b>。<br />
            访问级别：🌐 public 公开 / 🔒 login 需登录 / 👥 groups 需登录且属于指定权限组；admin 组为超级管理员。<br />
            改组、重置密码、删用户均立即生效；服务重启后所有登录态失效需重新登录。
          </Typography>
        </CardContent>
      </Card>
    </Stack>
  );
}
