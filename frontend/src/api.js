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
 * ret!=200 默认 reject(Error(msg))；401 时清除登录态。
 * 传 opts.silent=true 时不弹 401 跳转（登录页自身使用）。
 */
export function api(service, params = {}, opts = {}) {
  const qs = new URLSearchParams({ s: service, ...params });
  const token = opts.token ?? getToken();
  if (token) qs.set('token', token);
  return fetch(`${BASE}/?${qs.toString()}`)
    .then((r) => r.json())
    .then((j) => {
      if (j.ret === 200) return j.data;
      if (j.ret === 401 && !opts.silent) {
        clearLogin();
        location.hash = '#/login';
      }
      throw new Error(j.msg || `ret=${j.ret}`);
    });
}

/** 拉取接口清单（/apis 公开端点，含每个接口的生效权限 access 字段） */
export function fetchApis() {
  return fetch(`${BASE}/apis`)
    .then((r) => r.json())
    .then((j) => (j.ret === 200 ? j.data : []));
}
