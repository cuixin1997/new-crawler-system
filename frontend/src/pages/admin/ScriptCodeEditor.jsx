import { useEffect, useRef } from 'react';
import { Box, Typography, useTheme } from '@mui/material';
import Editor, { loader } from '@monaco-editor/react';
import * as monaco from 'monaco-editor/editor';
import 'monaco-editor/features/register.all';
import 'monaco-editor/languages/definitions/python/register';
import 'monaco-editor/languages/definitions/markdown/register';
import 'monaco-editor/languages/definitions/html/register';
import 'monaco-editor/languages/features/json/register';
import editorWorker from '../../../node_modules/monaco-editor/esm/vs/editor/editor.worker.js?worker';
import jsonWorker from '../../../node_modules/monaco-editor/esm/vs/language/json/json.worker.js?worker';

// Bundle Monaco with the frontend. The management page also works without a CDN.
self.MonacoEnvironment = {
  getWorker(_moduleId, label) {
    return label === 'json' ? new jsonWorker() : new editorWorker();
  },
};
loader.config({ monaco });

const TASK_MEMBERS = [
  ['log', 'log("${1:消息}")', '写入任务日志'],
  ['ctx', 'ctx', '执行器运行上下文'],
  ['params', 'params', '任务参数字典'],
  ['task_id', 'task_id', '当前任务编号'],
  ['biz_code', 'biz_code', '当前业务编码'],
  ['timeout_seconds', 'timeout_seconds', '任务超时秒数'],
  ['timeout_reached', 'timeout_reached()', '是否已达到任务超时'],
  ['remaining_seconds', 'remaining_seconds()', '剩余秒数'],
  ['setup', 'setup()', '任务开始前的可选初始化'],
  ['teardown', 'teardown()', '任务结束时的可选清理'],
  ['run', 'run()', '任务主体'],
  ['ui', 'ui', '无障碍能力（需声明 accessibility）'],
  ['hook', 'hook', 'OkHttp HOOK 能力（需声明 hook）'],
];
const UI_MEMBERS = [
  ['click_text', 'click_text("${1:文本}")', '按文本点击'],
  ['click_id', 'click_id("${1:资源 ID}")', '按资源 ID 点击'],
  ['click_desc', 'click_desc("${1:描述}")', '按描述点击'],
  ['set_text_by_id', 'set_text_by_id("${1:资源 ID}", "${2:内容}")', '按 ID 输入'],
  ['set_text_by_text', 'set_text_by_text("${1:提示文本}", "${2:内容}")', '按文本输入'],
  ['wait_text', 'wait_text("${1:文本}")', '等待文本出现'],
  ['wait_gone_text', 'wait_gone_text("${1:文本}")', '等待文本消失'],
  ['scroll_down', 'scroll_down()', '向下滚动'],
  ['scroll_up', 'scroll_up()', '向上滚动'],
  ['back', 'back()', '返回'],
  ['home', 'home()', '回桌面'],
  ['dump', 'dump()', '获取可见节点 JSON'],
  ['screenshot', 'screenshot()', '保存截图并返回路径'],
];
const HOOK_MEMBERS = [
  ['wait', 'wait("${1:host}", "${2:path}", ${3:30})', '等待匹配的请求镜像'],
  ['latest', 'latest()', '读取最新镜像，不消费'],
  ['clear', 'clear()', '清空旧镜像'],
  ['stats', 'stats()', '查看镜像统计'],
];
const SNIPPETS = [
  ['任务入口', 'from base_task import BaseTask\n\nclass ${1:AppTask}(BaseTask):\n    def run(self):\n        ${2:pass}\n\nTaskClass = ${1:AppTask}', '带 TaskClass 的 app.py 入口'],
  ['页面类', 'class ${1:PageName}:\n    def __init__(self, task):\n        self.task = task\n\n    def collect(self):\n        ${2:pass}', '独立页面文件的类模板'],
  ['日志', 'self.log("${1:消息}")', '写入云端任务日志'],
];

function languageFor(path) {
  if (/\.pyw?$/i.test(path)) return 'python';
  if (/\.json$/i.test(path)) return 'json';
  if (/\.md$/i.test(path)) return 'markdown';
  if (/\.html?$/i.test(path)) return 'html';
  return 'plaintext';
}

