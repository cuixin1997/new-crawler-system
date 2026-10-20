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
import { commandMarkdown } from './scriptCommands.js';
import { sdkMembers, sdkCommand, sdkSignature } from './scriptCommandIntelligence.js';

// Bundle Monaco with the frontend. The management page also works without a CDN.
self.MonacoEnvironment = {
  getWorker(_moduleId, label) {
    return label === 'json' ? new jsonWorker() : new editorWorker();
  },
};
loader.config({ monaco });

const SNIPPETS = [
  ['包初始化', 'HOOK = None\n\ndef initialize(ctx):\n    ctx.log("${1:初始化完成}")', 'init.py：每个执行器进程、包版本初始化一次'],
  ['任务入口', 'from base_task import BaseTask\n\nclass ${1:AppTask}(BaseTask):\n    def run(self):\n        ${2:pass}\n\nTaskClass = ${1:AppTask}', '带 TaskClass 的 app.py 入口'],
  ['页面类', 'class ${1:PageName}:\n    def __init__(self, task):\n        self.task = task\n\n    def collect(self):\n        ${2:pass}', '独立页面文件的类模板'],
];

function sdkContext(model, position) {
  const current = enclosingClass(model, position.lineNumber);
  return { isTaskSelf: /\bBaseTask\b/.test(current?.bases || ''), init: model.uri.path.endsWith('/init.py') };
}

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
        const context = sdkContext(model, position);
        const members = sdkMembers(model.getValueInRange({ startLineNumber: 1, startColumn: 1,
          endLineNumber: position.lineNumber, endColumn: position.column }), context);
        if (members) {
          const known = new Set(members.map((command) => command.name));
          const ownMembers = /\bself\.\w*$/.test(before)
            ? classMembers(model, enclosingClass(model, position.lineNumber)).filter(({ name }) => !known.has(name)) : [];
          return { suggestions: [...members.map((command) => ({
            label: command.name,
            kind: command.kind === 'property' ? monaco.languages.CompletionItemKind.Property : monaco.languages.CompletionItemKind.Method,
            insertText: command.snippet, detail: command.signature,
            documentation: { value: commandMarkdown(command) }, range,
            insertTextRules: monaco.languages.CompletionItemInsertTextRule.InsertAsSnippet,
          })), ...ownMembers.map(({ name, detail }) => ({ label: name, detail, insertText: name, range,
            kind: detail === '当前类方法' ? monaco.languages.CompletionItemKind.Method : monaco.languages.CompletionItemKind.Field,
          }))] };
        }
        if (/\bself\.\w*$/.test(before)) {
          return { suggestions: classMembers(model, enclosingClass(model, position.lineNumber)).map(({ name, detail }) => ({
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
    const signatureProvider = monaco.languages.registerSignatureHelpProvider('python', {
      signatureHelpTriggerCharacters: ['(', ','], signatureHelpRetriggerCharacters: ['=', ')'],
      provideSignatureHelp(model, position) {
        const source = model.getValueInRange({ startLineNumber: 1, startColumn: 1,
          endLineNumber: position.lineNumber, endColumn: position.column });
        const result = sdkSignature(source, sdkContext(model, position));
        if (!result) return null;
        const { command, activeParameter } = result;
        let offset = command.signature.indexOf('(') + 1;
        const parameters = command.parameters.map((parameter) => {
          const start = command.signature.indexOf(parameter.label, offset);
          offset = start + parameter.label.length;
          return { label: [start, offset], documentation: parameter.description };
        });
        return { value: { signatures: [{ label: command.signature,
          documentation: { value: commandMarkdown(command) }, parameters }],
        activeSignature: 0, activeParameter }, dispose() {} };
      },
    });
    const hoverProvider = monaco.languages.registerHoverProvider('python', {
      provideHover(model, position) {
        const word = model.getWordAtPosition(position);
        if (!word) return null;
        const source = model.getValueInRange({ startLineNumber: 1, startColumn: 1,
          endLineNumber: position.lineNumber, endColumn: word.endColumn });
        const command = sdkCommand(source, sdkContext(model, position));
        return command ? { contents: [{ value: commandMarkdown(command) }], range: {
          startLineNumber: position.lineNumber, endLineNumber: position.lineNumber,
          startColumn: word.startColumn, endColumn: word.endColumn,
        } } : null;
      },
    });
    return () => { provider.dispose(); signatureProvider.dispose(); hoverProvider.dispose(); };
  }, []);

  const onMount = (editor, instance) => {
    editor.addCommand(instance.KeyMod.CtrlCmd | instance.KeyCode.KeyS, () => saveRef.current());
  };

  return <Box sx={{ minWidth: 0, minHeight: 0, flex: 1, borderColor: 'divider',
    overflow: 'hidden', display: 'flex', flexDirection: 'column' }}>
    <Box sx={{ px: 1.5, py: 0.6, bgcolor: 'action.hover', borderBottom: 1, borderColor: 'divider' }}>
      <Typography variant="caption" sx={{ fontFamily: 'monospace' }}>{path} · Ctrl+Space 补全 · Ctrl+Shift+Space 参数 · Ctrl+F 搜索 · Ctrl+S 保存草稿</Typography>
    </Box>
    <Box sx={{ flex: 1, minHeight: 0 }}><Editor key={path} height="100%"
      path={`file:///script-project/${path}`} language={languageFor(path)}
      theme={theme.palette.mode === 'dark' ? 'vs-dark' : 'vs'} value={value} onChange={(next) => onChange(next ?? '')}
      onMount={onMount} options={{ automaticLayout: true, fontSize: 14, tabSize: 4, insertSpaces: true,
        readOnly,
        minimap: { enabled: false }, scrollBeyondLastLine: false, wordWrap: 'on', lineNumbers: 'on',
        quickSuggestions: true, wordBasedSuggestions: 'matchingDocuments',
        suggestOnTriggerCharacters: true, acceptSuggestionOnEnter: 'on', parameterHints: { enabled: true },
        bracketPairColorization: { enabled: true }, stickyScroll: { enabled: false },
      }} /></Box>
  </Box>;
}
