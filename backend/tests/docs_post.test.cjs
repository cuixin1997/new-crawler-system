// Exercise the Java-compiled docs page without a server, account or database.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const html = fs.readFileSync(process.argv[2], 'utf8');
const script = html.split('<script>')[1]?.split('</script>')[0];
assert.ok(script, 'missing docs script');
new vm.Script(script);
const nodes = new Map();
function node(id) {
  if (!nodes.has(id)) nodes.set(id, { value: '', textContent: '', innerHTML: '', style: {},
    addEventListener() {}, querySelectorAll() { return []; } });
  return nodes.get(id);
}
const calls = [];
const context = vm.createContext({
  URLSearchParams,
  location: { origin: 'http://isolated.invalid', hostname: 'isolated.invalid' },
  localStorage: { getItem() { return null; }, setItem() {} },
  document: {
    getElementById: node,
    createElement() { return { textContent: '', get innerHTML() {
      return this.textContent.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
    } }; },
  },
  fetch(url, init) {
    calls.push({ url, init });
    return Promise.resolve({ ok: true, text: async () => '{"ret":200,"data":{}}' });
  },
});
// Suppress only initial manifest loading; execute the actual production functions.
vm.runInContext(script.replace(/init\(\);\s*$/, ''), context);
const method = { service: 'Auth.Login', title: 'login', params: [
  { name: 'username', type: 'string', def: 'fixture' },
  { name: 'password', type: 'string', def: 'dummy & secret' },
] };
context.APIS = [{ class: 'Auth', methods: [method] }];
context.select(method.service);
assert.match(node('main').innerHTML, /请求示例（POST 表单）/);
assert.doesNotMatch(node('main').innerHTML, /GET <a|copyUrl/);
let copied;
context.copyText = text => { copied = text; };
context.copyExample({});
assert.equal(copied, context.genCode(method, 'curl'));
assert.match(copied, /curl "http:\/\/isolated\.invalid\/\?s=Auth.Login" --data "/);
assert.match(copied, /password=dummy%20%26%20secret/);
for (const lang of ['curl', 'fetch', 'axios', 'python', 'md']) {
  const code = context.genCode(method, lang);
  assert.doesNotMatch(code, /\?s=Auth.Login&/, `${lang} puts form fields in URL`);
}
assert.match(context.genCode(method, 'md'), /--data "username=fixture&password=/);
node('p_username').value = 'fixture';
node('p_password').value = 'dummy+password&中文';
context.sendTest();
assert.equal(calls.length, 1);
assert.equal(calls[0].url, 'http://isolated.invalid/?s=Auth.Login');
assert.equal(calls[0].init.method, 'POST');
assert.equal(calls[0].init.body.get('password'), 'dummy+password&中文');
console.log('PASS: compiled DocsPage JavaScript, POST examples/copy/code generation/debugger');
