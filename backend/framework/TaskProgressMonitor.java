package framework;

import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** Task-bound WS status channel. It never registers a device or dispatches work. */
public final class TaskProgressMonitor {
    public static final int INTERVAL_SECONDS = 5;
    public static final int SILENCE_SECONDS = 60;
    private static final Set<String> STAGES = Set.of("preparing", "search", "note", "user", "parsing", "uploading", "details", "cooldown", "finishing");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<Long, Watch> connections = new ConcurrentHashMap<>();
    private static final Map<String, Watch> runs = new ConcurrentHashMap<>();
    private static volatile WsServer server;
    private static ScheduledExecutorService timer;
    static LongSupplier clock = () -> System.nanoTime() / 1_000_000;
    private static String key(long id, int run) { return id + ":" + run; }
    private static long num(Object x) { return x instanceof Number n ? n.longValue() : 0; }
    private static String str(Object x) { return x == null ? "" : String.valueOf(x); }

    static final class Watch {
        long conn, id, expires, replied, lastLog;
        int run;
        long window;
        String token, user, device, nonce = "", lastNonce = "", stage = "preparing";
        long[] counters = new long[4];
        synchronized String failure() {
            long now = clock.getAsLong();
            if (now - replied >= SILENCE_SECONDS * 1000L) return "任务状态超过60秒未回复，执行器失联";
            if (now >= expires) return "任务进度长期未推进，续期窗口已超时";
            return null;
        }
        synchronized long remaining() { return Math.max(0, Math.min(expires, replied + SILENCE_SECONDS * 1000L) - clock.getAsLong()); }
    }

