/** Keep existing JSON text verbatim: parsing and re-serializing can round long IDs. */
export const paramsToText = (value) => {
  if (value && typeof value === 'object') return JSON.stringify(value, null, 2);
  return String(value || '');
};

const coerce = (value) => {
  if (value.startsWith('"')) return JSON.parse(value);
  if (value === 'null') return null;
  if (value === 'true' || value === 'false') return value === 'true';
  if (/^-?(0|[1-9]\d*)(\.\d+)?$/.test(value)) {
    const number = Number(value);
    if (Number.isFinite(number) && (!Number.isInteger(number) || Number.isSafeInteger(number))) return number;
    return value;
  }
  if (value.startsWith('{') || value.startsWith('[')) return JSON.parse(value);
  return value;
};

export const textToParams = (text) => {
  const value = text.trim();
  if (!value) return '';
  try {
    if (value.startsWith('{')) {
      const parsed = JSON.parse(value);
      return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? value : null;
    }
    const result = Object.create(null);
    for (const line of value.split('\n')) {
      if (!line.trim()) continue;
      const split = line.indexOf('=');
      const key = line.slice(0, split).trim();
      if (split <= 0 || !key || Object.hasOwn(result, key)) return null;
      result[key] = coerce(line.slice(split + 1).trim());
    }
    return JSON.stringify(result);
  } catch { return null; }
};

// Keep untouched top-level values as source JSON. A nested task ID may exceed JS integer precision.
function rawEntries(source) {
  const text = (source || '{}').trim();
  const object = JSON.parse(text);
  if (!object || typeof object !== 'object' || Array.isArray(object)) throw new Error('参数须为 JSON 对象');
  const body = text.slice(1, -1);
  const entries = new Map();
  if (!body.trim()) return entries;
  const addMember = (member) => {
    const [, key, raw] = /^\s*("(?:\\.|[^"\\])*")\s*:\s*([\s\S]+)$/.exec(member);
    entries.set(JSON.parse(key), raw.trim());
  };
  let depth = 0, start = 0;
  for (const token of body.matchAll(/"(?:\\.|[^"\\])*"|[{}\[\],]/g)) {
    if (token[0] === ',' && depth === 0) {
      addMember(body.slice(start, token.index));
      start = token.index + 1;
    } else if (token[0] === '{' || token[0] === '[') depth++;
    else if (token[0] === '}' || token[0] === ']') depth--;
  }
  addMember(body.slice(start));
  return entries;
}

export function taskParamFields(schema, level) {
  if (Array.isArray(schema?.levels?.[level])) return schema.levels[level];
  if (schema?.common?.length || Object.keys(schema?.levels ?? {}).length) return schema.common ?? [];
  return null;
}

export function openTaskParams(biz, level, original) {
  const editing = original !== undefined;
  const text = paramsToText(original);
  const fields = taskParamFields(biz?.paramSchema, level);
  const legacy = { fields: null, text, originalText: editing ? text : undefined };
  if (!fields) return legacy;
  let defaults = new Map();
  try { defaults = rawEntries(biz.defaultParams); }
  catch { if (!editing) return legacy; }
  let entries;
  try { entries = editing ? rawEntries(text) : new Map(defaults); }
  catch { return legacy; } // Historical free-form data remains editable in its original representation.
  if (!editing) {
    const active = new Set(fields.map((field) => field.key));
    const schema = biz.paramSchema;
    for (const group of [schema.common || [], ...Object.values(schema.levels || {})]) {
      for (const field of group) if (!active.has(field.key)) entries.delete(field.key);
    }
    for (const field of fields) if (Object.hasOwn(field, 'defaultValue')) entries.delete(field.key);
  }
  // Let the server use its original schema number when the user leaves a default unchanged.
  const implicitDefaults = new Set();
  const numberDefaults = new Set(fields.filter((field) => field.type === 'number'
    && (Object.hasOwn(field, 'defaultValue') || defaults.has(field.key))).map((field) => field.key));
  const values = Object.fromEntries(fields.map((field) => {
    const { key, defaultValue } = field;
    if (!entries.has(key) && Object.hasOwn(field, 'defaultValue')) {
      implicitDefaults.add(key);
      const unsafeNumber = typeof defaultValue === 'number' && Math.abs(defaultValue) > Number.MAX_SAFE_INTEGER;
      return [key, unsafeNumber ? '' : String(defaultValue)];
    }
    const raw = entries.get(key);
    return [key, raw?.startsWith('"') ? JSON.parse(raw) : raw ?? ''];
  }));
  return { fields, entries, implicitDefaults, numberDefaults, editing, values, changes: {} };
}

export function taskParamsPayload(editor) {
  if (!editor.fields) {
    if (editor.originalText !== undefined && editor.text === editor.originalText) return {};
    const params = textToParams(editor.text);
    if (params === null) throw new Error('请输入 JSON 对象，或每行填写一个「参数名=值」');
    return editor.originalText !== undefined && !params ? { resetParams: 1 } : { params };
  }
  const changed = (key) => Object.hasOwn(editor.changes, key) && editor.changes[key] !== editor.values[key];
  if (editor.editing && !editor.fields.some(({ key }) => changed(key))) return {};
  const entries = new Map(editor.entries);
  for (const { key, label, type, required } of editor.fields) {
    const touched = Object.hasOwn(editor.changes, key);
    const value = touched ? editor.changes[key] : editor.values[key];
    if (touched && type === 'text' && !required && !value.trim()) {
      entries.set(key, JSON.stringify(value));
      continue;
    }
    if (editor.implicitDefaults.has(key) && (!touched || !value.trim())) continue;
    if (required && !value.trim()) throw new Error(`请填写「${label}」`);
    if (editor.editing && !changed(key)) continue;
    if (!touched && entries.has(key) && typeof JSON.parse(entries.get(key)) !== (type === 'number' ? 'number' : 'string')) {
      throw new Error(`「${label}」的默认值类型不匹配，请重新填写`);
    }
    if (!value.trim()) { entries.delete(key); continue; }
    if (type === 'number') {
      const number = value.trim();
      if (!/^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/.test(number) || !Number.isFinite(Number(number))) {
        throw new Error(`「${label}」须填写有效数字`);
      }
      entries.set(key, number);
    } else {
      entries.set(key, JSON.stringify(value));
    }
  }
  return { params: '{' + Array.from(entries, ([key, raw]) => JSON.stringify(key) + ':' + raw).join(',') + '}' };
}
