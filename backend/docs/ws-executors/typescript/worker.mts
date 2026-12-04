import process from "node:process";

type Fields = Record<string, unknown>;
type Run = {
  taskId: number;
  runCount: number;
  bizCode: string;
  params: Fields;
};

function isObject(value: unknown): value is Fields {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function positiveInteger(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value > 0;
}

function readRun(frame: Fields): Run {
  const { taskId, runCount, bizCode, params } = frame;
  if (!positiveInteger(taskId) || !positiveInteger(runCount)
      || typeof bizCode !== "string" || !isObject(params)) {
    throw new Error("run 消息缺少有效的任务标识或参数");
  }
  return { taskId, runCount, bizCode, params };
}

// 在这里接入已有业务。本示例只处理一个短任务。
function collect(task: Run): string {
  if (task.bizCode !== "ws_demo") throw new Error("不支持该业务编码");
  const keyword = task.params.keyword;
  if (typeof keyword !== "string" || !keyword.trim()) throw new Error("缺少有效关键词");
  return "已读取关键词「" + keyword.trim().slice(0, 200) + "」";
}

async function login(api: string): Promise<string> {
  const username = process.env.CRAWLER_USER;
  const password = process.env.CRAWLER_PASSWORD;
  if (!username || !password) throw new Error("请设置 CRAWLER_USER 和 CRAWLER_PASSWORD");
  const endpoint = new URL(api);
  endpoint.searchParams.set("s", "Auth.Login");
  const response = await fetch(endpoint, {
    method: "POST", body: new URLSearchParams({ username, password }),
    signal: AbortSignal.timeout(15000), redirect: "error"
  });
  if (!response.ok) throw new Error("登录 HTTP 状态 " + response.status);
  const result: unknown = await response.json();
  if (!isObject(result) || result.ret !== 200) {
    throw new Error(isObject(result) ? String(result.msg || "平台拒绝登录") : "登录响应无效");
  }
  if (!isObject(result.data) || typeof result.data.token !== "string" || !result.data.token) {
    throw new Error("登录响应缺少 token");
  }
  return result.data.token;
}

async function main(): Promise<void> {
  const api = process.env.CRAWLER_API || "http://127.0.0.1:8080";
  const url = process.env.CRAWLER_WS || "ws://127.0.0.1:8081/";
  const name = process.env.CRAWLER_DEVICE || "typescript-ws-01";
  const token = await login(api);
  const socket = new WebSocket(url);
  let registered = false;

  socket.addEventListener("open", () => {
    socket.send(JSON.stringify({ action: "hello", token, name, types: ["ws_demo"] }));
  });

  socket.addEventListener("message", (event) => {
    try {
      if (typeof event.data !== "string") throw new Error("需要文本消息");
      const frame: unknown = JSON.parse(event.data);
      if (!isObject(frame)) throw new Error("需要 JSON 对象");
      if (frame.action === "bye") {
        process.exitCode = 1;
        console.error("平台结束连接", frame.reason);
        socket.close();
        return;
      }
      if (frame.action === "welcome") {
        registered = true;
        console.log("已登记", frame.name, "设备编号", frame.deviceId);
        return;
      }
      if (!registered || frame.action !== "run") throw new Error("未预期的派单通道消息");
      const task = readRun(frame);
      const round = { taskId: task.taskId, runCount: task.runCount };
      socket.send(JSON.stringify({ action: "log", ...round, lines: ["开始处理 " + task.bizCode] }));
      let status: "success" | "fail" = "success";
      let message: string;
      try {
        message = collect(task);
      } catch (error) {
        status = "fail";
        message = error instanceof Error ? error.message : "处理失败";
      }
      socket.send(JSON.stringify({ action: "status", ...round, status, message }));
      console.log("已发送回报", task.taskId, task.runCount, status);
    } catch (error) {
      process.exitCode = 1;
      console.error(error instanceof Error ? error.message : "处理消息失败");
      socket.close(1000, "protocol error");
    }
  });

  socket.addEventListener("error", () => {
    process.exitCode = 1;
    console.error("WebSocket 连接出错，请核对地址与网络");
  });
  socket.addEventListener("close", event => {
    if (event.code !== 1000) process.exitCode = 1;
    console.log("连接已关闭", event.code, event.reason);
  });
}

main().catch(error => {
  console.error(error instanceof Error ? error.message : "启动失败");
  process.exitCode = 1;
});
