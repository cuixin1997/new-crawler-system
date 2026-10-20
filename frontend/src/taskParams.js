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
