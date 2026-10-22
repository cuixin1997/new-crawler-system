import { useMemo, useState } from 'react';
import { Alert, Box, Button, Drawer, IconButton, MenuItem, TextField, Typography } from '@mui/material';
import CloseIcon from '@mui/icons-material/Close';
import ContentCopyIcon from '@mui/icons-material/ContentCopy';
import { COMMAND_GROUPS, COMMANDS, parameterKindLabel } from './scriptCommands.js';

export default function ScriptCommandDocs({ open, docked, onClose }) {
  const [query, setQuery] = useState('');
  const [group, setGroup] = useState('all');
  const [copyStatus, setCopyStatus] = useState(null);
  const matches = useMemo(() => {
    const words = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
    return COMMANDS.filter((command) => (group === 'all' || command.group === group)
      && words.every((word) => [command.signature, command.description, command.notes, command.returns,
        COMMAND_GROUPS.find((item) => item.id === command.group).title,
        ...Object.entries(command.returnFields || {}).map(([name, description]) => `${name} ${description}`),
        ...command.parameters.map((parameter) => `${parameter.label} ${parameter.description}`)]
        .join(' ').toLowerCase().includes(word)));
  }, [group, query]);

  async function copyExample(command) {
    try {
      await navigator.clipboard.writeText(command.example);
      setCopyStatus({ severity: 'success', text: `已复制 ${command.signature.split('(')[0]} 示例` });
    } catch {
      setCopyStatus({ severity: 'info', text: '浏览器未允许复制，请直接选择下方示例文本复制。' });
    }
  }

  const content = <Box component="aside" aria-label="内置命令文档" sx={{ height: '100%', minHeight: 0,
    display: 'flex', flexDirection: 'column', bgcolor: 'background.paper' }}>
    <Box sx={{ display: 'flex', alignItems: 'center', gap: 1, px: 1.5, py: 0.7, borderBottom: 1, borderColor: 'divider' }}>
      <Typography variant="subtitle2" sx={{ flex: 1 }}>内置命令文档</Typography>
      <IconButton size="small" onClick={onClose} aria-label="收起内置命令文档"><CloseIcon fontSize="small" /></IconButton>
    </Box>
    <Box sx={{ p: 1.5, display: 'grid', gap: 1, borderBottom: 1, borderColor: 'divider' }}>
      <TextField size="small" fullWidth label="搜索内置命令" placeholder="例如：上传、点击、create_detail"
        value={query} onChange={(event) => setQuery(event.target.value)} />
      <TextField select size="small" fullWidth label="命令分类" value={group} onChange={(event) => setGroup(event.target.value)}>
        <MenuItem value="all">全部分类（{COMMANDS.length}）</MenuItem>
        {COMMAND_GROUPS.map((item) => <MenuItem key={item.id} value={item.id}>{item.title}</MenuItem>)}
      </TextField>
      <Typography variant="caption" color="text.secondary">找到 {matches.length} 项 · 展开查看参数与示例</Typography>
    </Box>
    <Box sx={{ flex: 1, minHeight: 0, overflowY: 'auto', overflowX: 'hidden', p: 1.5, overflowWrap: 'anywhere' }}>
      <Typography variant="caption" component="p" color="text.secondary" sx={{ mt: 0, mb: 1.5 }}>
        在 BaseTask 子类中用 self；页面对象持有任务时改用 self.task。输入点号或按 Ctrl+Space 联想，输入左括号查看参数。
        文档覆盖脚本公开接口；ctx 为底层上下文，优先使用各能力门面。
      </Typography>
      {copyStatus && <Alert severity={copyStatus.severity} onClose={() => setCopyStatus(null)} sx={{ mb: 1 }}>{copyStatus.text}</Alert>}
      {!matches.length && <Typography variant="body2" color="text.secondary">没有匹配命令，请更换关键词或分类。</Typography>}
      {COMMAND_GROUPS.map((section) => {
        const items = matches.filter((command) => command.group === section.id);
        if (!items.length) return null;
        return <Box key={section.id} sx={{ mb: 2 }}>
          <Typography variant="subtitle2" sx={{ mb: 0.5 }}>{section.title} · {items.length}</Typography>
          <Typography variant="caption" component="p" color="text.secondary" sx={{ mt: 0, mb: 1 }}>{section.capability}</Typography>
          {section.id === 'init' && <Typography variant="caption" component="p" sx={{ mb: 1 }}>
            根目录 init.py 可定义 HOOK = {'{'}"package": "com.example.app", "rules": [
            {'{'}"host": "api.example.com", "path": "/api/items", "maxBodyBytes": 20971520{'}'}]{'}'}。
            路径精确匹配，不含查询参数；正文上限 1~20971520 字节。声明规则时须勾选 hook。
            HOOK = None 走旧包兼容流程，不能视为关闭采集；rules=[] 仅表示本包不声明接口，同目标其他业务规则仍会合并。initialize(ctx) 是可选初始化入口。
          </Typography>}
          {items.map((command) => <Box component="details" key={command.id} data-command-id={command.id}
            sx={{ border: 1, borderColor: 'divider', borderRadius: 1, mb: 1, '&[open]': { borderColor: 'primary.main' } }}>
            <Box component="summary" sx={{ cursor: 'pointer', px: 1.2, py: 1, fontSize: 13,
              '&::marker': { color: 'text.secondary' }, '&:focus-visible': { outline: '2px solid', outlineColor: 'primary.main' } }}>
              <Box component="code" sx={{ fontWeight: 600 }}>{section.receiver}.{command.name}{command.kind === 'method' ? '()' : ''}</Box>
              <Typography variant="caption" component="div" color="text.secondary" sx={{ mt: 0.4 }}>{command.description}</Typography>
            </Box>
            <Box sx={{ px: 1.2, pb: 1.2, borderTop: 1, borderColor: 'divider' }}>
              <Box component="pre" sx={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', fontSize: 12, p: 1,
                bgcolor: 'action.hover', borderRadius: 1 }}>{command.signature}</Box>
              {command.parameters.map((parameter) => <Box key={parameter.label} sx={{ mb: 0.7 }}>
                <Typography variant="caption" component="code" sx={{ fontWeight: 700 }}>{parameter.label}</Typography>
                <Typography variant="caption" color="text.secondary">（{parameterKindLabel(parameter)}）</Typography>
                <Typography variant="caption" component="div">{parameter.description}</Typography>
              </Box>)}
              <Typography variant="caption" component="p">返回：{command.returns}</Typography>
              {Object.entries(command.returnFields || {}).map(([name, description]) => <Typography key={name} variant="caption" component="p">
                <code>{name}</code>：{description}
              </Typography>)}
              {command.notes && <Typography variant="caption" component="p" color="text.secondary">{command.notes}</Typography>}
              <Button size="small" startIcon={<ContentCopyIcon />} onClick={() => copyExample(command)}>复制示例</Button>
              <Box component="pre" sx={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', fontSize: 12, m: 0, mt: 0.5,
                p: 1, bgcolor: 'action.hover', borderRadius: 1 }}>{command.example}</Box>
            </Box>
          </Box>)}
        </Box>;
      })}
    </Box>
  </Box>;

  if (docked) return open ? <Box sx={{ width: 360, flexShrink: 0, minHeight: 0,
    borderLeft: 1, borderColor: 'divider' }}>{content}</Box> : null;
  return <Drawer anchor="right" open={open} onClose={onClose} sx={{ zIndex: (theme) => theme.zIndex.modal + 1 }}
    slotProps={{ paper: { sx: { width: 'min(420px, 100vw)' } } }}>{content}</Drawer>;
}
