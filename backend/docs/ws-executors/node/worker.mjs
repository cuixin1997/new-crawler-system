const api = process.env.CRAWLER_API || "http://127.0.0.1:8080";
const wsUrl = process.env.CRAWLER_WS || "ws://127.0.0.1:8081";
const device = process.env.CRAWLER_DEVICE || "ws-node-01";

async function login() {
  const username = process.env.CRAWLER_USER;
  const password = process.env.CRAWLER_PASSWORD;
  if (!username || !password) throw new Error("请设置 CRAWLER_USER 和 CRAWLER_PASSWORD");
  const response = await fetch(api.replace(/\/+$/, "") + "/?s=Auth.Login", {
    method: "POST", body: new URLSearchParams({username, password}),
    signal: AbortSignal.timeout(15000), redirect: "error",
  });
  if (!response.ok) throw new Error("登录 HTTP " + response.status);
  const result = await response.json();
  if (result.ret !== 200) throw new Error(`登录失败（${result.ret}）：${result.msg}`);
  return result.data.token;
}

function runTask(task) {
  if (task.bizCode !== "ws_demo") throw new Error("缺少该业务的处理函数");
  const keyword = task.params?.keyword;
  if (typeof keyword !== "string" || !keyword.trim()) {
    throw new Error("keyword 必须是非空字符串");
  }
  return `已读取关键词「${keyword.trim()}」`;
}

async function connect() {
  const token = await login();
  const socket = new WebSocket(wsUrl);
  const send = (message) => socket.send(JSON.stringify(message));
  socket.onopen = () => send({action: "hello", token, name: device, types: ["ws_demo"]});
  socket.onmessage = ({data}) => {
    try {
      const task = JSON.parse(data);
      if (task.action === "welcome") {
        console.log(`设备 ${task.name} 已上线，等待派单`);
      } else if (task.action === "bye") {
        console.error("服务端拒绝连接", task.reason);
        process.exitCode = 1;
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
        console.log(`任务 ${run.taskId} 第 ${run.runCount} 轮已发送 ${status}`);
      }
    } catch (error) {
      console.error("协议处理失败", error.message);
      process.exitCode = 1;
      socket.close();
    }
  };
  socket.onerror = () => {
    console.error("WebSocket 连接错误，请核对地址和端口。");
    process.exitCode = 1;
  };
  socket.onclose = ({code, reason}) => {
    console.log(`连接已关闭（${code}） ${reason}；重新运行可恢复接单。`);
    if (code !== 1000) process.exitCode = 1;
  };
  process.once("SIGINT", () => socket.close(1000, "停止执行器"));
}

connect().catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
