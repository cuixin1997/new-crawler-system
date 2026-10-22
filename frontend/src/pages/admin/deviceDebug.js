const TERMINAL = new Set(['succeeded', 'failed', 'expired', 'unknown']);
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

export function deviceCommandKey(random = globalThis.crypto) {
  const bytes = random.getRandomValues(new Uint8Array(16));
  return Array.from(bytes, (value) => value.toString(16).padStart(2, '0')).join('');
}

export class DeviceDebugError extends Error {
  constructor(message, operation = null) {
    const descriptions = {
      DEVICE_BUSY: '设备正在执行任务，请等待当前轮次结束后再接管',
      SNAPSHOT_STALE: '页面快照已过期或页面发生变化，请重新获取页面后操作',
      SNAPSHOT_UNSTABLE: '采集期间页面发生变化，请重新获取页面后操作',
      SNAPSHOT_REQUIRED: '请先获取页面，再使用坐标操作',
      SNAPSHOT_EXPIRED_OR_UNKNOWN: '页面快照已失效，请重新获取页面',
      FOREGROUND_CHANGED: '前台 App 已变化，请重新获取页面后操作',
      EDITABLE_SELECTOR_REQUIRED: '该控件缺少可编辑定位信息，请填写定位条件后输入',
      NODE_NOT_ACTIONABLE: '控件不可见或不可用，请重新获取页面并选择控件',
      TEMPLATE_EXPIRED_OR_UNKNOWN: '图片模板已过期，请重新注册模板',
    };
    super(descriptions[message] || message); this.operation = operation;
  }
}

/** One device and one login for the whole dialog lifetime. Mutations are never retried. */
export class DeviceDebugSession {
  constructor(api, deviceId, options = {}) {
    this.api = api;
    this.deviceId = deviceId;
    this.closed = false;
    this.lease = null;
    this.sleep = options.sleep || sleep;
    this.now = options.now || Date.now;
    this.makeKey = options.makeKey || deviceCommandKey;
    this.pollMs = options.pollMs ?? 400;
    this.maxWaitMs = options.maxWaitMs ?? 45000;
  }
  ensure() { if (this.closed) throw new DeviceDebugError('调试窗口已关闭'); }
  async capabilities() {
    this.ensure();
    const result = await this.api('DeviceDebug.Capabilities', { deviceId: this.deviceId });
    this.ensure();
    return result;
  }
  async wait(record, cleanup = false) {
    const started = this.now();
    while (!TERMINAL.has(record.status)) {
      if (!cleanup) this.ensure();
      if (!record.operationId) throw new DeviceDebugError('服务未返回命令编号', record);
      if (this.now() - started >= this.maxWaitMs) throw new DeviceDebugError('结果等待超时，请刷新现场后核对；操作不会自动重试', record);
      await this.sleep(this.pollMs);
      if (!cleanup) this.ensure();
      record = await this.api('DeviceDebug.Operation', { operationId: record.operationId });
    }
    return record;
  }
  check(record) {
    if (record.status !== 'succeeded' || record.ok === false) {
      const message = record.status === 'unknown' ? '操作结果不确定，请重新查看页面确认，勿直接重复操作'
        : record.error || (record.status === 'expired' ? '命令已过期' : '设备操作失败');
      throw new DeviceDebugError(typeof message === 'string' ? message : message.message || JSON.stringify(message), record);
    }
    return record;
  }
  async command(operation, args = {}, leaseId = this.lease?.leaseId || '') {
    this.ensure();
    const record = await this.api('DeviceDebug.Command', {
      deviceId: this.deviceId, operation, arguments: JSON.stringify(args), leaseId, idempotencyKey: this.makeKey(),
    }, { post: true });
    this.ensure();
    const result = await this.wait(record);
    this.ensure();
    return this.check(result);
  }
  async acquire(ttlSeconds = 120) {
    this.ensure();
    const accepted = await this.api('DeviceDebug.Acquire', {
      deviceId: this.deviceId, ttlSeconds, idempotencyKey: this.makeKey(),
    }, { post: true });
    // A close during acquisition must still observe and release the lease it created.
    const record = this.check(await this.wait(accepted, true));
    const lease = record.result;
    if (!lease?.leaseId) throw new DeviceDebugError('设备未返回调试占用编号', record);
    this.lease = lease;
    if (this.closed) { await this.release(); this.ensure(); }
    return lease;
  }
  async release() {
    const lease = this.lease;
    if (!lease) return null;
    this.lease = null;
    const record = await this.api('DeviceDebug.Release', {
      deviceId: this.deviceId, leaseId: lease.leaseId, idempotencyKey: this.makeKey(),
    }, { post: true });
    if (this.closed) return record;
    return this.check(await this.wait(record));
  }
  async artifact(operationId, artifactId) {
    this.ensure();
    const value = await this.api('DeviceDebug.Artifact', { operationId, artifactId });
    this.ensure();
    if (!['image/png', 'image/jpeg', 'image/webp'].includes(value.mimeType)
        || typeof value.data !== 'string' || value.data.length > 5 * 1024 * 1024
        || !/^[A-Za-z0-9+/]*={0,2}$/.test(value.data)) throw new DeviceDebugError('截图格式无效或过大');
    return `data:${value.mimeType};base64,${value.data}`;
  }
  close() { this.closed = true; return this.release().catch(() => null); }
}

