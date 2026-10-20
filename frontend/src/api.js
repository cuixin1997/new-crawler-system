// 统一请求封装：调后端 ?s=类名.方法名 接口，处理 {ret,data,msg} 与登录态
const BASE = import.meta.env.DEV ? 'http://localhost:8080' : '';

const TOKEN_KEY = 'crawler_fe_token';
const USER_KEY = 'crawler_fe_user';

export function getToken() {
  return localStorage.getItem(TOKEN_KEY) || '';
}
export function setLogin(token, user) {
  localStorage.setItem(TOKEN_KEY, token);
  localStorage.setItem(USER_KEY, JSON.stringify(user || {}));
}
export function getLoginUser() {
  try {
    return JSON.parse(localStorage.getItem(USER_KEY) || '{}');
  } catch {
    return {};
  }
}
export function clearLogin() {
  localStorage.removeItem(TOKEN_KEY);
  localStorage.removeItem(USER_KEY);
}

/**
 * 调用接口：resolve({ret, data, msg})。
 * ret!=200 默认 reject(Error(msg))，错误对象带 ret 属性可供调用方区分 401/403；
 * 401 时清除登录态。传 opts.silent=true 时不弹 401 跳转（登录页自身使用）。
 * 传 opts.post=true 时参数走 POST 表单体（脚本包内容等大参数，避免塞进 URL）。
 * token 走请求头（不进 URL，避免留在访问日志/浏览器历史里）。
 */
export function api(service, params = {}, opts = {}) {
  const qs = new URLSearchParams({ s: service });
  const headers = {};
  const token = opts.token ?? getToken();
  if (token) headers.token = token;
  let init = { headers };
  const hasSecret = Object.keys(params).some((key) => /password|secret|webhook/i.test(key));
  if (opts.post || hasSecret) {
    headers['Content-Type'] = 'application/x-www-form-urlencoded';
    init = { ...init, method: 'POST', body: new URLSearchParams(params) };
  } else {
    for (const [k, v] of Object.entries(params)) qs.set(k, v);
  }
  return fetch(`${BASE}/?${qs.toString()}`, init)
    .catch(() => {
      // 网络层失败（后端没启动/断网）：包装成可读的业务错误，页面提示不露出英文 TypeError
      throw Object.assign(new Error('无法连接服务器，请确认后端已启动（backend/run.bat）'), { ret: 0 });
    })
    .then((r) => r.text().then((text) => ({ r, text })))
    .then(({ r, text }) => {
      let j;
      try {
        j = JSON.parse(text);
      } catch {
        throw Object.assign(new Error(`服务返回异常（HTTP ${r.status}），请稍后重试`), { ret: r.status });
      }
      if (j.ret === 200) return j.data;
      if (j.ret === 401 && !opts.silent && getToken() === token) {
        clearLogin();
        // 留一次性提示：被踢/过期弹回登录页时让用户知道原因
        try {
          sessionStorage.setItem('login_hint', '登录已过期或账号在其他处登录，请重新登录');
        } catch { /* 隐私模式等场景忽略 */ }
        location.hash = '#/login';
      }
      throw Object.assign(new Error(j.msg || `ret=${j.ret}`), { ret: j.ret });
    });
}

/** 拉取接口清单（/apis 公开端点，含每个接口的生效权限 access 字段） */
export function fetchApis() {
  return fetch(`${BASE}/apis`)
    .then((r) => r.json())
    .then((j) => {
      if (j.ret !== 200) throw Object.assign(new Error(j.msg || `ret=${j.ret}`), { ret: j.ret });
      if (!Array.isArray(j.data)) throw new Error('接口清单格式错误');
      return j.data;
    });
}
