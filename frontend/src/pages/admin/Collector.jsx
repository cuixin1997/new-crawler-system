import { useEffect, useState } from 'react';
import { Alert, Box, Button, Card, CardContent, Checkbox, Chip, Divider, FormControlLabel, IconButton, MenuItem, Stack, Switch, TextField, Typography } from '@mui/material';
import SaveIcon from '@mui/icons-material/Save';
import AddIcon from '@mui/icons-material/Add';
import DeleteOutlineIcon from '@mui/icons-material/Delete';
import HubOutlinedIcon from '@mui/icons-material/Devices';
import PageHeader from '../../PageHeader.jsx';
import { api } from '../../api.js';
import { useToast } from '../../feedback.jsx';

const LABELS = { quota: '账号日额度耗尽', cooldown: '进入请求冷却', upload_failure: '队列投递失败', task_failure: '任务执行失败' };
const number = (v) => Number(v === '' ? 0 : v);

export default function Collector() {
  const toast = useToast();
  const [form, setForm] = useState(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState('');
  const [dirty, setDirty] = useState(false);
  const load = async () => { const c = await api('Collector.Get'); setForm(c); setDirty(false); };
  useEffect(() => { load().catch((e) => setError(e.message)); }, []);
  const update = (section, key, value) => { setForm((v) => ({ ...v, [section]: { ...v[section], [key]: value } })); setDirty(true); };
  const changeLimit = (i, key, value) => { setForm((v) => ({ ...v, limits: v.limits.map((p, n) => n === i ? { ...p, [key]: value } : p) })); setDirty(true); };
  const run = async (kind, fn) => {
    setBusy(kind); setError('');
    try { await fn(); } catch (e) { setError(e.message); } finally { setBusy(''); }
  };
  const save = () => run('save', async () => { await api('Collector.Save', { config: JSON.stringify(form) }, { post: true }); await load(); toast('采集配置已保存'); });
  const test = (service, label) => run(service, async () => { await api(service, {}, { post: true }); toast(label); });
  if (!form) return <Stack spacing={2}><PageHeader title="采集调度" subtitle="队列投递 · 请求额度 · 运行通知" />{error && <Alert severity="error">{error}</Alert>}</Stack>;
  const { rabbit: r, ding: d } = form;
  const urlQueues = (r.queueMode || 'fixed') === 'url';
  const prefixInvalid = !/^[A-Za-z0-9_]{0,64}$/.test(r.queuePrefix || '');
  const queueExample = `${r.queuePrefix || ''}_api.example.com/v1/detail`.replace(/[^A-Za-z0-9_]+/g, '_').replace(/_+/g, '_').replace(/^_+|_+$/g, '');
  return <Stack spacing={2.5}>
    <PageHeader title="采集调度" subtitle="统一配置数据出口与目标 APP 的运行节奏" action={<Button startIcon={<SaveIcon />} variant="contained" onClick={save} disabled={!!busy || !dirty || prefixInvalid}>{busy === 'save' ? '保存中…' : '保存配置'}</Button>} />
    {error && <Alert severity="error" onClose={() => setError('')}>{error}</Alert>}
    {dirty && <Alert severity="info">有未保存的修改。连接测试使用已保存配置。</Alert>}
    <Card><CardContent>
      <Stack direction="row" justifyContent="space-between" alignItems="center" mb={2}>
        <Stack direction="row" spacing={1.5} alignItems="center"><HubOutlinedIcon color="primary" /><Box><Typography variant="h6">RabbitMQ 数据出口</Typography><Typography variant="body2" color="text.secondary">持久消息，等待发布确认；无法路由或超时会返回失败。</Typography></Box></Stack>
        <FormControlLabel control={<Switch checked={r.enabled} onChange={(e) => update('rabbit', 'enabled', e.target.checked)} />} label={r.enabled ? '已启用' : '未启用'} />
      </Stack>
      <Box sx={{ display: 'grid', gridTemplateColumns: { xs: '1fr', md: '2fr 1fr' }, gap: 2, mb: 2 }}>
        <TextField select label="命名与路由方式" value={r.queueMode || 'fixed'} onChange={(e) => update('rabbit', 'queueMode', e.target.value)}>
          <MenuItem value="fixed">固定队列 / 路由</MenuItem>
          <MenuItem value="url">按 APP / 接口自动命名</MenuItem>
        </TextField>
        <TextField label="队列环境前缀（可选）" value={r.queuePrefix || ''} disabled={!urlQueues} onChange={(e) => update('rabbit', 'queuePrefix', e.target.value)} error={prefixInvalid} slotProps={{ htmlInput: { maxLength: 64 } }} helperText="最多 64 位 ASCII 字母、数字或 _；不影响 APP 交换机，默认留空" placeholder="例如 prod_" />
      </Box>
      {urlQueues && <Box sx={{ p: 2, mb: 2, bgcolor: 'action.hover', borderRadius: 2 }}>
        <Typography variant="body2">交换机从业务 targetApp 包名生成，队列从上传记录的接口 URL 生成；.、/ 及其它特殊字符转为 _，连续 _ 合并并去掉首尾 _。队列不拼 APP 包名，同一接口共用队列，可绑定多个 APP 交换机。</Typography>
        <Typography variant="caption" color="text.secondary" component="div" sx={{ mt: 1 }}>示例接口：https://api.example.com/v1/detail?id=123；协议、查询参数和 # 片段不参与命名。</Typography>
        <Typography variant="body2" component="pre" sx={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', mt: 1, mb: 1 }}>{`APP com.xingin.xhs\n└─ Exchange com_xingin_xhs（durable direct）\n   └─ binding key = ${queueExample}\n      └─ Queue ${queueExample}（durable）`}</Typography>
        <Typography variant="caption" color="text.secondary" component="div" sx={{ mt: 1 }}>业务需配置 targetApp。超过 255 字节的名称会截断并附加哈希。a-b 与 a/b 等来源可能归一成同名并共用队列，可用消息中的 sourceEndpoint 区分、targetApp 识别来源 APP。</Typography>
      </Box>}
      <Box sx={{ display: 'grid', gridTemplateColumns: { xs: '1fr', md: '2fr 1fr 1fr' }, gap: 2 }}>
        <TextField label="RabbitMQ 主机" value={r.host} onChange={(e) => update('rabbit', 'host', e.target.value)} placeholder="rabbit.example.com" />
        <TextField label="AMQP 端口" type="number" value={r.port} onChange={(e) => update('rabbit', 'port', number(e.target.value))} />
        <FormControlLabel control={<Switch checked={r.tls} onChange={(e) => { update('rabbit', 'tls', e.target.checked); update('rabbit', 'port', e.target.checked ? 5671 : 5672); }} />} label="TLS 加密连接" />
        <TextField label="用户名" autoComplete="off" value={r.username} onChange={(e) => update('rabbit', 'username', e.target.value)} />
        <Stack><TextField label="密码" type="password" autoComplete="new-password" value={r.password || ''} disabled={!!r.clearPassword} onChange={(e) => update('rabbit', 'password', e.target.value)} helperText={r.hasPassword ? '已设置，留空保留' : '尚未设置'} /><FormControlLabel label="清除已保存密码" control={<Checkbox size="small" checked={!!r.clearPassword} onChange={(e) => { update('rabbit', 'clearPassword', e.target.checked); update('rabbit', 'password', ''); }} />} /></Stack>
        <TextField label="虚拟主机" value={r.virtualHost} onChange={(e) => update('rabbit', 'virtualHost', e.target.value)} />
        <TextField label="Exchange" value={r.exchange} disabled={urlQueues} onChange={(e) => update('rabbit', 'exchange', e.target.value)} helperText={urlQueues ? '自动模式从业务 targetApp 生成交换机，忽略此已保存值' : '留空使用默认交换机'} />
        <TextField label="Routing key" value={r.routingKey} disabled={urlQueues} onChange={(e) => update('rabbit', 'routingKey', e.target.value)} helperText={urlQueues ? '自动模式使用生成的队列名，忽略此已保存值' : '默认交换机时填写既有队列名'} />
        <TextField label="投递超时（秒）" type="number" value={r.timeoutSeconds} onChange={(e) => update('rabbit', 'timeoutSeconds', number(e.target.value))} />
      </Box>
      <Stack direction="row" spacing={1} mt={2} alignItems="center"><Button variant="outlined" disabled={!!busy || dirty} onClick={() => test('Collector.TestRabbit', 'RabbitMQ 认证与确认通道正常；实际声明、绑定和路由在上传时验证')}>测试连接</Button><Typography variant="caption" color="text.secondary">{urlQueues ? '上传时声明持久 direct 交换机和持久、非独占、不自动删除队列，以队列名为 key 绑定后发布；账号需有声明、绑定及发布权限。连接测试不创建或绑定。' : '使用已有交换机、队列与绑定，不自动创建拓扑。'}</Typography></Stack>
    </CardContent></Card>
    <Card><CardContent>
      <Stack direction="row" justifyContent="space-between" alignItems="center" mb={1}><Typography variant="h6">APP 请求额度</Typography><Button startIcon={<AddIcon />} onClick={() => { setForm({ ...form, limits: [...form.limits, { targetApp: '', requestLimit: 0, restSeconds: 0, dailyLimit: 0, timezone: 'Asia/Shanghai' }] }); setDirty(true); }}>添加 APP</Button></Stack>
      <Typography variant="body2" color="text.secondary" mb={2}>同一 APP 的不同业务共用账号计数。0 表示关闭限制；达到日额度后，在手机手动切换账号。只统计已接入的 OkHttp 请求。</Typography>
      {!form.limits.length && <Alert severity="info">尚未配置额度，默认不限制。</Alert>}
      <Stack spacing={2}>{form.limits.map((p, i) => <Box key={i} sx={{ p: 2, border: '1px solid', borderColor: 'divider', borderRadius: 2 }}>
        <Box sx={{ display: 'grid', gridTemplateColumns: { xs: '1fr', md: '2fr 1fr 1fr 1fr 1.5fr auto' }, gap: 1.5, alignItems: 'start' }}>
          <TextField label="APP 包名" value={p.targetApp} onChange={(e) => changeLimit(i, 'targetApp', e.target.value)} />
          <TextField label="每 N 次休息" type="number" value={p.requestLimit} onChange={(e) => changeLimit(i, 'requestLimit', number(e.target.value))} />
          <TextField label="休息秒数" type="number" value={p.restSeconds} onChange={(e) => changeLimit(i, 'restSeconds', number(e.target.value))} />
          <TextField label="账号日额度" type="number" value={p.dailyLimit} onChange={(e) => changeLimit(i, 'dailyLimit', number(e.target.value))} />
          <TextField label="每日重置时区" value={p.timezone} onChange={(e) => changeLimit(i, 'timezone', e.target.value)} />
          <IconButton aria-label="移除APP策略" onClick={() => { setForm({ ...form, limits: form.limits.filter((_, n) => n !== i) }); setDirty(true); }}><DeleteOutlineIcon /></IconButton>
        </Box>
      </Box>)}</Stack>
    </CardContent></Card>
    <Card><CardContent>
      <Stack direction="row" justifyContent="space-between" alignItems="center" mb={2}><Box><Typography variant="h6">钉钉运行通知</Typography><Typography variant="body2" color="text.secondary">按 APP、账号和事件合并提醒，通知失败不影响手机本地停抓。</Typography></Box><FormControlLabel control={<Switch checked={d.enabled} onChange={(e) => update('ding', 'enabled', e.target.checked)} />} label="启用通知" /></Stack>
      <Stack spacing={2}>
        <TextField label="机器人 Webhook" type="password" autoComplete="new-password" value={d.webhook || ''} onChange={(e) => update('ding', 'webhook', e.target.value)} helperText={d.hasWebhook ? '已设置，留空保留；不会从后端回显' : '填写钉钉自定义机器人完整地址'} />
        <FormControlLabel label="清除已保存 Webhook（请同时关闭通知）" control={<Checkbox size="small" checked={!!d.clearWebhook} onChange={(e) => { update('ding', 'clearWebhook', e.target.checked); update('ding', 'webhook', ''); if (e.target.checked) update('ding', 'enabled', false); }} />} />
        <Stack direction={{ xs: 'column', md: 'row' }} spacing={2}><TextField fullWidth label="加签密钥（可选）" type="password" autoComplete="new-password" value={d.secret || ''} onChange={(e) => update('ding', 'secret', e.target.value)} helperText={d.hasSecret ? '已设置，留空保留' : '机器人启用加签时填写'} /><TextField label="同类提醒最小间隔（秒）" type="number" value={d.minimumIntervalSeconds} onChange={(e) => update('ding', 'minimumIntervalSeconds', number(e.target.value))} sx={{ minWidth: 240 }} /></Stack>
        <FormControlLabel label="清除已保存加签密钥" control={<Checkbox size="small" checked={!!d.clearSecret} onChange={(e) => { update('ding', 'clearSecret', e.target.checked); update('ding', 'secret', ''); }} />} />
        <Stack direction="row" flexWrap="wrap">{Object.entries(LABELS).map(([key, label]) => <FormControlLabel key={key} label={label} control={<Checkbox checked={d.events.includes(key)} onChange={(e) => update('ding', 'events', e.target.checked ? [...d.events, key] : d.events.filter((v) => v !== key))} />} />)}</Stack>
        <Divider />
        <Stack direction="row" spacing={1}><Button variant="outlined" disabled={!!busy || dirty} onClick={() => test('Collector.TestDing', '钉钉测试通知已发送')}>发送测试通知</Button><Chip size="small" variant="outlined" label="凭据仅保存在后端本地配置" /></Stack>
      </Stack>
    </CardContent></Card>
  </Stack>;
}