export function selectorForNode(node) {
  if (!node) return {};
  if (node.resourceId) return { id: node.resourceId };
  if (!node.password && node.description) return { desc: node.description, ...(node.className ? { class_name: node.className } : {}) };
  if (!node.password && node.text) return { text: node.text, ...(node.className ? { class_name: node.className } : {}) };
  return node.className ? { class_name: node.className } : {};
}

export function captureArguments(operation, maxEdge = 1600, crop = null) {
  if (operation === 'ui_tree') return { maxNodes: 400, maxDepth: 25 };
  if (!Number.isInteger(maxEdge) || maxEdge < 320 || maxEdge > 2000) throw new DeviceDebugError('图片长边请输入 320–2000 的整数');
  if (operation === 'screenshot') return { maxEdge, ...(crop ? { crop } : {}) };
  if (operation === 'snapshot') return { maxEdge, maxNodes: 400, maxDepth: 25 };
  throw new DeviceDebugError('不支持的页面获取方式');
}

export function recognitionRegion(text, snapshot = null) {
  if (!text.trim()) return null;
  const values = text.trim().split(/[,，\s]+/).map(Number);
  if (values.length !== 4 || !values.every((value) => Number.isInteger(value) && value >= 0 && value <= 32768)
      || values[2] <= values[0] || values[3] <= values[1])
    throw new DeviceDebugError('识别范围格式：左 上 右 下，须为有效的屏幕像素矩形');
  if (snapshot?.displayWidth > 0 && snapshot?.displayHeight > 0
      && (values[2] > snapshot.displayWidth || values[3] > snapshot.displayHeight))
    throw new DeviceDebugError('识别范围超出当前屏幕，请重新选择范围');
  return { left: values[0], top: values[1], right: values[2], bottom: values[3] };
}

/** UI bounds are physical screen pixels; CSS overlay uses the captured crop's coordinate system. */
export function nodeOverlay(node, snapshot) {
  const raw = node?.bounds_px;
  const bounds = Array.isArray(raw) ? raw : raw && [raw.left, raw.top, raw.right, raw.bottom];
  const shot = snapshot?.screenshot;
  const transformed = shot?.imageToDisplayScaleX > 0 && shot?.imageToDisplayScaleY > 0;
  const crop = shot?.crop;
  const originX = transformed ? shot.displayOffsetX || 0 : crop?.left || 0;
  const originY = transformed ? shot.displayOffsetY || 0 : crop?.top || 0;
  const width = transformed ? shot.width * shot.imageToDisplayScaleX : crop ? crop.right - crop.left : snapshot?.displayWidth;
  const height = transformed ? shot.height * shot.imageToDisplayScaleY : crop ? crop.bottom - crop.top : snapshot?.displayHeight;
  if (!bounds || bounds.length !== 4 || !bounds.every(Number.isFinite) || !(width > 0 && height > 0)) return null;
  const [x1, y1, x2, y2] = bounds;
  const left = Math.max(0, Math.min(width, x1 - originX));
  const top = Math.max(0, Math.min(height, y1 - originY));
  const right = Math.max(0, Math.min(width, x2 - originX));
  const bottom = Math.max(0, Math.min(height, y2 - originY));
  if (right <= left || bottom <= top) return null;
  return { left: `${left / width * 100}%`, top: `${top / height * 100}%`,
    width: `${(right - left) / width * 100}%`, height: `${(bottom - top) / height * 100}%` };
}

export function orderedNodes(nodes = []) {
  const byParent = new Map(), ids = new Set(nodes.map((node) => String(node.nodeId)));
  for (const node of nodes) {
    const parent = node.parentId == null || !ids.has(String(node.parentId)) ? '' : String(node.parentId);
    if (!byParent.has(parent)) byParent.set(parent, []);
    byParent.get(parent).push(node);
  }
  const out = [], seen = new Set();
  const visit = (node, depth) => {
    const id = String(node.nodeId);
    if (seen.has(id)) return;
    seen.add(id); out.push({ ...node, displayDepth: Math.min(depth, 25) });
    for (const child of byParent.get(id) || []) visit(child, depth + 1);
  };
  for (const node of byParent.get('') || []) visit(node, 0);
  for (const node of nodes) if (!seen.has(String(node.nodeId))) visit(node, 0);
  return out;
}
