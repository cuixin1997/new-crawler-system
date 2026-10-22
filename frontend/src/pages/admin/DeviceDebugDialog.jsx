import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert, Box, Button, Chip, CircularProgress, Dialog, DialogContent, DialogTitle,
  IconButton, MenuItem, Stack, TextField, Typography,
} from '@mui/material';
import CloseIcon from '@mui/icons-material/Close';
import { api, getToken } from '../../api.js';
import { DeviceDebugSession, captureArguments, nodeOverlay, orderedNodes, recognitionRegion, selectorForNode } from './deviceDebug.js';

const json = (value) => JSON.stringify(value, null, 2);
const clock = (time) => time ? new Date(time).toLocaleTimeString() : '—';
const section = { border: 1, borderColor: 'divider', borderRadius: 1, p: 1.5, minWidth: 0 };

/** Shared by device management and the existing script workspace; does not edit/publish scripts. */
export default function DeviceDebugDialog({ device: initialDevice = null, onClose }) {
  const [devices, setDevices] = useState(initialDevice ? [initialDevice] : []);
  const [device, setDevice] = useState(initialDevice);
  const [capability, setCapability] = useState(null);
  const [snapshot, setSnapshot] = useState(null);
  const [image, setImage] = useState('');
  const [selectedId, setSelectedId] = useState('');
  const [selectorText, setSelectorText] = useState('{}');
  const [filter, setFilter] = useState('');
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [lease, setLease] = useState(null);
  const [input, setInput] = useState('');
  const [packageName, setPackageName] = useState('');
  const [url, setUrl] = useState('');
  const [diagnostic, setDiagnostic] = useState(null);
  const [coordinates, setCoordinates] = useState({ x: '', y: '', x2: '', y2: '', duration: '500' });
  const [maxEdge, setMaxEdge] = useState('1600');
  const [cropText, setCropText] = useState('');
  const [templateId, setTemplateId] = useState('');
  const [queryWait, setQueryWait] = useState('0');
  const [regionText, setRegionText] = useState('');
  const controller = useRef(null);
  const running = useRef(false);
  const [now, setNow] = useState(Date.now());

  useEffect(() => {
    if (initialDevice) return undefined;
    let live = true;
    api('Device.List').then((rows) => { if (live) setDevices(rows); })
      .catch((failure) => { if (live) setError(failure.message); });
    return () => { live = false; };
  }, [initialDevice]);

  useEffect(() => {
    setCapability(null); setSnapshot(null); setImage(''); setSelectedId('');
    setSelectorText('{}'); setLease(null); setTemplateId(''); setError(''); setNotice('');
    setDiagnostic(null); setPackageName(''); setInput(''); setRegionText(''); setBusy(''); running.current = false;
    if (!device?.id) return undefined;
    const token = getToken();
    const client = new DeviceDebugSession((service, params, opts) => api(service, params, { ...opts, token }), device.id);
    controller.current = client;
    const refresh = async () => {
      try {
        const value = await client.capabilities();
        if (controller.current === client) setCapability(value);
      } catch (failure) { if (!client.closed && controller.current === client) setError(failure.message); }
    };
    refresh();
    const timer = setInterval(refresh, 4000);
    return () => {
      clearInterval(timer);
      if (controller.current === client) controller.current = null;
      void client.close();
    };
  }, [device?.id]);

  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, []);

  const nodes = useMemo(() => orderedNodes(snapshot?.tree?.nodes || []), [snapshot]);
  const selected = nodes.find((node) => String(node.nodeId) === selectedId);
  const overlay = nodeOverlay(selected, snapshot);
  const state = capability?.state || {};
  const taskRunning = state.taskRunning === true || capability?.taskRunning === true;
  const connected = capability?.controlConnected === true;
  const leaseValid = !!lease?.leaseId && lease.expiresAt > now;
  const unavailable = !!busy || !connected;
  const controlled = unavailable || !leaseValid;
  const shownNodes = filter ? nodes.filter((node) => json(node).toLowerCase().includes(filter.toLowerCase())) : nodes;

  const select = (node) => {
    setSelectedId(String(node.nodeId));
    setSelectorText(json(selectorForNode(node)));
  };
  const run = async (label, work) => {
    const client = controller.current;
    if (!client || running.current) return;
    running.current = true; setBusy(label); setError(''); setNotice('');
    try { await work(client); }
    catch (failure) {
      if (!client.closed && controller.current === client) {
        setError(failure.message);
        if (failure.operation) setDiagnostic(failure.operation);
      }
    } finally {
      if (!client.closed && controller.current === client) { running.current = false; setBusy(''); }
    }
  };
  const live = (client) => !client.closed && controller.current === client;
  const refreshCapability = async (client) => {
    const value = await client.capabilities();
    if (live(client)) setCapability(value);
  };
  const capture = async (client, operation = 'snapshot') => {
    let crop = null;
    if (cropText.trim() && operation === 'screenshot') {
      const values = cropText.split(/[,，\s]+/).map(Number);
      if (values.length !== 4 || !values.every(Number.isInteger) || values[0] < 0 || values[1] < 0
          || values[2] <= values[0] || values[3] <= values[1]) throw new Error('裁剪范围格式：左 上 右 下（屏幕像素）');
      crop = { left: values[0], top: values[1], right: values[2], bottom: values[3] };
    }
    const args = captureArguments(operation, Number(maxEdge), crop);
    const record = await client.command(operation, args);
    if (!live(client)) return;
    const result = record.result;
    let nextImage = '';
    if (result.screenshot?.artifactId) nextImage = await client.artifact(record.operationId, result.screenshot.artifactId);
    if (!live(client)) return;
    setSnapshot(result); setImage(nextImage); setSelectedId(''); setSelectorText('{}');
    setPackageName((old) => old || result.foregroundPackage || '');
    setNotice(`已获取现场 · ${clock(result.captureFinishedAt || record.createdAt)}`);
  };
  const interact = (operation, args) => run('执行设备操作', async (client) => {
    if (!client.lease || client.lease.expiresAt <= Date.now()) throw new Error('请先接管空闲设备');
    let record;
    try {
      const values = { ...(typeof args === 'function' ? args() : args) };
      if (!values.targetPackage) delete values.targetPackage;
      record = await client.command(operation, values);
    }
    catch (failure) {
      if (live(client) && failure.operation) {
        setDiagnostic(failure.operation); setError(failure.message);
        try { await capture(client); }
        catch { /* Preserve the original action outcome even when refreshing the page also fails. */ }
      }
      throw failure;
    }
    if (!live(client)) return;
    setDiagnostic(record.result);
    if (record.result?.performed === false) setError('设备未执行该操作，请检查控件定位与可用状态');
    else setNotice('操作已完成，正在刷新现场');
    try { await capture(client); }
    catch (failure) { if (live(client)) setError(`操作已完成，但刷新现场失败：${failure.message}`); }
  });
  const target = () => {
    const args = { targetPackage: snapshot?.foregroundPackage || packageName };
    if (selected) return { ...args, snapshotId: snapshot.snapshotId, nodeId: selected.nodeId };
    const selector = JSON.parse(selectorText);
    if (!selector || Array.isArray(selector) || typeof selector !== 'object' || !Object.keys(selector).length)
      throw new Error('请先选择控件或填写定位条件');
    return { ...args, selector };
  };
  const numericCoordinates = (swipe = false) => {
    if (!snapshot?.snapshotId) throw new Error('请先获取页面，再使用坐标操作');
    if (snapshot.stable === false) throw new Error('采集期间页面发生变化，请重新获取页面后操作');
    const fields = swipe ? ['x', 'y', 'x2', 'y2', 'duration'] : ['x', 'y'];
    const values = {};
    for (const field of fields) {
      if (coordinates[field] === '' || !Number.isFinite(Number(coordinates[field]))) throw new Error('请填写有效的坐标和时长');
      values[field] = Number(coordinates[field]);
    }
    return { snapshotId: snapshot.snapshotId, ...(swipe
      ? { x1: values.x, y1: values.y, x2: values.x2, y2: values.y2, duration: values.duration } : values) };
  };
  const copySelector = async () => {
    try { await navigator.clipboard.writeText(selectorText); setNotice('定位条件已复制，可粘贴到脚本的 self.ui.find_all / wait_for 等命令'); }
    catch { setError('复制失败，请手动复制定位条件'); }
  };
  const visionArgs = () => {
    const region = recognitionRegion(regionText, snapshot);
    return { ...(snapshot?.snapshotId ? { snapshotId: snapshot.snapshotId } : {}), ...(region ? { region } : {}) };
  };
  const uploadTemplate = (file) => run('注册识图模板', async (client) => {
    if (!file) return;
    if (!['image/png', 'image/jpeg'].includes(file.type) || file.size > 32 * 1024) throw new Error('模板仅支持 PNG/JPEG，文件最大 32 KiB，请先裁剪目标控件');
    const bitmap = await createImageBitmap(file);
    const pixels = bitmap.width * bitmap.height; bitmap.close();
    if (pixels > 1000000) throw new Error('模板最多 100 万像素，请裁剪后上传');
    const bytes = new Uint8Array(await file.arrayBuffer());
    let binary = '';
    for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
    const record = await client.command('template_register', { data: btoa(binary), mimeType: file.type });
    if (live(client)) { setTemplateId(record.result.templateId); setNotice('模板已注册，仅供本设备短时调试使用'); }
  });
  const close = () => { void controller.current?.close(); onClose(); };

  return <Dialog open fullScreen onClose={close} aria-labelledby="device-debug-title">
    <DialogTitle id="device-debug-title" sx={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 1, py: 1 }}>
      <Typography component="span" variant="h6" sx={{ flex: 1 }}>设备现场与调试{device ? ` · ${device.name}` : ''}</Typography>
      {!initialDevice && <TextField select size="small" label="选择设备" value={device?.id || ''} sx={{ minWidth: 210 }}
        onChange={(event) => setDevice(devices.find((row) => String(row.id) === String(event.target.value)) || null)}>
        {devices.map((row) => <MenuItem key={row.id} value={row.id}>{row.name} · {row.online ? '在线' : '离线'}</MenuItem>)}
      </TextField>}
      <IconButton aria-label="关闭设备调试" onClick={close}><CloseIcon /></IconButton>
    </DialogTitle>
    <DialogContent sx={{ px: { xs: 1, sm: 2 }, py: 1, bgcolor: 'background.default' }}>
      <Stack spacing={1.5} sx={{ maxWidth: 1800, mx: 'auto' }}>
        {error && <Alert severity="error" onClose={() => setError('')}>{error}</Alert>}
        {notice && <Alert severity="success" onClose={() => setNotice('')}>{notice}</Alert>}
        {!device && <Alert severity="info">选择设备后获取页面、查看控件或进入调试；脚本内容不会被自动修改。</Alert>}
        {device && <>
          <Stack direction="row" spacing={1} useFlexGap flexWrap="wrap" alignItems="center">
            <Chip size="small" color={connected ? 'success' : 'default'} label={connected ? '控制通道已连接' : '控制通道未连接'} />
            <Chip size="small" color={state.accessibilityReady ? 'success' : 'warning'} label={state.accessibilityReady ? '无障碍已就绪' : '无障碍未就绪'} />
            <Chip size="small" color={taskRunning ? 'warning' : 'default'} label={taskRunning ? `任务执行中 ${state.taskId ? `#${state.taskId}` : ''}` : '设备空闲'} />
            <Chip size="small" color={leaseValid ? 'primary' : 'default'} label={leaseValid ? `已接管 · 剩余 ${Math.max(0, Math.ceil((lease.expiresAt - now) / 1000))} 秒` : '观察模式'} />
            <Button size="small" disabled={!device || !!busy} onClick={() => run('刷新能力状态', refreshCapability)}>刷新状态</Button>
            {busy && <><CircularProgress size={18} /><Typography variant="body2">{busy}</Typography></>}
          </Stack>
          {!connected && <Alert severity="info">心跳在线与控制通道分别判断。请在新版执行器中启用设备调试，并保持服务运行。</Alert>}
          {taskRunning && <Alert severity="info">当前可观察页面。交互接管需等待当前任务结束；暂停任务不会立即停止当前脚本。</Alert>}
          <Stack direction="row" spacing={1} useFlexGap flexWrap="wrap" alignItems="center">
            <Button variant="contained" disabled={unavailable} onClick={() => run('获取截图与 UI 树', (client) => capture(client))}>获取页面</Button>
            <Button disabled={unavailable} onClick={() => run('获取截图', (client) => capture(client, 'screenshot'))}>只取截图</Button>
            <Button disabled={unavailable} onClick={() => run('获取 UI 树', (client) => capture(client, 'ui_tree'))}>只取 UI 树</Button>
            <TextField size="small" label="图片长边" value={maxEdge} onChange={(e) => setMaxEdge(e.target.value)} sx={{ width: 110 }} />
            <TextField size="small" label="裁剪：左 上 右 下（仅截图）" value={cropText} onChange={(e) => setCropText(e.target.value)} sx={{ width: 235 }} />
            <Box sx={{ flex: 1 }} />
            <Button variant="outlined" disabled={unavailable || taskRunning || leaseValid} onClick={() => run('接管空闲设备', async (client) => {
              const value = await client.acquire(); if (live(client)) { setLease(value); setNotice('已接管空闲设备，期间不领取新任务'); await refreshCapability(client); }
            })}>接管调试 · 120 秒</Button>
            <Button disabled={!!busy || !leaseValid} onClick={() => run('释放调试设备', async (client) => {
              await client.release(); if (live(client)) { setLease(null); setNotice('已释放调试占用'); await refreshCapability(client); }
            })}>释放设备</Button>
          </Stack>
          {snapshot && <Stack direction="row" spacing={1} useFlexGap flexWrap="wrap">
            <Typography variant="caption">{snapshot.foregroundPackage || '未知前台'} · {snapshot.displayWidth} × {snapshot.displayHeight} · 旋转 {snapshot.rotation} · {clock(snapshot.captureFinishedAt)}</Typography>
            {snapshot.stable === false && <Chip size="small" color="warning" label="采集期间页面变化，请刷新后操作" />}
            {snapshot.tree?.truncated && <Chip size="small" color="warning" label={`UI 树已截断：${(snapshot.tree.reasons || []).join('、') || '达到导出上限'}`} />}
            {snapshot.screenshot?.error && <Typography variant="caption" color="error">截图：{snapshot.screenshot.error}</Typography>}
            {snapshot.tree?.error && <Typography variant="caption" color="error">UI 树：{snapshot.tree.error}</Typography>}
          </Stack>}
          <Box sx={{ display: 'grid', gap: 1.5, gridTemplateColumns: { xs: 'minmax(0,1fr)', md: 'minmax(280px,0.8fr) minmax(0,1.2fr)' } }}>
            <Box sx={{ ...section, display: 'flex', alignItems: 'center', justifyContent: 'center', bgcolor: 'background.paper', minHeight: 250 }}>
              {image ? <Box sx={{ position: 'relative', width: '100%', maxWidth: 440, lineHeight: 0 }}>
                <Box component="img" src={image} alt={`${device.name}当前页面截图`} sx={{ display: 'block', width: '100%', height: 'auto' }} />
                {overlay && <Box aria-label="选中控件范围" sx={{ ...overlay, position: 'absolute', border: '2px solid', borderColor: 'error.main', bgcolor: 'rgba(255,0,0,0.12)', pointerEvents: 'none', boxSizing: 'border-box' }} />}
              </Box> : <Typography color="text.secondary">点击“获取页面”查看截图</Typography>}
            </Box>
            <Stack spacing={1.5} sx={{ minWidth: 0 }}>
              <Box sx={{ ...section, bgcolor: 'background.paper' }}>
                <Stack direction="row" spacing={1} alignItems="center" sx={{ mb: 1 }}>
                  <Typography variant="subtitle2" sx={{ flex: 1 }}>UI 树 · {nodes.length} 个节点</Typography>
                  <TextField size="small" label="筛选控件" value={filter} onChange={(e) => setFilter(e.target.value)} sx={{ width: 170 }} />
                </Stack>
                <Box role="tree" aria-label="页面控件树" sx={{ maxHeight: 330, overflow: 'auto' }}>
                  {shownNodes.map((node) => <Button key={node.nodeId} role="treeitem" aria-selected={String(node.nodeId) === selectedId}
                    fullWidth size="small" variant={String(node.nodeId) === selectedId ? 'outlined' : 'text'} onClick={() => select(node)}
                    sx={{ justifyContent: 'flex-start', textAlign: 'left', pl: 1 + node.displayDepth * 1.5, textTransform: 'none', overflow: 'hidden' }}>
                    <Typography component="span" noWrap variant="caption">{node.password ? '🔒 密码控件' : node.text || node.description || node.resourceId || node.className || node.nodeId}{node.clickable ? ' · 可点击' : ''}</Typography>
                  </Button>)}
                  {!shownNodes.length && <Typography variant="body2" color="text.secondary">{snapshot ? '没有匹配的无障碍节点' : '获取页面后显示控件层级'}</Typography>}
                </Box>
              </Box>
              <Box sx={{ ...section, bgcolor: 'background.paper' }}>
                <Stack spacing={1}>
                  <TextField size="small" multiline minRows={2} maxRows={5} label="定位条件 JSON" value={selectorText} onChange={(e) => { setSelectorText(e.target.value); setSelectedId(''); }} fullWidth />
                  <Stack direction="row" spacing={1} useFlexGap flexWrap="wrap">
                    <Button size="small" onClick={copySelector}>复制定位条件</Button>
                    <TextField size="small" label="等待毫秒" value={queryWait} onChange={(e) => setQueryWait(e.target.value)} sx={{ width: 115 }} />
                    <Button size="small" disabled={unavailable} onClick={() => run('查找控件', async (client) => {
                      const timeoutMs = Number(queryWait); if (!Number.isInteger(timeoutMs) || timeoutMs < 0 || timeoutMs > 10000) throw new Error('等待时间范围为 0–10000 毫秒');
                      const record = await client.command('ui_query', { selector: JSON.parse(selectorText), timeoutMs });
                      if (live(client)) setDiagnostic(record.result);
                    })}>查找 / 等待</Button>
                    <Button size="small" disabled={controlled} onClick={() => interact('ui_action', () => ({ action: 'click', ...target() }))}>点击控件</Button>
                  </Stack>
                  <Stack direction={{ xs: 'column', sm: 'row' }} spacing={1}>
                    <TextField size="small" label="输入文字" value={input} onChange={(e) => setInput(e.target.value)} fullWidth />
                    <Button disabled={controlled} onClick={() => interact('ui_action', () => ({ action: 'set_text', text: input, ...target() }))} sx={{ flexShrink: 0 }}>写入控件</Button>
                  </Stack>
                  {selected && <Box component="details"><Typography component="summary" variant="caption" sx={{ cursor: 'pointer' }}>所选控件属性</Typography><Box component="pre" sx={{ fontSize: 11, maxHeight: 160, overflow: 'auto', whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>{json(selected)}</Box></Box>}
                </Stack>
              </Box>
            </Stack>
          </Box>
          <Box sx={{ ...section, bgcolor: 'background.paper' }}>
            <Typography variant="subtitle2" sx={{ mb: 1 }}>页面操作 · 需要调试占用</Typography>
            <Stack direction="row" spacing={1} useFlexGap flexWrap="wrap" sx={{ mb: 1 }}>
              {[['返回', 'back'], ['主页', 'home'], ['向下滚动', 'scroll_down'], ['向上滚动', 'scroll_up']].map(([label, action]) =>
                <Button key={action} disabled={controlled} onClick={() => interact('ui_action', { action, targetPackage: snapshot?.foregroundPackage || '' })}>{label}</Button>)}
            </Stack>
            <Stack direction="row" spacing={1} useFlexGap flexWrap="wrap" alignItems="center">
              {Object.entries({ x: 'X', y: 'Y', x2: '终点 X', y2: '终点 Y', duration: '毫秒' }).map(([key, label]) =>
                <TextField key={key} size="small" label={label} value={coordinates[key]} onChange={(e) => setCoordinates({ ...coordinates, [key]: e.target.value })} sx={{ width: 90 }} />)}
              <Button disabled={controlled} onClick={() => interact('ui_action', () => ({ action: 'tap', ...numericCoordinates(), targetPackage: snapshot?.foregroundPackage || '' }))}>坐标点击</Button>
              <Button disabled={controlled} onClick={() => interact('ui_action', () => ({ action: 'long_press', ...numericCoordinates(), duration: Number(coordinates.duration), targetPackage: snapshot?.foregroundPackage || '' }))}>长按</Button>
              <Button disabled={controlled} onClick={() => interact('ui_action', () => ({ action: 'swipe', ...numericCoordinates(true), targetPackage: snapshot?.foregroundPackage || '' }))}>滑动</Button>
            </Stack>
          </Box>
          <Box sx={{ ...section, bgcolor: 'background.paper' }}>
            <Typography variant="subtitle2" sx={{ mb: 1 }}>App 中转</Typography>
            <Stack spacing={1}>
              <Stack direction={{ xs: 'column', sm: 'row' }} spacing={1}>
                <TextField size="small" label="App 包名" value={packageName} onChange={(e) => setPackageName(e.target.value)} fullWidth />
                <TextField size="small" label="跳转链接（可选）" value={url} onChange={(e) => setUrl(e.target.value)} fullWidth />
              </Stack>
              <Stack direction="row" spacing={1} useFlexGap flexWrap="wrap">
                <Button disabled={unavailable} onClick={() => run('查询 App 状态', async (client) => { const record = await client.command('app_state', packageName ? { packageName } : {}); if (live(client)) setDiagnostic(record.result); })}>查询状态</Button>
                <Button disabled={controlled || !packageName} onClick={() => interact('app_open', { packageName, ...(url ? { url } : {}) })}>打开 / 跳转</Button>
                <Button disabled={controlled || !packageName} onClick={() => interact('app_restart', { packageName })}>重启 App</Button>
                <Button color="warning" disabled={controlled || !packageName} onClick={() => interact('app_stop', { packageName })}>停止 App</Button>
              </Stack>
            </Stack>
          </Box>
          <Box sx={{ ...section, bgcolor: 'background.paper' }}>
            <Typography variant="subtitle2" sx={{ mb: 1 }}>视觉与 HOOK 诊断</Typography>
            <Stack direction={{ xs: 'column', sm: 'row' }} spacing={1} sx={{ mb: 1 }}>
              <TextField size="small" label="识别范围：左 上 右 下（可选）" value={regionText} fullWidth
                onChange={(e) => setRegionText(e.target.value)} helperText="OCR 与模板识图共用；留空识别整张快照，坐标使用原始屏幕像素" />
              <Button size="small" disabled={!selected?.bounds_px} sx={{ flexShrink: 0, alignSelf: 'flex-start' }} onClick={() => {
                const bounds = selected.bounds_px;
                setRegionText((Array.isArray(bounds) ? bounds : [bounds.left, bounds.top, bounds.right, bounds.bottom]).join(' '));
              }}>使用所选控件范围</Button>
            </Stack>
            <Stack direction="row" spacing={1} useFlexGap flexWrap="wrap" alignItems="center">
              <Button disabled={unavailable} onClick={() => run('OCR 识别', async (client) => { const record = await client.command('ocr', visionArgs()); if (live(client)) setDiagnostic(record.result); })}>OCR 识别</Button>
              <Button component="label" disabled={controlled}>注册图片模板<input hidden type="file" accept="image/png,image/jpeg" onChange={(e) => { uploadTemplate(e.target.files?.[0]); e.target.value = ''; }} /></Button>
              <Button disabled={unavailable || !templateId || !snapshot?.snapshotId} onClick={() => run('模板识图', async (client) => { const record = await client.command('find_image', { ...visionArgs(), templateId, threshold: 0.85 }); if (live(client)) setDiagnostic(record.result); })}>查找模板</Button>
              <Button disabled={unavailable} onClick={() => run('查看 HOOK 状态', async (client) => { const record = await client.command('hook_status', packageName ? { packageName } : {}); if (live(client)) setDiagnostic(record.result); })}>HOOK 状态</Button>
            </Stack>
            {diagnostic && <Box component="pre" aria-label="设备操作结果" sx={{ fontSize: 12, maxHeight: 260, overflow: 'auto', whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', mb: 0 }}>{json(diagnostic)}</Box>}
          </Box>
          <Box component="details" sx={{ minWidth: 0 }}>
            <Typography component="summary" variant="caption" sx={{ cursor: 'pointer' }}>设备能力明细</Typography>
            <Box component="pre" sx={{ fontSize: 11, maxHeight: 200, overflow: 'auto', whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>{json(capability)}</Box>
          </Box>
        </>}
      </Stack>
    </DialogContent>
  </Dialog>;
}
