import { useEffect, useRef, useState } from 'react';
import { Alert, Box, Button, Chip, Dialog, DialogActions, DialogContent, DialogTitle, Paper, Stack, TextField, Typography } from '@mui/material';
import ContentCopyIcon from '@mui/icons-material/ContentCopy';
import RefreshIcon from '@mui/icons-material/Refresh';
import { api, getLoginUser } from '../../api.js';

export default function McpAccess() {
  const [info, setInfo] = useState(null), [busy, setBusy] = useState(false);
  const [error, setError] = useState(''), [notice, setNotice] = useState('');
  const [secret, setSecret] = useState(''), [action, setAction] = useState('');
  const mounted = useRef(false), request = useRef(0);
  const endpoint = `${location.origin}/mcp`;
  const config = JSON.stringify({ mcpServers: { 'crawler-api': { url: endpoint,
    headers: { Authorization: 'Bearer <填入本账号 MCP 通讯 Token>' } } } }, null, 2);

  const refresh = async () => {
    const ticket = ++request.current;
    const result = await api('Mcp.Info');
    if (mounted.current && ticket === request.current) setInfo(result);
  };
  useEffect(() => {
    mounted.current = true;
    refresh().catch((e) => { if (mounted.current) setError(e.message); });
    return () => { mounted.current = false; request.current += 1; };
  }, []);

  const copy = async (value) => {
    try { await navigator.clipboard.writeText(value); if (mounted.current) setNotice('已复制'); }
    catch { if (mounted.current) setError('剪贴板不可用，请手动选择并复制文本'); }
  };
  const changeToken = async () => {
    if (busy || !info) return;
    setBusy(true); setError(''); setNotice('');
    try {
      if (action === 'revoke') {
        await api('Mcp.Revoke', { credentialId: info.credentialId }, { post: true });
        if (mounted.current) setNotice('通讯 Token 已撤销');
      } else {
        const data = await api('Mcp.Create', { expectedCredentialId: info.credentialId || '' }, { post: true });
        if (mounted.current) setSecret(data.secret);
      }
      if (!mounted.current) return;
      setAction(''); await refresh();
    } catch (e) { if (mounted.current) setError(e.message); }
    finally { if (mounted.current) setBusy(false); }
  };

  return <Stack spacing={2.5} sx={{ maxWidth: 1000 }}>
    <Box><Typography variant="h5" fontWeight={700}>MCP 接入</Typography>
      <Typography color="text.secondary" sx={{ mt: 0.5 }}>每个账号一枚通讯 Token，AI 通过它连接系统，操作权限直接跟随该账号。</Typography></Box>
    {error && <Alert severity="error" onClose={() => setError('')}>{error}</Alert>}
    {notice && <Alert severity="success" onClose={() => setNotice('')}>{notice}</Alert>}
    <Paper variant="outlined" sx={{ p: 2.5 }}><Stack spacing={2}>
      <Stack direction="row" justifyContent="space-between" alignItems="center"><Typography variant="h6">本账号通讯 Token</Typography>
        <Button startIcon={<RefreshIcon />} disabled={busy} onClick={() => refresh().catch((e) => { if (mounted.current) setError(e.message); })}>刷新</Button></Stack>
      <Stack direction="row" alignItems="center" spacing={1}><Typography fontWeight={600}>{getLoginUser().username}</Typography>
        <Chip size="small" label={!info ? '加载中' : info.active ? '有效' : info.exists ? '已失效' : '未生成'} color={info?.active ? 'success' : 'default'} /></Stack>
      {info?.createdAt && <Typography variant="body2" color="text.secondary">生成时间：{new Date(info.createdAt * 1000).toLocaleString()}</Typography>}
      <Typography variant="body2" color="text.secondary">Token 持续有效，直到重新生成、撤销、修改密码或删除账号。账号权限调整会实时生效；生成 Token 不影响网页和安卓执行器登录。</Typography>
      <Stack direction={{ xs: 'column', sm: 'row' }} spacing={1}>
        <Button variant="contained" disabled={busy || !info} onClick={() => setAction('create')}>{info?.exists ? '重新生成 Token' : '生成通讯 Token'}</Button>
        {info?.active && <Button color="error" disabled={busy} onClick={() => setAction('revoke')}>撤销 Token</Button>}
      </Stack>
      <Typography variant="caption" color="text.secondary">完整 Token 仅在生成时显示一次。关闭后如未保存，可重新生成并更新客户端配置。</Typography>
    </Stack></Paper>
    <Paper variant="outlined" sx={{ p: 2.5 }}><Stack spacing={1.5}>
      <Typography variant="h6">配置 AI 客户端</Typography>
      <Typography variant="body2" sx={{ overflowWrap: 'anywhere' }}>MCP 地址：{endpoint}</Typography>
      <Typography variant="body2" color="text.secondary">添加 HTTP MCP 服务，把本账号 Token 填入 Authorization 请求头。远程连接时使用服务器可访问的 HTTPS 地址。</Typography>
      <Box component="pre" sx={{ m: 0, p: 2, bgcolor: 'action.hover', borderRadius: 1, overflowX: 'auto', fontSize: 13 }}>{config}</Box>
      <Button startIcon={<ContentCopyIcon />} onClick={() => copy(config)} sx={{ alignSelf: 'flex-start' }}>复制配置模板</Button>
    </Stack></Paper>
    <Dialog open={!!secret} onClose={() => setSecret('')} fullWidth maxWidth="sm">
      <DialogTitle>通讯 Token 已生成</DialogTitle><DialogContent><Stack spacing={2}>
        <Alert severity="info">请复制到 AI 客户端保存。此账号旧的 MCP Token 已失效。</Alert>
        <TextField multiline value={secret} label="MCP 通讯 Token" slotProps={{ input: { readOnly: true } }} />
      </Stack></DialogContent><DialogActions><Button startIcon={<ContentCopyIcon />} onClick={() => copy(secret)}>复制 Token</Button><Button onClick={() => setSecret('')}>已保存，关闭</Button></DialogActions>
    </Dialog>
    <Dialog open={!!action} onClose={() => { if (!busy) setAction(''); }}>
      <DialogTitle>{action === 'revoke' ? '撤销通讯 Token' : info?.exists ? '重新生成通讯 Token' : '生成通讯 Token'}</DialogTitle>
      <DialogContent>{action === 'revoke' ? '撤销后，使用此 Token 的 AI 客户端将无法继续连接。' : info?.exists ? '重新生成后，本账号旧的 MCP Token 立即失效，请更新已连接客户端的配置。' : '生成本账号专用 Token，AI 客户端将获得本账号已有的操作权限。'}</DialogContent>
      <DialogActions><Button disabled={busy} onClick={() => setAction('')}>取消</Button><Button disabled={busy} variant="contained" color={action === 'revoke' ? 'error' : 'primary'} onClick={changeToken}>{action === 'revoke' ? '撤销' : '生成'}</Button></DialogActions>
    </Dialog>
  </Stack>;
}
