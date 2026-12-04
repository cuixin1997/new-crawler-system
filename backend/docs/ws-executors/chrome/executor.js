const form = document.querySelector("#settings");
const connectButton = document.querySelector("#connect");
const stopButton = document.querySelector("#stop");
const state = document.querySelector("#state");
const runs = document.querySelector("#runs");
let connection;

function runTask(task) {
  if (task.bizCode !== "ws_demo") throw new Error("缺少该业务的处理函数");
  const keyword = task.params?.keyword;
  if (typeof keyword !== "string" || !keyword.trim()) {
    throw new Error("keyword 必须是非空字符串");
  }
  return `已读取关键词「${keyword.trim()}」`;
}

function listen(socket, token, device) {
  let reason = "";
  const send = (message) => socket.send(JSON.stringify(message));
  socket.onopen = () => send({action: "hello", token, name: device, types: ["ws_demo"]});
  socket.onmessage = ({data}) => {
    try {
      const task = JSON.parse(data);
      if (task.action === "welcome") {
        state.textContent = `设备 ${task.name} 已上线，等待派单`;
      } else if (task.action === "bye") {
        reason = "服务端拒绝连接：" + task.reason;
        socket.close();
      } else if (task.action === "run") {
        const run = {taskId: task.taskId, runCount: task.runCount};
        let status = "success";
        let message;
        try {
          message = runTask(task);
        } catch (error) {
          status = "fail";
          message = error.message || "业务处理失败";
        }
        message = message.slice(0, 500);
        send({action: "log", ...run, lines: [message]});
        send({action: "status", ...run, status, message});
        const summary = `任务 ${run.taskId} 第 ${run.runCount} 轮已发送 ${status}：${message}`;
        runs.textContent = [summary, ...runs.textContent.split("\n")].slice(0, 20).join("\n");
      }
    } catch (error) {
      reason = "处理任务消息失败：" + error.message;
      socket.close();
    }
  };
  socket.onerror = () => { reason ||= "WebSocket 连接错误，请核对地址和端口"; };
  socket.onclose = (event) => {
    state.textContent = reason || `连接已关闭（${event.code}） ${event.reason}`;
    connection = undefined;
    connectButton.disabled = false;
    stopButton.disabled = true;
  };
}

form.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (connectButton.disabled) return;
  connectButton.disabled = true;
  state.textContent = "正在连接…";
  const {CRAWLER_API, CRAWLER_WS, CRAWLER_USER, CRAWLER_PASSWORD, CRAWLER_DEVICE} =
    Object.fromEntries(new FormData(form));
  form.elements.CRAWLER_PASSWORD.value = "";
  try {
    const api = new URL(CRAWLER_API);
    const ws = new URL(CRAWLER_WS);
    if (!["http:", "https:"].includes(api.protocol) || !["ws:", "wss:"].includes(ws.protocol)) {
      throw new Error("请填写 HTTP(S) 与 WS(S) 地址");
    }
    if (api.username || api.password || api.search || api.hash || ws.username || ws.password || ws.search || ws.hash) {
      throw new Error("地址不能包含凭据、查询参数或片段");
    }
    const allowed = await chrome.permissions.request({origins: [api.protocol + "//" + api.hostname + "/*"]});
    if (!allowed) throw new Error("请授予平台地址的访问权限");
    const response = await fetch(api.href.replace(/\/+$/, "") + "/?s=Auth.Login", {
      method: "POST", body: new URLSearchParams({username: CRAWLER_USER, password: CRAWLER_PASSWORD}),
      signal: AbortSignal.timeout(15000), redirect: "error",
    });
    if (!response.ok) throw new Error("登录 HTTP " + response.status);
    const result = await response.json();
    if (result.ret !== 200) throw new Error(`登录失败（${result.ret}）：${result.msg}`);
    connection = new WebSocket(ws.href);
    listen(connection, result.data.token, CRAWLER_DEVICE);
    stopButton.disabled = false;
  } catch (error) {
    state.textContent = error.message;
    connectButton.disabled = false;
  }
});

stopButton.addEventListener("click", () => connection?.close(1000, "停止执行器"));
