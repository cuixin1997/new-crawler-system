import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert, Box, Button, Chip, CircularProgress, Dialog, IconButton, MenuItem,
  Stack, Tab, Tabs, TextField, Typography,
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
  const [toolTab, setToolTab] = useState('nodes');
  const [mobilePane, setMobilePane] = useState('screen');
  const pictureArea = useRef(null);
  const pictureObserver = useRef(null);
  const [pictureSize, setPictureSize] = useState({ width: 0, height: 0 });
  const bindPictureArea = useCallback((area) => {
    pictureObserver.current?.disconnect();
    pictureObserver.current = null;
    pictureArea.current = area;
    if (!area) return;
    const measure = () => {
      if (pictureArea.current === area) setPictureSize({ width: area.clientWidth, height: area.clientHeight });
    };
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(area);
    pictureObserver.current = observer;
  }, []);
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
  const imageWidth = snapshot?.imageWidth || snapshot?.screenshot?.width || snapshot?.displayWidth || 1;
  const imageHeight = snapshot?.imageHeight || snapshot?.screenshot?.height || snapshot?.displayHeight || 1;
  const pictureScale = Math.max(0, Math.min((pictureSize.width - 24) / imageWidth, (pictureSize.height - 24) / imageHeight));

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

  const panelScroll = { p: { xs: 1.25, sm: 1.5 }, minHeight: 0, overflowY: 'auto', flex: 1 };
  const detailsStyle = { border: 1, borderColor: 'divider', borderRadius: 1, p: 1.25, minWidth: 0,
    '& > summary': { cursor: 'pointer', fontSize: 13, fontWeight: 600 } };
  const acquire = () => run('接管空闲设备', async (client) => {
    const value = await client.acquire();
    if (live(client)) { setLease(value); setNotice('已接管空闲设备，期间不领取新任务'); await refreshCapability(client); }
  });
  const release = () => run('释放调试设备', async (client) => {
    await client.release();
    if (live(client)) { setLease(null); setNotice('已释放调试占用'); await refreshCapability(client); }
  });
  const query = () => run('查找控件', async (client) => {
    const timeoutMs = Number(queryWait);
    if (!Number.isInteger(timeoutMs) || timeoutMs < 0 || timeoutMs > 10000) throw new Error('等待时间范围为 0–10000 毫秒');
    const record = await client.command('ui_query', { selector: JSON.parse(selectorText), timeoutMs });
    if (live(client)) setDiagnostic(record.result);
  });
  const diagnosticSummary = diagnostic?.text || diagnostic?.message
    || (diagnostic?.status ? `命令状态：${diagnostic.status}`
      : diagnostic?.found === false ? '未找到匹配图像'
        : diagnostic?.found === true ? '已找到匹配图像，可展开查看位置'
          : Array.isArray(diagnostic?.nodes) ? `返回 ${diagnostic.nodes.length} 个控件`
            : diagnostic?.action ? `已完成页面操作：${diagnostic.action}`
              : '结果已返回，可展开查看详情');
  const resultPanel = diagnostic && <Box sx={{ px: 1.5, py: 1, borderTop: 1, borderColor: 'divider',
    flexShrink: 0, maxHeight: '32%', overflowY: 'auto', bgcolor: 'background.paper' }}>
    <Typography variant="caption" color="text.secondary">最近操作结果</Typography>
    <Typography variant="body2" sx={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', maxHeight: 72, overflow: 'auto' }}>
      {diagnosticSummary}
    </Typography>
    <Box component="details" sx={{ mt: 0.5 }}>
      <Typography component="summary" variant="caption" sx={{ cursor: 'pointer', color: 'primary.main' }}>原始结果</Typography>
      <Box component="pre" aria-label="设备操作结果" sx={{ fontSize: 11, maxHeight: 180, overflow: 'auto',
        whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', mb: 0 }}>{json(diagnostic)}</Box>
    </Box>
  </Box>;

  return <Dialog open fullScreen onClose={close} aria-labelledby="device-debug-title"
    slotProps={{ paper: { sx: { height: '100dvh', maxHeight: '100dvh', m: 0, overflow: 'hidden', bgcolor: 'background.default' } } }}>
    <Box component="header" sx={{ flexShrink: 0, position: 'sticky', top: 0, zIndex: 2, bgcolor: 'background.paper',
      px: { xs: 1.25, sm: 2 }, py: 1, borderBottom: 1, borderColor: 'divider' }}>
      <Stack direction="row" spacing={1} useFlexGap sx={{ flexWrap: 'wrap', alignItems: 'center' }}>
        <Box sx={{ flex: { xs: '1 1 calc(100% - 44px)', md: '1 1 180px' }, minWidth: 0,
          maxWidth: { xs: 'calc(100% - 44px)', md: 340 } }}>
          <Typography id="device-debug-title" variant="subtitle1" noWrap sx={{ fontWeight: 700 }}>
            设备调试{device ? ` · ${device.name}` : ''}
          </Typography>
        </Box>
        {!initialDevice && <TextField select size="small" label="选择设备" value={device?.id || ''}
          sx={{ width: { xs: 170, sm: 190 }, minWidth: 0, order: { xs: 2, md: 0 } }}
          onChange={(event) => setDevice(devices.find((row) => String(row.id) === String(event.target.value)) || null)}>
          {devices.map((row) => <MenuItem key={row.id} value={row.id}>{row.name} · {row.online ? '在线' : '离线'}</MenuItem>)}
        </TextField>}
        <Stack direction="row" spacing={0.75} sx={{ flex: { xs: '1 1 auto', md: '0 0 auto' }, order: { xs: 3, md: 0 } }}>
          <Button size="small" variant="contained" disabled={!device || unavailable}
            onClick={() => run('获取截图与 UI 树', (client) => capture(client))} sx={{ whiteSpace: 'nowrap' }}>获取页面</Button>
          {leaseValid
            ? <Button size="small" variant="outlined" disabled={!!busy} onClick={release} sx={{ whiteSpace: 'nowrap' }}>释放设备</Button>
            : <Button size="small" variant="outlined" disabled={!device || unavailable || taskRunning}
              onClick={acquire} sx={{ whiteSpace: 'nowrap' }}>接管调试</Button>}
        </Stack>
        <Box sx={{ display: { xs: 'none', md: 'block' }, flex: 1, order: { xs: 1, md: 0 } }} />
        <IconButton aria-label="关闭设备调试" onClick={close} size="small"
          sx={{ ml: 'auto', order: { xs: 1, md: 0 } }}><CloseIcon /></IconButton>
      </Stack>
      {device && <Stack direction="row" spacing={0.75} sx={{ alignItems: 'center', mt: 0.75, minWidth: 0, overflowX: 'auto',
        '& > *': { flexShrink: 0 }, '& .MuiChip-root': { height: 22, fontSize: 11 } }}>
        <Chip size="small" color={connected ? 'success' : 'default'} label={connected ? '控制已连接' : '控制未连接'} />
        <Chip size="small" color={state.accessibilityReady ? 'success' : 'warning'} label={state.accessibilityReady ? '无障碍就绪' : '无障碍未就绪'} />
        <Chip size="small" color={taskRunning ? 'warning' : 'default'} label={taskRunning ? `任务执行中 ${state.taskId ? `#${state.taskId}` : ''}` : '设备空闲'} />
        <Chip size="small" color={leaseValid ? 'primary' : 'default'}
          label={leaseValid ? `已接管 · ${Math.max(0, Math.ceil((lease.expiresAt - now) / 1000))} 秒` : '观察模式'} />
        <Button size="small" disabled={!!busy} onClick={() => run('刷新能力状态', refreshCapability)}
          sx={{ py: 0, minHeight: 22, fontSize: 11 }}>刷新状态</Button>
        {busy && <><CircularProgress size={14} /><Typography variant="caption">{busy}</Typography></>}
      </Stack>}
    </Box>

    <Box sx={{ flexShrink: 0, maxHeight: { xs: 100, md: 86 }, overflowY: 'auto',
      '& .MuiAlert-root': { py: 0, px: 1.5, borderRadius: 0 }, '& .MuiAlert-message': { py: 0.75, fontSize: 12 },
      '& .MuiAlert-icon': { py: 0.5, fontSize: 20 }, '& .MuiAlert-action': { py: 0 } }}>
      {error && <Alert severity="error" onClose={() => setError('')}>{error}</Alert>}
      {notice && <Alert severity="success" onClose={() => setNotice('')}>{notice}</Alert>}
      {device && !connected && <Alert severity="info">控制通道未连接，请在新版执行器中开启远程调试。</Alert>}
      {taskRunning && <Alert severity="info">当前可观察页面。请等待本轮任务结束后接管；暂停任务不会立即停止脚本。</Alert>}
    </Box>

    {!device ? <Box sx={{ flex: 1, minHeight: 0, display: 'grid', placeItems: 'center', px: 3 }}>
      <Stack spacing={1} sx={{ maxWidth: 400, textAlign: 'center' }}>
        <Typography variant="h6">选择一台设备开始调试</Typography>
        <Typography variant="body2" color="text.secondary">获取页面后，可在截图旁查看控件、验证操作和识别内容。</Typography>
      </Stack>
    </Box> : <>
      <Tabs value={mobilePane} onChange={(_, value) => setMobilePane(value)} variant="fullWidth"
        aria-label="调试工作区" sx={{ display: { xs: 'flex', md: 'none' }, flexShrink: 0, minHeight: 38,
          bgcolor: 'background.paper', borderBottom: 1, borderColor: 'divider', '& .MuiTab-root': { minHeight: 38, py: 0.5 } }}>
        <Tab value="screen" label="设备画面" />
        <Tab value="tools" label={selected ? '工具 · 已选控件' : '调试工具'} />
      </Tabs>
      <Box component="main" sx={{ flex: 1, minHeight: 0, minWidth: 0, p: { xs: 1, sm: 1.5 }, display: 'grid', gap: 1.5,
        gridTemplateColumns: { xs: 'minmax(0, 1fr)', md: 'minmax(240px, min(30%, 400px)) minmax(0, 1fr)' }, overflow: 'hidden' }}>
        <Box sx={{ display: { xs: mobilePane === 'screen' ? 'flex' : 'none', md: 'flex' }, flexDirection: 'column',
          minWidth: 0, minHeight: 0, overflow: 'hidden', border: 1, borderColor: 'divider', borderRadius: 1.5, bgcolor: 'background.paper' }}>
          <Stack direction="row" spacing={1} sx={{ alignItems: 'center', px: 1.5, py: 1, flexShrink: 0, minWidth: 0, borderBottom: 1, borderColor: 'divider' }}>
            <Typography variant="subtitle2" sx={{ flexShrink: 0 }}>当前画面</Typography>
            <Typography variant="caption" color="text.secondary" noWrap sx={{ minWidth: 0, flex: 1 }}
              title={snapshot?.foregroundPackage || ''}>{snapshot ? snapshot.foregroundPackage || '未知前台' : '等待获取页面'}</Typography>
            <Typography variant="caption" color="text.secondary" sx={{ flexShrink: 0 }}>
              {snapshot ? clock(snapshot.captureFinishedAt) : ''}
            </Typography>
          </Stack>
          {snapshot?.stable === false && <Alert severity="warning" sx={{ py: 0, flexShrink: 0, '& .MuiAlert-message': { py: 0.5, fontSize: 12 } }}>页面发生变化，请刷新后操作。</Alert>}
          <Box ref={bindPictureArea} sx={{ flex: 1, minHeight: 0, minWidth: 0, display: 'flex', alignItems: 'center',
            justifyContent: 'center', overflow: 'hidden', bgcolor: '#edf1f6' }}>
            {image ? <Box sx={{ position: 'relative', flexShrink: 0, width: imageWidth * pictureScale,
              height: imageHeight * pictureScale, lineHeight: 0, boxShadow: '0 2px 16px rgba(18,38,63,0.15)', borderRadius: 0.5 }}>
              <Box component="img" src={image} alt={`${device.name}当前页面截图`}
                sx={{ display: 'block', width: '100%', height: '100%', objectFit: 'contain', borderRadius: 0.5 }} />
              {overlay && <Box aria-label="选中控件范围" sx={{ ...overlay, position: 'absolute', border: '2px solid',
                borderColor: 'error.main', bgcolor: 'rgba(255,0,0,0.12)', pointerEvents: 'none', boxSizing: 'border-box' }} />}
            </Box> : <Stack spacing={1} sx={{ p: 3, maxWidth: 340, textAlign: 'center' }}>
              <Typography variant="subtitle1">{snapshot?.screenshot?.error ? '截图暂不可用' : '查看设备当前页面'}</Typography>
              <Typography variant="body2" color="text.secondary">
                {snapshot?.screenshot?.error || '点击顶部“获取页面”，同时读取截图和 UI 树。'}
              </Typography>
            </Stack>}
          </Box>
          <Box sx={{ flexShrink: 0, borderTop: 1, borderColor: 'divider', px: 1, py: 0.75 }}>
            <Typography variant="caption" color="text.secondary" noWrap component="div" sx={{ textAlign: 'center', fontSize: 10 }}>
              {snapshot ? `${snapshot.displayWidth} × ${snapshot.displayHeight} · 旋转 ${snapshot.rotation}` : '尚无页面快照'}
            </Typography>
          </Box>
        </Box>

        <Box sx={{ display: { xs: mobilePane === 'tools' ? 'flex' : 'none', md: 'flex' }, flexDirection: 'column',
          minWidth: 0, minHeight: 0, overflow: 'hidden', border: 1, borderColor: 'divider', borderRadius: 1.5, bgcolor: 'background.paper' }}>
          <Tabs value={toolTab} onChange={(_, value) => setToolTab(value)} variant="fullWidth" aria-label="设备调试工具"
            sx={{ flexShrink: 0, minHeight: 44, borderBottom: 1, borderColor: 'divider',
              '& .MuiTab-root': { minHeight: 44, minWidth: 0, px: { xs: 0.5, sm: 1 }, fontSize: 13 } }}>
            {[['nodes', '控件'], ['actions', '页面操作'], ['app', 'App'], ['vision', '识别诊断']].map(([value, label]) =>
              <Tab key={value} value={value} label={label} id={`debug-tab-${value}`} aria-controls={`debug-panel-${value}`} />)}
          </Tabs>
          {!leaseValid && <Typography variant="caption" color="text.secondary"
            sx={{ px: 1.5, py: 0.5, flexShrink: 0, bgcolor: 'background.default' }}>
            接管后可点击、输入和启动 App
          </Typography>}

          <Box role="tabpanel" id="debug-panel-nodes" aria-labelledby="debug-tab-nodes"
            sx={{ display: toolTab === 'nodes' ? 'flex' : 'none', flexDirection: 'column', flex: 1, minHeight: 0 }}>
            <Stack direction="row" spacing={1} sx={{ alignItems: 'center', p: 1.25, flexShrink: 0 }}>
              <Typography variant="subtitle2" sx={{ flexShrink: 0 }}>UI 树 · {nodes.length}</Typography>
              <TextField size="small" label="搜索文字、ID 或类型" value={filter} onChange={(e) => setFilter(e.target.value)}
                sx={{ flex: 1, minWidth: 0 }} />
            </Stack>
            {snapshot?.tree?.truncated && <Typography variant="caption" color="warning.main" sx={{ px: 1.5, pb: 0.5, flexShrink: 0 }}>
              UI 树已截断：{(snapshot.tree.reasons || []).join('、') || '达到导出上限'}
            </Typography>}
            {snapshot?.tree?.error && <Typography variant="caption" color="error" sx={{ px: 1.5, pb: 0.5, flexShrink: 0 }}>UI 树：{snapshot.tree.error}</Typography>}
            <Box role="tree" aria-label="页面控件树" sx={{ flex: 1, minHeight: 0, overflowY: 'auto', overflowX: 'hidden', px: 0.75, pb: 1 }}>
              {shownNodes.map((node) => <Button key={node.nodeId} role="treeitem" aria-selected={String(node.nodeId) === selectedId}
                fullWidth size="small" variant={String(node.nodeId) === selectedId ? 'outlined' : 'text'} onClick={() => select(node)}
                title={node.password ? '密码控件' : node.resourceId || node.text || node.description || node.className}
                sx={{ justifyContent: 'flex-start', textAlign: 'left', minHeight: 30, pl: 1 + Math.min(node.displayDepth, 12) * 1.25,
                  textTransform: 'none', overflow: 'hidden', color: String(node.nodeId) === selectedId ? 'primary.main' : 'text.primary' }}>
                <Typography component="span" noWrap variant="caption">
                  {node.password ? '🔒 密码控件' : node.text || node.description || node.resourceId || node.className || node.nodeId}
                  {node.clickable ? ' · 可点击' : ''}
                </Typography>
              </Button>)}
              {!shownNodes.length && <Stack spacing={0.5} sx={{ px: 1, py: 2 }}>
                <Typography variant="body2" color="text.secondary">{snapshot ? '没有匹配的无障碍节点' : '先获取页面，再点选控件'}</Typography>
                <Typography variant="caption" color="text.secondary">选择后可查看画面中的位置、复制定位或测试输入。</Typography>
              </Stack>}
            </Box>
            <Box sx={{ flexShrink: 0, maxHeight: '56%', overflowY: 'auto', borderTop: 1, borderColor: 'divider',
              p: 1.25, bgcolor: 'background.default' }}>
              <Stack spacing={1}>
                <Stack direction="row" spacing={0.5} sx={{ alignItems: 'center', minWidth: 0 }}>
                  <Typography variant="caption" noWrap sx={{ flex: 1, minWidth: 0 }}
                    title={selected?.resourceId || selected?.className || ''}>
                    {selected ? `已选：${selected.password ? '密码控件' : selected.text || selected.description || selected.resourceId || selected.className}` : '点选上方控件，或展开高级定位'}
                  </Typography>
                  <Button size="small" sx={{ display: { xs: 'inline-flex', md: 'none' }, flexShrink: 0 }} disabled={!selected}
                    onClick={() => setMobilePane('screen')}>查看位置</Button>
                </Stack>
                <Stack direction="row" spacing={0.5} useFlexGap sx={{ flexWrap: 'wrap' }}>
                  <Button size="small" onClick={copySelector}>复制定位条件</Button>
                  <Button size="small" disabled={unavailable} onClick={query}>查找 / 等待</Button>
                  <Button size="small" variant="contained" disabled={controlled}
                    onClick={() => interact('ui_action', () => ({ action: 'click', ...target() }))}>点击控件</Button>
                </Stack>
                <Stack direction="row" spacing={0.75}>
                  <TextField size="small" label="输入文字" value={input} onChange={(e) => setInput(e.target.value)}
                    fullWidth sx={{ minWidth: 0 }} />
                  <Button size="small" disabled={controlled} sx={{ flexShrink: 0 }}
                    onClick={() => interact('ui_action', () => ({ action: 'set_text', text: input, ...target() }))}>写入控件</Button>
                </Stack>
                <Box component="details" sx={{ minWidth: 0 }}>
                  <Typography component="summary" variant="caption" sx={{ cursor: 'pointer', color: 'primary.main' }}>高级定位与控件属性</Typography>
                  <Stack spacing={1} sx={{ mt: 1 }}>
                    <TextField size="small" multiline minRows={2} maxRows={4} label="定位条件 JSON" value={selectorText}
                      onChange={(e) => { setSelectorText(e.target.value); setSelectedId(''); }} fullWidth />
                    <TextField size="small" label="等待毫秒（0–10000）" value={queryWait}
                      onChange={(e) => setQueryWait(e.target.value)} sx={{ width: 180 }} />
                    {selected && <Box component="pre" sx={{ fontSize: 11, maxHeight: 150, overflow: 'auto',
                      whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', m: 0 }}>{json(selected)}</Box>}
                  </Stack>
                </Box>
              </Stack>
            </Box>
          </Box>

          <Box role="tabpanel" id="debug-panel-actions" aria-labelledby="debug-tab-actions"
            sx={{ ...panelScroll, display: toolTab === 'actions' ? 'block' : 'none' }}>
            <Stack spacing={1.5}>
              <Typography variant="subtitle2">页面导航</Typography>
              <Box sx={{ display: 'grid', gridTemplateColumns: 'repeat(2,minmax(0,1fr))', gap: 1 }}>
                {[['返回上一页', 'back'], ['回到主页', 'home'], ['向下滚动页面', 'scroll_down'], ['向上滚动页面', 'scroll_up']].map(([label, action]) =>
                  <Button key={action} variant="outlined" disabled={controlled}
                    onClick={() => interact('ui_action', { action, targetPackage: snapshot?.foregroundPackage || '' })}>{label}</Button>)}
              </Box>
              <Typography variant="caption" color="text.secondary">操作后自动刷新页面。当前仅观察时，请先点击顶部“接管调试”。</Typography>
              <Box component="details" sx={detailsStyle}>
                <Typography component="summary">坐标点击、长按与滑动</Typography>
                <Stack spacing={1.25} sx={{ mt: 1.5 }}>
                  <Typography variant="caption" color="text.secondary">使用原始屏幕坐标。坐标操作需要新鲜、稳定的页面快照。</Typography>
                  <Box sx={{ display: 'grid', gridTemplateColumns: 'repeat(2,minmax(0,1fr))', gap: 1 }}>
                    {Object.entries({ x: '起点 X', y: '起点 Y', x2: '终点 X', y2: '终点 Y', duration: '时长（毫秒）' }).map(([key, label]) =>
                      <TextField key={key} size="small" label={label} value={coordinates[key]}
                        onChange={(e) => setCoordinates({ ...coordinates, [key]: e.target.value })} sx={{ minWidth: 0 }} />)}
                  </Box>
                  <Stack direction="row" spacing={0.75} useFlexGap sx={{ flexWrap: 'wrap' }}>
                    <Button disabled={controlled} onClick={() => interact('ui_action', () => ({ action: 'tap', ...numericCoordinates(), targetPackage: snapshot?.foregroundPackage || '' }))}>坐标点击</Button>
                    <Button disabled={controlled} onClick={() => interact('ui_action', () => ({ action: 'long_press', ...numericCoordinates(), duration: Number(coordinates.duration), targetPackage: snapshot?.foregroundPackage || '' }))}>长按</Button>
                    <Button disabled={controlled} onClick={() => interact('ui_action', () => ({ action: 'swipe', ...numericCoordinates(true), targetPackage: snapshot?.foregroundPackage || '' }))}>滑动</Button>
                  </Stack>
                </Stack>
              </Box>
              <Box component="details" sx={detailsStyle}>
                <Typography component="summary">图像与获取参数</Typography>
                <Stack spacing={1.25} sx={{ mt: 1.5 }}>
                  <TextField size="small" label="图片长边（320–2000）" value={maxEdge} onChange={(e) => setMaxEdge(e.target.value)} />
                  <TextField size="small" label="裁剪：左 上 右 下（仅截图）" value={cropText} onChange={(e) => setCropText(e.target.value)} />
                  <Stack direction="row" spacing={1}>
                    <Button disabled={unavailable} onClick={() => run('获取截图', (client) => capture(client, 'screenshot'))}>只取截图</Button>
                    <Button disabled={unavailable} onClick={() => run('获取 UI 树', (client) => capture(client, 'ui_tree'))}>只取 UI 树</Button>
                  </Stack>
                </Stack>
              </Box>
              <Box component="details" sx={detailsStyle}>
                <Typography component="summary">设备能力明细</Typography>
                <Box component="pre" sx={{ fontSize: 11, maxHeight: 220, overflow: 'auto', whiteSpace: 'pre-wrap',
                  overflowWrap: 'anywhere', mb: 0 }}>{json(capability)}</Box>
              </Box>
            </Stack>
          </Box>

          <Box role="tabpanel" id="debug-panel-app" aria-labelledby="debug-tab-app"
            sx={{ ...panelScroll, display: toolTab === 'app' ? 'block' : 'none' }}>
            <Stack spacing={1.5}>
              <Typography variant="subtitle2">打开与管理 App</Typography>
              <TextField size="small" label="App 包名" value={packageName} onChange={(e) => setPackageName(e.target.value)} fullWidth />
              <TextField size="small" label="跳转链接（可选）" value={url} onChange={(e) => setUrl(e.target.value)} fullWidth />
              <Box sx={{ display: 'grid', gridTemplateColumns: 'repeat(2,minmax(0,1fr))', gap: 1 }}>
                <Button variant="contained" disabled={controlled || !packageName}
                  onClick={() => interact('app_open', { packageName, ...(url ? { url } : {}) })}>打开 / 跳转</Button>
                <Button variant="outlined" disabled={unavailable} onClick={() => run('查询 App 状态', async (client) => {
                  const record = await client.command('app_state', packageName ? { packageName } : {});
                  if (live(client)) setDiagnostic(record.result);
                })}>查询状态</Button>
                <Button variant="outlined" disabled={controlled || !packageName} onClick={() => interact('app_restart', { packageName })}>重启 App</Button>
                <Button variant="outlined" color="warning" disabled={controlled || !packageName} onClick={() => interact('app_stop', { packageName })}>停止 App</Button>
              </Box>
              <Typography variant="caption" color="text.secondary">打开、停止和重启需要调试占用。执行结果显示在下方。</Typography>
            </Stack>
          </Box>

          <Box role="tabpanel" id="debug-panel-vision" aria-labelledby="debug-tab-vision"
            sx={{ ...panelScroll, display: toolTab === 'vision' ? 'block' : 'none' }}>
            <Stack spacing={1.5}>
              <Stack direction="row" spacing={1} sx={{ alignItems: 'center', justifyContent: 'space-between' }}>
                <Typography variant="subtitle2">文字与图片识别</Typography>
                <Button variant="contained" size="small" disabled={unavailable} onClick={() => run('OCR 识别', async (client) => {
                  const record = await client.command('ocr', visionArgs()); if (live(client)) setDiagnostic(record.result);
                })}>OCR 识别</Button>
              </Stack>
              <TextField size="small" label="识别范围：左 上 右 下（可选）" value={regionText} fullWidth
                onChange={(e) => setRegionText(e.target.value)} helperText="留空识别整张快照；使用原始屏幕像素。" />
              <Button size="small" variant="outlined" disabled={!selected?.bounds_px} sx={{ alignSelf: 'flex-start' }} onClick={() => {
                const bounds = selected.bounds_px;
                setRegionText((Array.isArray(bounds) ? bounds : [bounds.left, bounds.top, bounds.right, bounds.bottom]).join(' '));
              }}>使用所选控件范围</Button>
              <Box sx={section}>
                <Typography variant="subtitle2" sx={{ mb: 1 }}>模板识图</Typography>
                <Stack direction="row" spacing={1} useFlexGap sx={{ flexWrap: 'wrap', alignItems: 'center' }}>
                  <Button component="label" size="small" variant="outlined" disabled={controlled}>注册图片模板
                    <input hidden type="file" accept="image/png,image/jpeg" onChange={(e) => { uploadTemplate(e.target.files?.[0]); e.target.value = ''; }} />
                  </Button>
                  <Button size="small" variant="contained" disabled={unavailable || !templateId || !snapshot?.snapshotId}
                    onClick={() => run('模板识图', async (client) => {
                      const record = await client.command('find_image', { ...visionArgs(), templateId, threshold: 0.85 });
                      if (live(client)) setDiagnostic(record.result);
                    })}>查找模板</Button>
                  {templateId && <Chip size="small" color="success" label="模板已就绪" />}
                </Stack>
                <Typography variant="caption" color="text.secondary" sx={{ display: 'block', mt: 1 }}>PNG / JPEG，最大 32 KiB。注册模板需要接管设备。</Typography>
              </Box>
              <Stack direction="row" sx={{ ...section, alignItems: 'center', justifyContent: 'space-between' }}>
                <Typography variant="subtitle2">HOOK 诊断</Typography>
                <Button size="small" disabled={unavailable} onClick={() => run('查看 HOOK 状态', async (client) => {
                  const record = await client.command('hook_status', packageName ? { packageName } : {});
                  if (live(client)) setDiagnostic(record.result);
                })}>HOOK 状态</Button>
              </Stack>
            </Stack>
          </Box>
          {resultPanel}
        </Box>
      </Box>
    </>}
  </Dialog>;
}
