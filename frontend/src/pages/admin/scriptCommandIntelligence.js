import { COMMANDS, commandsFor } from './scriptCommands.js';

// Preserve offsets and newlines while hiding strings/comments from SDK detection.
export function maskPython(source) {
  let result = '', quote = '', comment = false;
  for (let i = 0; i < source.length; i++) {
    const ch = source[i];
    if (comment) {
      result += ch === '\n' ? '\n' : ' ';
      if (ch === '\n') comment = false;
    } else if (quote) {
      if (ch === '\\') {
        result += ' ';
        if (i + 1 < source.length) result += source[++i] === '\n' ? '\n' : ' ';
      } else if (source.startsWith(quote, i)) {
        result += ' '.repeat(quote.length); i += quote.length - 1; quote = '';
      } else result += ch === '\n' ? '\n' : ' ';
    } else if (ch === '#') {
      comment = true; result += ' ';
    } else if (ch === '"' || ch === "'") {
      quote = source.startsWith(ch.repeat(3), i) ? ch.repeat(3) : ch;
      result += ' '.repeat(quote.length); i += quote.length - 1;
    } else result += ch;
  }
  return result;
}

function receiverGroup(receiver, context) {
  if (receiver === 'ctx') return context.init ? 'init' : null;
  if (receiver === 'self') return context.isTaskSelf ? 'task' : null;
  if (receiver === 'self.task' || receiver === 'task') return 'task';
  const match = receiver.match(/^(self\.task|self|task)\.(ui|hook|app|vision|tasks)$/);
  if (!match || (match[1] === 'self' && !context.isTaskSelf)) return null;
  return match[2];
}

const memberPattern = /\b((?:self\.task|self|task|ctx)(?:\.(?:ui|hook|app|vision|tasks))?)\.(\w*)$/;
export function sdkMembers(source, context) {
  const match = maskPython(source).match(memberPattern);
  const group = match && receiverGroup(match[1], context);
  return group ? commandsFor(group) : null;
}

export function sdkCommand(source, context) {
  const match = maskPython(source).match(memberPattern);
  const group = match && receiverGroup(match[1], context);
  return group ? COMMANDS.find((command) => command.group === group && command.name === match[2]) : null;
}

export function sdkSignature(source, context) {
  const masked = maskPython(source);
  const stack = [];
  for (let i = 0; i < masked.length; i++) {
    if ('([{'.includes(masked[i])) stack.push(i);
    else if (')]}'.includes(masked[i])) stack.pop();
  }
  const start = stack.findLast((offset) => masked[offset] === '(');
  if (start === undefined) return null;
  const command = sdkCommand(source.slice(0, start).trimEnd(), context);
  if (!command || command.kind !== 'method') return null;
  let depth = 0, positional = 0, segmentStart = start + 1;
  const segments = [];
  for (let i = start + 1; i < masked.length; i++) {
    const ch = masked[i];
    if ('([{'.includes(ch)) depth++;
    else if (')]}'.includes(ch)) depth--;
    else if (ch === ',' && depth === 0) { segments.push(masked.slice(segmentStart, i)); segmentStart = i + 1; }
  }
  for (const segment of segments) if (!/^\s*\w+\s*=(?!=)/.test(segment)) positional++;
  const keyword = masked.slice(segmentStart).match(/^\s*(\w+)\s*=(?!=)/)?.[1];
  const named = keyword ? command.parameters.findIndex((parameter) => parameter.name === keyword) : -1;
  return { command, activeParameter: Math.min(named < 0 ? positional : named, Math.max(0, command.parameters.length - 1)) };
}
