import { useEffect, useMemo, useState } from 'react';
import { Box, ListItemButton, Typography } from '@mui/material';
import ChevronRightIcon from '@mui/icons-material/ChevronRight';
import ExpandMoreIcon from '@mui/icons-material/ExpandMore';
import FolderIcon from '@mui/icons-material/Folder';
import FolderOpenIcon from '@mui/icons-material/FolderOpen';
import InsertDriveFileIcon from '@mui/icons-material/InsertDriveFile';

function buildTree(files) {
  const root = { folders: new Map(), files: [] };
  for (const file of files) {
    const parts = file.path.split('/');
    let parent = root;
    let path = '';
    for (const name of parts.slice(0, -1)) {
      path = path ? `${path}/${name}` : name;
      if (!parent.folders.has(name)) parent.folders.set(name, { name, path, folders: new Map(), files: [] });
      parent = parent.folders.get(name);
    }
    parent.files.push({ name: parts.at(-1), path: file.path });
  }
  return root;
}

export default function ScriptFileTree({ files, entry, selectedFile, selectedFolder, changedPaths,
  onSelectFile, onSelectFolder }) {
  const tree = useMemo(() => buildTree(files), [files]);
  const [collapsed, setCollapsed] = useState(() => new Set());

  useEffect(() => {
    if (!selectedFile || selectedFolder !== null) return;
    const parts = selectedFile.split('/').slice(0, -1);
    setCollapsed((current) => {
      const next = new Set(current);
      let path = '';
      for (const part of parts) {
        path = path ? `${path}/${part}` : part;
        next.delete(path);
      }
      return next.size === current.size ? current : next;
    });
  }, [selectedFile, selectedFolder]);

  const toggle = (path) => setCollapsed((current) => {
    const next = new Set(current);
    if (next.has(path)) next.delete(path); else next.add(path);
    return next;
  });

  function renderChildren(parent, depth = 0) {
    const folders = [...parent.folders.values()].sort((a, b) => a.name.localeCompare(b.name));
    const leafFiles = [...parent.files].sort((a, b) => a.name.localeCompare(b.name));
    return <>
      {folders.map((folder) => <Box key={folder.path}>
        <ListItemButton dense role="treeitem" aria-level={depth + 1} aria-expanded={!collapsed.has(folder.path)}
          aria-label={`文件夹 ${folder.path}`} title={folder.path} selected={selectedFolder === folder.path}
          onClick={() => { onSelectFolder(folder.path); toggle(folder.path); }}
          sx={{ pl: 1 + depth * 2, minHeight: 34, gap: 0.7 }}>
          {collapsed.has(folder.path) ? <ChevronRightIcon sx={{ fontSize: 18 }} /> : <ExpandMoreIcon sx={{ fontSize: 18 }} />}
          {collapsed.has(folder.path) ? <FolderIcon color="primary" sx={{ fontSize: 18 }} />
            : <FolderOpenIcon color="primary" sx={{ fontSize: 18 }} />}
          <Typography variant="body2" noWrap sx={{ flex: 1 }}>{folder.name}</Typography>
        </ListItemButton>
        {!collapsed.has(folder.path) && renderChildren(folder, depth + 1)}
      </Box>)}
      {leafFiles.map((file) => <ListItemButton key={file.path} dense role="treeitem"
        aria-level={depth + 1} aria-label={`文件 ${file.path}`} title={file.path}
        selected={selectedFolder === null && selectedFile === file.path}
        onClick={() => onSelectFile(file.path)} sx={{ pl: 3.2 + depth * 2, minHeight: 34, gap: 0.8 }}>
        <InsertDriveFileIcon sx={{ fontSize: 17, color: 'text.secondary' }} />
        <Typography variant="body2" noWrap sx={{ flex: 1, fontFamily: 'monospace', fontSize: 12.5 }}>
          {file.name}
        </Typography>
        {file.path === entry && <Typography variant="caption" color="primary">入口</Typography>}
        {changedPaths.has(file.path) && <Box component="span" aria-label="已修改"
          sx={{ width: 6, height: 6, borderRadius: '50%', bgcolor: 'warning.main', flexShrink: 0 }} />}
      </ListItemButton>)}
    </>;
  }

  return <Box role="tree" aria-label="脚本文件" sx={{ overflowY: 'auto', flex: 1, minHeight: 0, py: 0.5 }}>
    <ListItemButton dense selected={selectedFolder === ''} onClick={() => onSelectFolder('')}
      sx={{ minHeight: 34, gap: 0.8 }} aria-label="项目根目录">
      <FolderOpenIcon color="primary" sx={{ fontSize: 19 }} />
      <Typography variant="body2" fontWeight={600}>项目文件</Typography>
      <Typography variant="caption" color="text.secondary" sx={{ ml: 'auto' }}>{files.length}</Typography>
    </ListItemButton>
    {renderChildren(tree)}
  </Box>;
}
