import framework.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 示例执行器（演示设备接入协议 + 三级任务链），纯 JDK 实现，依赖 framework.Json。
 *
 * 编译（在 backend 目录）：
 *   javac -encoding UTF-8 -cp out -d out examples\SampleWorker.java
 * 运行：
 *   java -cp out SampleWorker <用户名> <密码> [设备名] [ws地址] [api地址]
 *   默认：设备名 sample-device，ws://localhost:8081，http://localhost:8080
 *
 * 业务约定（与 README 的接入示例一致）：
 *   demo_list   —— 抓「列表」：GET params.url，打日志，然后自动 spawn 3 个 demo_detail 的 1级任务
 *   demo_detail —— 抓「详情」：GET params.url，打日志后成功结束
 *   params 可带 sleep=秒数 模拟慢任务（用于验证超时判失败）
 *
 * 注意：请给执行器用专用账号（平台同一账号重复登录会互踢）。
 */
public class SampleWorker {

    static final Pattern TITLE = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    static HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
    static WebSocket ws;
    static String apiUrl = "http://localhost:8080";
    static String deviceName = "sample-device";

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法：java -cp out SampleWorker <用户名> <密码> [设备名] [ws地址] [api地址]");
            return;
        }
        String user = args[0];
        String pass = args[1];
        if (args.length > 2 && !args[2].isEmpty()) deviceName = args[2];
        String wsUrl = args.length > 3 && !args[3].isEmpty() ? args[3] : "ws://localhost:8081";
        if (args.length > 4 && !args[4].isEmpty()) apiUrl = args[4];

        // 1. 登录拿 token（执行器与平台之间用普通接口鉴权）
        HttpResponse<String> loginResp = http.send(
                HttpRequest.newBuilder(URI.create(apiUrl + "/?s=Auth.Login"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("username=" + enc(user) + "&password=" + enc(pass)))
                        .build(), HttpResponse.BodyHandlers.ofString());
        Map<String, Object> resp = parseMap(loginResp.body());
        if (resp == null || toInt(resp.get("ret")) != 200) {
            System.out.println("[执行器] 登录失败：" + (resp == null ? "无响应" : resp.get("msg")));
            return;
        }
        String token = str(((Map<?, ?>) resp.get("data")).get("token"));
        System.out.println("[执行器] 已登录：" + user);

        // 2. 连 WebSocket 并在 onOpen 里发 hello 注册
        ws = http.newWebSocketBuilder().buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
            final StringBuilder buf = new StringBuilder();

            @Override
            public void onOpen(WebSocket webSocket) {
                // 关键：onOpen 比 main 的赋值语句先执行，这里必须先接上引用，否则首次 send 是 null
                ws = webSocket;
                System.out.println("[执行器] 已连接 " + wsUrl);
                Map<String, Object> hello = new LinkedHashMap<>();
                hello.put("action", "hello");
                hello.put("token", token);
                hello.put("name", deviceName);
                hello.put("types", List.of("demo_list", "demo_detail"));
                send(hello);
                webSocket.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                buf.append(data);
                if (last) {
                    String msg = buf.toString();
                    buf.setLength(0);
                    try {
                        handle(parseMap(msg));
                    } catch (Exception e) {
                        System.out.println("[执行器] 消息处理出错：" + e);
                    }
                }
                webSocket.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                System.out.println("[执行器] 连接关闭：" + statusCode + " " + (reason == null ? "" : reason));
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                System.out.println("[执行器] 连接错误：" + error);
            }
        }).join();

        // 3. 常驻：Ctrl+C 或杀进程即离线（服务端会自动判任务失败）
        while (true) {
            Thread.sleep(60_000);
        }
    }

    // ---------------- 服务端消息 ----------------

    static void handle(Map<String, Object> m) {
        switch (str(m.get("action"))) {
            case "welcome" -> System.out.println("[执行器] 注册成功：设备 #" + m.get("deviceId") + "（" + m.get("name") + "）");
            case "bye" -> System.out.println("[执行器] 被服务端断开：" + m.get("reason"));
            case "spawned" -> System.out.println("[执行器] 派生结果：子任务 #" + m.get("taskId")
                    + (str(m.get("message")).isEmpty() ? "" : "（" + m.get("message") + "）"));
            case "run" -> {
                long taskId = toLong(m.get("taskId"));
                int runCount = toInt(m.get("runCount"));
                String biz = str(m.get("bizCode"));
                String name = str(m.get("name"));
                Map<?, ?> params = m.get("params") instanceof Map<?, ?> p ? p : Map.of();
                Thread t = new Thread(() -> runTask(taskId, biz, name, params, runCount), "task-" + taskId);
                t.setDaemon(true);
                t.start();
            }
            default -> System.out.println("[执行器] 收到消息：" + m);
        }
    }

    /** 执行一次抓取：demo_list 抓完派生 3 个详情子任务，其余业务直接结束 */
    static void runTask(long taskId, String biz, String name, Map<?, ?> params, int runCount) {
        String tag = "任务#" + taskId;
        try {
            log(taskId, runCount, "开始执行：" + biz + "（" + name + "）");
            String url = str(params.get("url"));
            if (url.isEmpty()) url = "https://example.com/";
            long sleep = toLong(params.get("sleep"));
            if (sleep > 0) {
                log(taskId, runCount, "模拟耗时操作 " + sleep + " 秒…");
                Thread.sleep(sleep * 1000);
            }
            HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            String body = resp.body();
            log(taskId, runCount, "GET " + url + " → HTTP " + resp.statusCode() + "，" + body.length() + " 字节");
            Matcher mt = TITLE.matcher(body);
            if (mt.find()) log(taskId, runCount, "标题：" + mt.group(1).trim());
            if ("demo_list".equals(biz)) {
                String sep = url.contains("?") ? "&" : "?";
                for (int i = 1; i <= 3; i++) {
                    Map<String, Object> spawn = new LinkedHashMap<>();
                    spawn.put("action", "spawn");
                    spawn.put("parentTaskId", taskId);
                    spawn.put("runCount", runCount);
                    spawn.put("name", name + "-详情" + i);
                    spawn.put("bizCode", "demo_detail");
                    spawn.put("params", Map.of("url", url + sep + "item=" + i));
                    send(spawn);
                }
                log(taskId, runCount, "已申报 3 个 1级任务（demo_detail）");
            }
            status(taskId, runCount, "success", "HTTP " + resp.statusCode());
            System.out.println("[" + tag + "] 成功");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log(taskId, runCount, "执行出错：" + e);
            status(taskId, runCount, "fail", String.valueOf(e.getMessage()));
            System.out.println("[" + tag + "] 失败：" + e);
        }
    }

    // ---------------- 发送工具 ----------------

    static synchronized void send(Map<String, Object> msg) {
        ws.sendText(Json.write(msg), true);
    }

    static void log(long taskId, int runCount, String line) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", "log");
        m.put("taskId", taskId);
        m.put("runCount", runCount);
        m.put("lines", List.of(line));
        send(m);
    }

    static void status(long taskId, int runCount, String st, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", "status");
        m.put("taskId", taskId);
        m.put("runCount", runCount);
        m.put("status", st);
        m.put("message", message);
        send(m);
    }

    // ---------------- 杂项 ----------------

    static Map<String, Object> parseMap(String s) {
        try {
            Object v = Json.read(s);
            return v instanceof Map ? (Map<String, Object>) v : null;
        } catch (Exception e) {
            return null;
        }
    }

    static String enc(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8);
    }

    static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    static long toLong(Object o) {
        return o instanceof Number n ? n.longValue() : 0;
    }

    static int toInt(Object o) {
        return (int) toLong(o);
    }
}
