import framework.Json;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PushWorker implements WebSocket.Listener {
    private final StringBuilder fragments = new StringBuilder();
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private boolean registered;

    public static void main(String[] args) throws Exception {
        String api = System.getenv().getOrDefault("CRAWLER_API", "http://127.0.0.1:8080");
        String ws = System.getenv().getOrDefault("CRAWLER_WS", "ws://127.0.0.1:8081");
        String device = System.getenv().getOrDefault("CRAWLER_DEVICE", "java-ws-01");
        String user = System.getenv("CRAWLER_USER");
        String password = System.getenv("CRAWLER_PASSWORD");
        if (password == null && System.console() != null) {
            char[] entered = System.console().readPassword("执行器密码：");
            if (entered != null) {
                password = new String(entered);
                java.util.Arrays.fill(entered, '\0');
            }
        }
        if (user == null || user.isBlank() || password == null || password.isEmpty()) {
            throw new IllegalArgumentException("请设置 CRAWLER_USER，并输入密码或设置 CRAWLER_PASSWORD");
        }
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        String form = "username=" + URLEncoder.encode(user, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        HttpRequest login = HttpRequest.newBuilder(URI.create(api.replaceAll("/+$", "") + "/?s=Auth.Login"))
                .timeout(Duration.ofSeconds(15)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        var response = http.send(login, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) throw new IllegalStateException("登录 HTTP " + response.statusCode());
        var body = Json.readMap(response.body());
        if (!(body.get("ret") instanceof Number ret) || ret.intValue() != 200
                || !(body.get("data") instanceof Map<?, ?> data)
                || !(data.get("token") instanceof String token) || token.isBlank()) {
            throw new IllegalStateException("登录失败：" + body.get("msg"));
        }

        PushWorker listener = new PushWorker();
        WebSocket socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                .buildAsync(URI.create(ws), listener).join();
        try {
            send(socket, Map.of("action", "hello", "token", token, "name", device, "types", List.of("ws_demo")));
            listener.closed.join();
        } finally {
            listener.worker.shutdownNow();
            socket.abort();
        }
    }

    @Override
    public CompletionStage<?> onText(WebSocket socket, CharSequence part, boolean last) {
        fragments.append(part);
        if (last) {
            var frame = Json.readMap(fragments.toString());
            fragments.setLength(0);
            switch (String.valueOf(frame.get("action"))) {
                case "welcome" -> {
                    registered = true;
                    System.out.printf("已登记 %s（#%s），等待派单%n", frame.get("name"), frame.get("deviceId"));
                }
                case "run" -> {
                    if (!registered) throw new IllegalStateException("在 welcome 之前收到 run");
                    worker.execute(() -> {
                        try {
                            runTask(socket, frame);
                        } catch (RuntimeException error) {
                            closed.completeExceptionally(error);
                        }
                    });
                }
                case "bye" -> closed.completeExceptionally(new IllegalStateException("平台拒绝：" + frame.get("reason")));
                default -> System.out.println("其他平台消息：" + frame.get("action"));
            }
        }
        socket.request(1);
        return null;
    }

    private static void runTask(WebSocket socket, Map<String, Object> task) {
        Object id = task.get("taskId"), count = task.get("runCount");
        if (!(id instanceof Number) || !(count instanceof Number)) throw new IllegalArgumentException("派单缺少标识");
        send(socket, Map.of("action", "log", "taskId", id, "runCount", count, "lines", List.of("开始处理任务")));
        String status;
        String message;
        try {
            if (!"ws_demo".equals(task.get("bizCode"))) throw new IllegalArgumentException("未知业务编码");
            message = handle((Map<?, ?>) task.get("params"));
            status = "success";
        } catch (RuntimeException error) {
            message = error.getMessage() == null ? "业务执行失败" : error.getMessage();
            status = "fail";
        }
        send(socket, Map.of("action", "status", "taskId", id, "runCount", count,
                "status", status, "message", message.substring(0, Math.min(500, message.length()))));
        System.out.printf("任务 %s 第 %s 轮已发送 %s%n", id, count, status);
    }

    private static String handle(Map<?, ?> params) {
        if (params == null || !(params.get("keyword") instanceof String keyword) || keyword.isBlank()) {
            throw new IllegalArgumentException("需要非空字符串 keyword");
        }
        return "已读取关键词：" + keyword.strip();
    }

    private static void send(WebSocket socket, Map<String, Object> frame) {
        socket.sendText(Json.write(frame), true).join();
    }

    @Override
    public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
        System.out.printf("连接已关闭（%d）%s%n", code, reason);
        closed.complete(null);
        return null;
    }

    @Override
    public void onError(WebSocket socket, Throwable error) {
        closed.completeExceptionally(error);
    }
}
