import { useEffect, useState } from 'react';
import { Alert, Box, Card, CardContent, CircularProgress, Typography } from '@mui/material';
import AssignmentIcon from '@mui/icons-material/Assignment';
import PlayCircleIcon from '@mui/icons-material/PlayCircle';
import ErrorOutlineOutlinedIcon from '@mui/icons-material/ErrorOutlineOutlined';
import SensorsIcon from '@mui/icons-material/Sensors';
import { api } from './api.js';

function Stat({ icon, label, value, color = 'primary', onClick }) {
  return (
    <Card
      sx={{
        flex: '1 1 200px', minWidth: 200,
        cursor: onClick ? 'pointer' : 'default',
        '&:hover': onClick ? { boxShadow: 4 } : {},
      }}
      onClick={onClick}
    >
      <CardContent sx={{ display: 'flex', alignItems: 'center', gap: 2, py: 2 }}>
        <Box sx={{ color: `${color}.main` }}>{icon}</Box>
        <Box>
          <Typography variant="h5" sx={{ fontWeight: 700 }}>{value}</Typography>
          <Typography variant="body2" color="text.secondary">{label}</Typography>
        </Box>
      </CardContent>
    </Card>
  );
}

/**
 * 任务/设备统计行（两个概览页共用）：Task.List + Device.List 前端聚合。
 * onNav(target) 传入 (target: 'tasks' | 'devices') => void 时卡片可点击跳转；
 * 普通用户 Task.List 天然只返回自己提交的任务。
 */
export default function CrawlerStats({ onNav }) {
  const [stat, setStat] = useState(null);
  const [err, setErr] = useState('');

  useEffect(() => {
    let stop = false;
    const load = () => {
      Promise.all([api('Task.List', {}), api('Device.List')])
        .then(([tasks, devices]) => {
          if (stop) return;
          setErr('');
          setStat({
            total: tasks.length,
            running: tasks.filter((t) => t.status === 'running').length,
            fail: tasks.filter((t) => t.status === 'fail').length,
            online: devices.filter((d) => d.online).length,
            devices: devices.length,
          });
        })
        .catch((e) => !stop && setErr(e.message));
    };
    load();
    const timer = setInterval(load, 10000);
    return () => { stop = true; clearInterval(timer); };
  }, []);

  if (err) return <Alert severity="warning">任务/设备统计加载失败：{err}</Alert>;
  if (!stat) return <CircularProgress size={28} />;
  const nav = (t) => (onNav ? () => onNav(t) : undefined);
  return (
    <Box sx={{ display: 'flex', gap: 2, flexWrap: 'wrap' }}>
      <Stat icon={<AssignmentIcon />} label="任务总数" value={stat.total} onClick={nav('tasks')} />
      <Stat icon={<PlayCircleIcon />} label="运行中" value={stat.running} color="warning" onClick={nav('tasks')} />
      <Stat icon={<ErrorOutlineOutlinedIcon />} label="失败任务" value={stat.fail} color="error" onClick={nav('tasks')} />
      <Stat icon={<SensorsIcon />} label="在线设备" value={`${stat.online} / ${stat.devices}`} color="success" onClick={nav('devices')} />
    </Box>
  );
}