    public static synchronized void start(WsServer ws) {
        stop(); server = ws;
        timer = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "task-progress-probe"); t.setDaemon(true); return t; });
        timer.scheduleWithFixedDelay(TaskProgressMonitor::probe, INTERVAL_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
    }
    public static synchronized void stop() {
        if (timer != null) timer.shutdownNow();
        connections.clear(); runs.clear(); server = null;
    }
    static boolean authenticated(long conn) { return connections.containsKey(conn); }
    static void closed(long conn) { connections.remove(conn); } // Allow reconnection inside the original silence/deadline window.

    static boolean handle(long conn, Map<String,Object> message) {
        boolean hello = "hello".equals(message.get("action")) && "task_progress".equals(message.get("channel"));
        Watch w = connections.get(conn);
        if (!hello && w == null) return false;
        try {
            Map<String,Object> reply = hello ? open(conn, message) : accept(w, message);
            server.send(conn, Json.write(reply));
        } catch (RuntimeException e) {
            // Never echo credentials, raw messages or caller-provided strings.
            if (!(e instanceof ApiException api && api.ret >= 500))
                server.send(conn, Json.write(Map.of("action", "task_cancel", "reason", "任务状态通道校验失败或任务已结束")));
            server.close(conn, "任务状态通道已结束");
        }
        return true;
    }

    private static Map<String,Object> open(long conn, Map<String,Object> m) {
        if (connections.containsKey(conn)) throw new ApiException("重复状态连接");
        String token = str(m.get("token")), device = str(m.get("name"));
        long id = num(m.get("taskId")); long rawRun = num(m.get("runCount"));
        if (rawRun <= 0 || rawRun > Integer.MAX_VALUE || m.get("taskId") instanceof Double || m.get("runCount") instanceof Double) throw new ApiException("任务轮次无效");
        int run = (int)rawRun;
        Watch w; long oldConnection = 0;
        synchronized (AuthManager.class) { synchronized (Db.class) {
            String user = AuthManager.usernameOf(token);
            if (user == null || id <= 0 || run <= 0 || device.isBlank()) throw new ApiException("状态通道身份无效");
            Map<String,Object> task = validate(user, device, id, run);
            String k = key(id, run);
            w = runs.get(k);
            if (w == null) {
                long remaining = (num(task.get("last_run_at")) + num(task.get("timeout_seconds"))) * 1000L - System.currentTimeMillis();
                if (remaining <= 0) throw new ApiException("任务已超时");
                w = new Watch(); w.id = id; w.run = run; w.user = user; w.device = device;
                w.window = Math.max(10, num(task.get("timeout_seconds"))) * 1000L;
                w.expires = clock.getAsLong() + remaining; w.replied = clock.getAsLong();
                runs.put(k, w);
            }
            synchronized (w) {
                if (!w.user.equals(user) || !w.device.equals(device) || w.failure() != null) throw new ApiException("租期已结束");
                oldConnection = w.conn;
                connections.remove(w.conn);
                w.conn = conn; w.token = token; w.nonce = "";
                // Reconnecting alone does not refresh replied/expires or counters.
                connections.put(conn, w);
            }
        } }
        if (oldConnection != 0 && oldConnection != conn) server.close(oldConnection, "任务状态通道已重连");
        return acknowledgement(w, "progress_welcome");
    }

    static Map<String,Object> validate(String user, String device, long id, int run) {
        Map<String,Object> task = TaskManager.requireAssignedTask(user, device, id, run);
        if (!"running".equals(task.get("status")) || !device.equals(task.get("device_name"))) throw new ApiException("任务已结束");
        Object enabled = Db.cell("SELECT enabled FROM crawler_device WHERE name = ? AND username = ?", device, user);
        if (num(enabled) != 1) throw new ApiException("设备已停用");
        if (!deadlineValid(task)) throw new ApiException("当前任务租期已超时");
        return task;
    }

    private static Map<String,Object> accept(Watch w, Map<String,Object> m) {
        synchronized (AuthManager.class) { synchronized (Db.class) {
            if (!w.user.equals(AuthManager.usernameOf(w.token))) throw new ApiException("登录失效");
            validate(w.user, w.device, w.id, w.run);
            synchronized (w) {
                if (!"progress_reply".equals(m.get("action")) || num(m.get("taskId")) != w.id || num(m.get("runCount")) != w.run)
                    throw new ApiException("错误任务响应");
                // A retransmitted query can produce duplicate replies. Acknowledge without refreshing any deadline/counter.
                if (!w.lastNonce.isEmpty() && w.lastNonce.equals(m.get("nonce"))) return acknowledgement(w,"progress_ack");
                if (w.nonce.isEmpty() || !w.nonce.equals(m.get("nonce"))) throw new ApiException("过期响应");
                String stage = str(m.get("stage"));
                if (!STAGES.contains(stage)) throw new ApiException("未知阶段");
                String[] fields = {"scrolls", "records", "uploads", "details"};
                long[] next = new long[4]; boolean progressed = false;
                for (int i=0; i<4; i++) {
                    Object raw = m.get(fields[i]);
                    if (!(raw instanceof Number) || raw instanceof Float || raw instanceof Double) throw new ApiException("计数无效");
                    next[i] = num(raw);
                    if (next[i] < w.counters[i] || next[i] > 1_000_000_000L) throw new ApiException("进度倒退或超限");
                    progressed |= next[i] > w.counters[i];
                }
                long now = clock.getAsLong();
                if (w.failure() != null) throw new ApiException("租期已结束");
                w.replied = now; w.lastNonce = w.nonce; w.nonce = ""; w.stage = stage; w.counters = next;
                if (progressed) w.expires = now + w.window;
                // Repeated text, unchanged counters and heartbeats never extend expires.
                if (now - w.lastLog >= 15_000L) {
                    TaskManager.progressLog(w.id, "[PROGRESS] APP状态：" + stage + "；滑动 " + next[0] + "；记录 " + next[1]
                            + "；上传确认 " + next[2] + "；详情 " + next[3] + "；进展窗口剩余 " + Math.max(0, (w.expires-now)/1000) + "s");
                    w.lastLog = now;
                }
            }
        } }
        return acknowledgement(w, "progress_ack");
    }

    private static Map<String,Object> acknowledgement(Watch w, String action) {
        synchronized (w) {
            return Map.of("action", action, "taskId", w.id, "runCount", w.run, "remainingMs", w.remaining(),
                    "progressRemainingMs", Math.max(0, w.expires-clock.getAsLong()), "intervalSeconds", INTERVAL_SECONDS);
        }
    }

    private static void probe() {
        for (Watch w : connections.values()) {
            try {
                synchronized (AuthManager.class) { synchronized (Db.class) {
                    if (!w.user.equals(AuthManager.usernameOf(w.token))) throw new ApiException("登录失效");
                    validate(w.user, w.device, w.id, w.run);
                } }
                String nonce; long targetConnection;
                synchronized (w) {
                    if (w.nonce.isEmpty()) { byte[] b = new byte[16]; RANDOM.nextBytes(b); w.nonce = HexFormat.of().formatHex(b); }
                    nonce = w.nonce;
                    targetConnection = w.conn;
                }
                server.send(targetConnection, Json.write(Map.of("action", "progress_query", "taskId", w.id, "runCount", w.run, "nonce", nonce)));
            } catch (RuntimeException e) {
                WsServer ws = server;
                if (ws != null) {
                    if (!(e instanceof ApiException api && api.ret >= 500))
                        ws.send(w.conn, Json.write(Map.of("action", "task_cancel", "reason", "任务已结束、撤权或租期已超时")));
                    ws.close(w.conn, "状态监测结束");
                }
            }
        }
    }

    public static boolean deadlineValid(Map<String,Object> task) { return failureReason(task) == null; }
    static boolean managed(Map<String,Object> task) { return runs.containsKey(key(num(task.get("id")), (int)num(task.get("run_count")))); }
    static String failureReason(Map<String,Object> task) {
        Watch w = runs.get(key(num(task.get("id")), (int)num(task.get("run_count"))));
        if (w != null && w.device.equals(task.get("device_name"))) return w.failure();
        return num(task.get("last_run_at")) > 0 && num(task.get("last_run_at")) + num(task.get("timeout_seconds")) > System.currentTimeMillis()/1000
                ? null : "执行超时（超时未回报，设备可能卡死）";
    }
    static void completed(long id, int run) {
        runs.remove(key(id,run)); // Probe closes the connection outside the database transaction.
    }
}
