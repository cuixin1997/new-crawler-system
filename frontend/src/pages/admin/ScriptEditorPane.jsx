import { lazy, Suspense, useRef, useState } from 'react';
import { Box, ToggleButton, ToggleButtonGroup, Typography } from '@mui/material';
const CodeEditor = lazy(() => import('./ScriptCodeEditor.jsx'));
const CommandEditor = lazy(() => import('./ScriptCommandEditor.jsx'));

export default function ScriptEditorPane({ path, value, files, onChange, onSave, readOnly, onVisualCommit, registerVisualFlush }) {
  const [mode, setMode] = useState('commands');
  const flushRef = useRef(null);
  // Keep the callback stable so Monaco keystrokes do not tear down the visual editor's save hook.
  const registerRef = useRef((fn) => { flushRef.current = fn; registerVisualFlush(fn); });
  const python = /\.py$/i.test(path);
  const view = python ? mode : 'code';
  const loading = <Box sx={{ flex: 1, p: 2 }}>正在加载编辑器…</Box>;
  return <Box sx={{ display: 'flex', flexDirection: 'column', flex: 1, minHeight: 0, minWidth: 0, containerType: 'inline-size', containerName: 'scriptpane' }}>
    {python && <Box sx={{ display: 'flex', flexWrap: 'wrap', gap: 1, alignItems: 'center', px: 1, py: 0.5,
      borderBottom: 1, borderColor: 'divider' }}>
      <ToggleButtonGroup exclusive size="small" value={view} aria-label="脚本编辑视图"
        onChange={(_, next) => { if (next && (!flushRef.current || flushRef.current())) setMode(next); }}>
        <ToggleButton value="commands">普通视图</ToggleButton><ToggleButton value="code">Python 代码</ToggleButton>
      </ToggleButtonGroup>
      <Typography variant="caption" color="text.secondary">普通视图与 Python 共用一份脚本</Typography>
    </Box>}
    <Box sx={{ flex: 1, minHeight: 0, minWidth: 0, display: 'flex', flexDirection: 'column', '@container scriptpane (min-width: 900px)': { flexDirection: 'row' } }}>
      {view === 'commands' && <Box sx={{ flex: 1, minWidth: 0, minHeight: 0, display: 'flex' }}>
        <Suspense fallback={loading}><CommandEditor path={path} value={value} files={files} readOnly={readOnly}
          onCommit={onVisualCommit} registerFlush={registerRef.current} /></Suspense>
      </Box>}
      {view === 'code' && <Box sx={{ flex: 1, minWidth: 0, minHeight: 0, display: 'flex' }}>
        <Suspense fallback={loading}><CodeEditor path={path} value={value} files={files} onChange={onChange} onSave={onSave} readOnly={readOnly} /></Suspense>
      </Box>}
    </Box>
  </Box>;
}
