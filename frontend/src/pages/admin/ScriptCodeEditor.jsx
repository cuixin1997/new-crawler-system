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
  ['run_count', 'run_count', '本次执行轮次；后端缺失时为 0，新写接口会拒绝'],
  ['level', 'level', '任务级别：0 跟任务、1 一级、2 二级'],
  ['parent_task_id', 'parent_task_id', '上级任务编号，跟任务为 0'],
  ['biz_code', 'biz_code', '当前业务编码'],
  ['timeout_seconds', 'timeout_seconds', '任务超时秒数'],
  ['timeout_reached', 'timeout_reached()', '是否已达到任务超时'],
  ['remaining_seconds', 'remaining_seconds()', '剩余秒数'],
  ['sleep', 'sleep(${1:1})', '可中断等待，任务取消或超时时停止'],
  ['setup', 'setup()', '任务开始前的可选初始化'],
  ['teardown', 'teardown()', '任务结束时的可选清理'],
  ['run', 'run()', '任务主体'],
  ['ui', 'ui', '无障碍能力（需声明 accessibility）'],
  ['hook', 'hook', 'OkHttp HOOK 能力（需声明 hook）'],
  ['app', 'app', '内置应用命令（Java 实现，仅任务期间可用）'],
  ['vision', 'vision', '本地模板找图与中文 OCR；屏幕识别需 accessibility'],
  ['tasks', 'tasks', '授权任务查询、详情任务创建、RabbitMQ JSON 上传'],
];
const UI_MEMBERS = [
  ['find_all', 'find_all({"${1:text}": "${2:文本}"})', '查询匹配控件列表，返回结构化节点'],
  ['wait_for', 'wait_for({"${1:text}": "${2:文本}"}, timeout=${3:10})', '等待匹配控件，超时返回 None'],
  ['set_text', 'set_text({"editable": True}, "${1:内容}")', '向匹配的可编辑控件输入'],
  ['click_center', 'click_center({"${1:text}": "${2:文本}"}, jitter_px=${3:3})', '控件内真实触屏点击，限制随机偏移范围'],
  ['tap', 'tap(${1:100}, ${2:200}, jitter_px=${3:3})', '真实坐标点击，jitter_px=0 禁用偏移'],
  ['swipe', 'swipe(${1:500}, ${2:1500}, ${3:500}, ${4:500}, duration_ms=${5:300}, jitter_px=${6:3})', '真实滑动，起终点和路径小幅扰动'],
  ['long_press', 'long_press(${1:100}, ${2:200}, duration_ms=${3:600}, jitter_px=${4:3})', '真实触屏长按'],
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
  ['poll', 'poll("${1:host}", "${2:path}", timeout=${3:3})', '读取镜像字典，正常超时返回 None'],
  ['wait', 'wait("${1:host}", "${2:path}", ${3:30})', '等待匹配的请求镜像'],
  ['latest', 'latest()', '读取最新镜像，不消费'],
  ['clear', 'clear()', '清空旧镜像'],
  ['stats', 'stats()', '查看镜像统计'],
  ['await_ready', 'await_ready(${1:15})', '等待目标 APP 确认当前 HOOK 规则'],
];
const APP_MEMBERS = [
  ['open_url', 'open_url("${1:com.example.app}", "${2:scheme://path}", timeout=${3:15})', '指定应用打开链接，仍需确认业务页面'],
  ['open', 'open("${1:com.example.app}", timeout=${2:15})', '打开应用；返回请求接受、前台和 HOOK 确认状态'],
  ['stop', 'stop("${1:com.example.app}", timeout=${2:10})', 'ROOT 强停应用并检查系统强停标志，不清除数据'],
  ['restart', 'restart("${1:com.example.app}", timeout=${2:20})', 'ROOT 强停后打开应用；使用同一个总超时'],
  ['is_installed', 'is_installed("${1:com.example.app}")', '当前 Android 用户是否安装此应用'],
  ['foreground_package', 'foreground_package()', '无障碍活动窗口包名，无法确认时为空'],
  ['wait_foreground', 'wait_foreground("${1:com.example.app}", timeout=${2:15})', '等待指定应用出现在无障碍活动窗口；超时返回 False'],
  ['info', 'info("${1:com.example.app}")', '查询应用信息字典，未安装时 installed=False'],
];
const VISION_MEMBERS = [
  ['find_image', 'find_image("${1:images/button.png}", threshold=${2:0.9})', '当前屏幕模板匹配，返回位置/分数或 None；相同像素尺寸'],
  ['click_image', 'click_image("${1:images/button.png}", threshold=${2:0.9}, jitter_px=${3:3})', '找到模板后在匹配区域内真实点击'],
  ['ocr', 'ocr()', '本地中文/拉丁文字识别，返回文字和位置'],
  ['find_text', 'find_text("${1:文本}", contains=${2:False})', 'OCR 查文字，返回位置或 None'],
  ['click_text', 'click_text("${1:文本}", contains=${2:False}, jitter_px=${3:3})', 'OCR 找文字后在文字范围内真实点击'],
];
const TASK_API_MEMBERS = [
  ['list', 'list(biz_code="${1:}", level=${2:None}, status="${3:}", cursor=${4:0}, limit=${5:100})', '读取一页授权任务，空业务编码使用当前业务'],
  ['iter', 'iter(biz_code="${1:}", level=${2:None})', '逐页迭代所有匹配任务，自动检查游标前进'],
  ['create_detail', 'create_detail("${1:详情 ID}", params={${2:}}, source_word="${3:}")', '请求二级详情任务，已采集资源可复用原层级任务；跟任务须指定 parent_id'],
  ['upload', 'upload(${1:data}, record_key="${2:稳定记录 ID}", resource_id="${3:资源 ID}", source_word="${4:}", source_url="${5:}")', '上传 JSON；URL 队列按 source_url 或完整拦截事件 request.url 命名'],
  ['upload_capture', 'upload_capture(${1:capture}, record_key="${2:稳定记录 ID}", resource_id="${3:资源 ID}", source_word="${4:}", source_url="${5:}")', '上传同条 HOOK 事件的 JSON 响应体；自动使用 request.url，source_url 仅允许同端点覆盖'],
];
const INIT_MEMBERS = [
  ['getBizCode', 'getBizCode()', '当前初始化脚本的业务编码'],
  ['log', 'log("${1:消息}")', '写入执行器启动日志（初始化阶段没有任务日志）'],
];
const SNIPPETS = [
  ['包初始化', 'HOOK = None\n\ndef initialize(ctx):\n    ctx.log("${1:初始化完成}")', 'init.py：每个执行器进程、包版本初始化一次'],
  ['任务入口', 'from base_task import BaseTask\n\nclass ${1:AppTask}(BaseTask):\n    def run(self):\n        ${2:pass}\n\nTaskClass = ${1:AppTask}', '带 TaskClass 的 app.py 入口'],
  ['页面类', 'class ${1:PageName}:\n    def __init__(self, task):\n        self.task = task\n\n    def collect(self):\n        ${2:pass}', '独立页面文件的类模板'],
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

function enclosingClass(model, lineNumber) {
  let current = null;
  for (let number = 1; number <= lineNumber; number++) {
    const line = model.getLineContent(number);
    if (number < lineNumber && (!line.trim() || /^\s*#/.test(line))) continue;
    const indent = /^\s*/.exec(line)[0].length;
    if (current && number > current.line && indent <= current.indent) current = null;
    const declaration = line.match(/^\s*class\s+([A-Za-z_]\w*)(?:\(([^)]*)\))?\s*:/);
    if (declaration) current = { line: number, indent, bases: declaration[2] || '' };
  }
  return current;
}

function classMembers(model, current) {
  if (!current) return [];
  const members = new Map();
  let nestedClassIndent = null;
  for (let number = current.line + 1; number <= model.getLineCount(); number++) {
    const line = model.getLineContent(number);
    if (!line.trim() || /^\s*#/.test(line)) continue;
    const indent = /^\s*/.exec(line)[0].length;
    if (indent <= current.indent) break;
    if (nestedClassIndent !== null) {
      if (indent > nestedClassIndent) continue;
      nestedClassIndent = null;
    }
    if (/^\s*class\s+/.test(line)) { nestedClassIndent = indent; continue; }
    const method = line.match(/^\s*(?:async\s+)?def\s+([A-Za-z_]\w*)\s*\(/);
    if (method) members.set(method[1], '当前类方法');
    const field = line.match(/\bself\.([A-Za-z_]\w*)\s*(?::[^=]+)?\s*=(?!=)/);
    if (field) members.set(field[1], '当前类字段');
  }
  return [...members].map(([name, detail]) => ({ name, detail }));
}

function inInstanceMethod(model, current, lineNumber) {
  if (!current) return false;
  let method = null;
  for (let number = current.line + 1; number <= lineNumber; number++) {
    const line = model.getLineContent(number);
    if (number < lineNumber && (!line.trim() || /^\s*#/.test(line))) continue;
    const indent = /^\s*/.exec(line)[0].length;
    if (indent <= current.indent) return false;
    if (method && number > method.line && indent <= method.indent) method = null;
    const declaration = line.match(/^\s*(?:async\s+)?def\s+[A-Za-z_]\w*\s*\(([^)]*)/);
    if (declaration) method = { line: number, indent,
      instance: /^\s*self\b/.test(declaration[1]) };
  }
  return !!method?.instance && lineNumber > method.line;
}

export default function ScriptCodeEditor({ path, value, files, onChange, onSave, readOnly = false }) {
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
        if (model.uri.path.endsWith('/init.py') && /\bctx\.\w*$/.test(before)) {
          return { suggestions: INIT_MEMBERS.map(([label, insertText, detail]) => ({
            label, kind: monaco.languages.CompletionItemKind.Method, insertText, detail, range,
            insertTextRules: monaco.languages.CompletionItemInsertTextRule.InsertAsSnippet,
          })) };
        }
        const memberMatch = before.match(/\b(self\.task|self|task)\.(ui\.|hook\.|app\.|vision\.|tasks\.)?\w*$/);
        if (memberMatch) {
          const current = enclosingClass(model, position.lineNumber);
          const taskReceiver = memberMatch[1] !== 'self' || /\bBaseTask\b/.test(current?.bases || '');
          if (taskReceiver) {
            const members = memberMatch[2] === 'ui.' ? UI_MEMBERS
              : memberMatch[2] === 'hook.' ? HOOK_MEMBERS
              : memberMatch[2] === 'app.' ? APP_MEMBERS
              : memberMatch[2] === 'vision.' ? VISION_MEMBERS
              : memberMatch[2] === 'tasks.' ? TASK_API_MEMBERS : TASK_MEMBERS;
            return { suggestions: members.map(([label, insertText, detail]) => ({
              label, kind: monaco.languages.CompletionItemKind.Method, insertText, detail, range,
              insertTextRules: monaco.languages.CompletionItemInsertTextRule.InsertAsSnippet,
            })) };
          }
          return { suggestions: memberMatch[2] ? [] : classMembers(model, current).map(({ name, detail }) => ({
            label: name, kind: detail === '当前类方法' ? monaco.languages.CompletionItemKind.Method
              : monaco.languages.CompletionItemKind.Field,
            insertText: name, detail, range,
          })) };
        }
        const symbols = projectSymbols(filesRef.current).map(({ name, type, path }) => ({
          label: name, kind: type === 'class' ? monaco.languages.CompletionItemKind.Class
            : monaco.languages.CompletionItemKind.Function,
          insertText: name, detail: path, range,
        }));
        const current = enclosingClass(model, position.lineNumber);
        const snippets = !current && /^\S*$/.test(before) ? [...SNIPPETS] : [];
        if (inInstanceMethod(model, current, position.lineNumber)) {
          if (/\bBaseTask\b/.test(current.bases)) {
            snippets.push(['日志', 'self.log("${1:消息}")', '写入云端任务日志']);
          } else if (classMembers(model, current).some(({ name }) => name === 'task')) {
            snippets.push(['日志', 'self.task.log("${1:消息}")', '通过页面持有的任务写入日志']);
          }
        }
        return { suggestions: [...symbols, ...snippets.map(([label, insertText, detail]) => ({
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
        readOnly,
        minimap: { enabled: false }, scrollBeyondLastLine: false, wordWrap: 'on', lineNumbers: 'on',
        quickSuggestions: true, wordBasedSuggestions: 'matchingDocuments',
        suggestOnTriggerCharacters: true, acceptSuggestionOnEnter: 'on',
        bracketPairColorization: { enabled: true }, stickyScroll: { enabled: false },
      }} /></Box>
  </Box>;
}