function projectModules(files) {
  return files.filter((file) => /\.py$/i.test(file.path) && !file.path.endsWith('/__init__.py'))
    .map((file) => file.path.replace(/\.py$/i, '').replace(/\//g, '.'));
}

function projectSymbols(files) {
  return files.filter((file) => /\.py$/i.test(file.path)).flatMap((file) => {
    const symbols = [];
    for (const match of file.content.matchAll(/^\s*(class|(?:async\s+)?def)\s+([A-Za-z_]\w*)/gm)) {
      symbols.push({ name: match[2], type: match[1] === 'class' ? 'class' : 'function', path: file.path });
    }
    return symbols;
  });
}

export default function ScriptCodeEditor({ path, value, files, onChange, onSave }) {
  const theme = useTheme();
  const filesRef = useRef(files);
  const saveRef = useRef(onSave);
  filesRef.current = files;
  saveRef.current = onSave;

  useEffect(() => {
    const provider = monaco.languages.registerCompletionItemProvider('python', {
      triggerCharacters: ['.'],
      provideCompletionItems(model, position) {
        const before = model.getLineContent(position.lineNumber).slice(0, position.column - 1);
        const word = model.getWordUntilPosition(position);
        const range = { startLineNumber: position.lineNumber, endLineNumber: position.lineNumber,
          startColumn: word.startColumn, endColumn: word.endColumn };
        const importMatch = before.match(/^\s*(?:from|import)\s+([\w.]*)$/);
        if (importMatch) {
          const typed = importMatch[1];
          const importRange = { ...range, startColumn: position.column - typed.length, endColumn: position.column };
          return { suggestions: projectModules(filesRef.current).filter((name) => name.startsWith(typed))
            .map((name) => ({ label: name, kind: monaco.languages.CompletionItemKind.Module,
              insertText: name, detail: '项目内 Python 模块', range: importRange })) };
        }
        const memberMatch = before.match(/(?:self(?:\.task)?|task)\.(ui\.|hook\.)?\w*$/);
        if (memberMatch) {
          const members = memberMatch[1] === 'ui.' ? UI_MEMBERS
            : memberMatch[1] === 'hook.' ? HOOK_MEMBERS : TASK_MEMBERS;
          return { suggestions: members.map(([label, insertText, detail]) => ({
            label, kind: monaco.languages.CompletionItemKind.Method, insertText, detail, range,
            insertTextRules: monaco.languages.CompletionItemInsertTextRule.InsertAsSnippet,
          })) };
        }
        const symbols = projectSymbols(filesRef.current).map(({ name, type, path }) => ({
          label: name, kind: type === 'class' ? monaco.languages.CompletionItemKind.Class
            : monaco.languages.CompletionItemKind.Function,
          insertText: name, detail: path, range,
        }));
        return { suggestions: [...symbols, ...SNIPPETS.map(([label, insertText, detail]) => ({
          label, kind: monaco.languages.CompletionItemKind.Snippet, insertText, detail, range,
          insertTextRules: monaco.languages.CompletionItemInsertTextRule.InsertAsSnippet,
        }))] };
      },
    });
    return () => provider.dispose();
  }, []);

  const onMount = (editor, instance) => {
    editor.addCommand(instance.KeyMod.CtrlCmd | instance.KeyCode.KeyS, () => saveRef.current());
  };

  return <Box sx={{ minWidth: 0, minHeight: 0, flex: 1, borderColor: 'divider',
    overflow: 'hidden', display: 'flex', flexDirection: 'column' }}>
    <Box sx={{ px: 1.5, py: 0.6, bgcolor: 'action.hover', borderBottom: 1, borderColor: 'divider' }}>
      <Typography variant="caption" sx={{ fontFamily: 'monospace' }}>{path} · Ctrl+Space 补全 · Ctrl+F 搜索 · Ctrl+S 保存草稿</Typography>
    </Box>
    <Box sx={{ flex: 1, minHeight: 0 }}><Editor key={path} height="100%"
      path={`file:///script-project/${path}`} language={languageFor(path)}
      theme={theme.palette.mode === 'dark' ? 'vs-dark' : 'vs'} value={value} onChange={(next) => onChange(next ?? '')}
      onMount={onMount} options={{ automaticLayout: true, fontSize: 14, tabSize: 4, insertSpaces: true,
        minimap: { enabled: false }, scrollBeyondLastLine: false, wordWrap: 'on', lineNumbers: 'on',
        quickSuggestions: true, wordBasedSuggestions: 'matchingDocuments',
        suggestOnTriggerCharacters: true, acceptSuggestionOnEnter: 'on',
        bracketPairColorization: { enabled: true }, stickyScroll: { enabled: false },
      }} /></Box>
  </Box>;
}
