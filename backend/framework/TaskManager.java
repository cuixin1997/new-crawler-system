package framework;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 爬虫任务引擎：设备（WS 执行器）注册保活、业务目录、任务表与调度，全部状态落 MySQL。
 *
 * 三级任务模型（level 反映数据依赖，系统只存状态与日志，不存抓取数据）：
 * <ol>
 *   <li>跟任务（level 0）：按固定间隔周期执行，抓「列表」</li>
 *   <li>1级任务（level 1）：抓跟任务发现的目标（如「详情」），通过 parent_id 挂靠</li>
 *   <li>2级任务（level 2）：再下一层，同理</li>
 * </ol>
 * 下级任务两个来源：执行器跑完上级任务后通过 WS spawn 消息自动申报；或用户在页面手动创建。
 *
 * 调度循环（3 秒一轮）：到期任务（enabled、非 running、next_run_at 到点）分给「支持该业务且
 * 空闲」且云端已绑定的在线设备；单设备串行；执行超时或设备断开自动判失败，间隔任务自动重排下一轮。
 *
 * 内存只保存在线设备的 WS 连接句柄；重启后设备全部置离线，执行器重连即自动恢复。
 */
public final class TaskManager {

    public static final int LEVEL_TRACK = 0;
    public static final int LEVEL_1 = 1;
    public static final int LEVEL_2 = 2;
    private static final int MAX_LEVEL = 2;
    /** 单设备同时执行的任务上限 */
    private static final int MAX_PER_DEVICE = 1;
    /** 调度轮询间隔（秒） */
    private static final int TICK_SECONDS = 3;
    /** 连接后允许的 hello 认证时限 */
    private static final long HELLO_TIMEOUT_MS = 10_000;
    /** 每任务保留的日志行数上限 */
    public static final int LOG_KEEP = 5000;
    private static final int DEFAULT_TIMEOUT = 600;
    /** WS 协议字段上限（实现与 /wsproto 文档共用同一常量，改一处两边同步） */
    private static final int NAME_MAX_LEN = 64;
    private static final int TYPE_MAX_LEN = 64;
    private static final int TYPES_MAX = 50;
    private static final int DISPATCH_BATCH = 20;
    private static final int LOG_LINE_MAX = 2000;
    private static final int LOG_BATCH_MAX = 100;
    private static final int MSG_MAX_LEN = 1000;
    private static final int SPAWN_NAME_MAX = 128;
    private static final int SPAWN_PARAMS_MAX = 4000;
    private static final long MIN_INTERVAL_SEC = 10;
    private static final long MIN_TIMEOUT_SEC = 10;

    private static volatile int activeWsPort;

    private static WsServer ws;
    private static ScheduledExecutorService ticker;
    /** connId -&gt; 在线设备连接 */
    private static final Map<Long, DeviceConn> devices = new ConcurrentHashMap<>();
    /** connId -&gt; 建连时间（hello 认证超时用） */
    private static final Map<Long, Long> helloDeadline = new ConcurrentHashMap<>();
    /** connId -&gt; 对端 IP（hello 注册设备时记录） */
    private static final Map<Long, String> connIp = new ConcurrentHashMap<>();
    private static volatile java.util.function.BiPredicate<String, Long> collectionClaim = (user, id) -> true;
    private static volatile java.util.function.Predicate<Map<String, Object>> collectionDependency = task -> false;
    private static volatile java.util.function.Function<List<Map<String, Object>>, Set<Long>> collectionBatchDependency = tasks -> Set.of();
    private static volatile java.util.function.BiConsumer<Long, Integer> producerSuccess = (id, run) -> { };

    /** Claim/success policies keep their atomic boundary; batch dependency discovery is read-only. */
    public static void collectionPolicy(java.util.function.BiPredicate<String, Long> claim,
                                        java.util.function.Predicate<Map<String, Object>> dependency,
                                        java.util.function.BiConsumer<Long, Integer> success) {
        collectionPolicy(claim, dependency, success, tasks -> {
            Set<Long> ready = new HashSet<>();
            for (Map<String, Object> task : tasks) if (dependency.test(task)) ready.add(asLong(task.get("id")));
            return ready;
        });
    }

    public static void collectionPolicy(java.util.function.BiPredicate<String, Long> claim,
                                        java.util.function.Predicate<Map<String, Object>> dependency,
                                        java.util.function.BiConsumer<Long, Integer> success,
                                        java.util.function.Function<List<Map<String, Object>>, Set<Long>> batchDependency) {
        collectionClaim = claim;
        collectionDependency = dependency;
        producerSuccess = success;
        collectionBatchDependency = batchDependency;
    }

    /** 一个在线设备连接（身份与统计以 crawler_device 表为准） */
    public static class DeviceConn {
        public long connId;
        public long deviceId;
        public String name;
        public String username;
        public String token;
        public Set<String> types = new HashSet<>(); // 执行器声明的能力；空集只按后台业务绑定派单
        public AtomicInteger running = new AtomicInteger();
    }

    private TaskManager() {
    }

    // ---------------- 启动 / 停机 ----------------

    /** Reserve WS before startup touches any shared database state. No clients are accepted yet. */
    public static synchronized void prepare(int wsPort) throws java.io.IOException {
        if (ws != null) {
            if (activeWsPort != wsPort) throw new IllegalStateException("任务端口已准备，不能更换端口");
            return;
        }
        WsServer candidate = new WsServer();
        candidate.bind(wsPort);
        ws = candidate;
        activeWsPort = wsPort;
    }

    /** App 启动时调用（须在 AuthManager.load 之后）：端口独占 → 建表 → 清理旧状态 → 开始服务 */
    public static synchronized void start(int wsPort) {
        if (ticker != null) throw new IllegalStateException("任务引擎已启动");
        try { prepare(wsPort); }
        catch (java.io.IOException e) { throw new RuntimeException("WebSocket 端口准备失败：" + e.getMessage(), e); }
        try {
        ensureTables();
        DeviceControlBroker.ensure();
        Db.execute("UPDATE crawler_device SET online = 0"); // 重启后连接不复存在，等执行器重连
        // 上一进程派出的执行中任务已无处回报：统一判失败（间隔任务按间隔重排），不能等超时清扫报"执行超时"误导排查
        long now = now();
        int interrupted = 0;
        while (true) {
            List<Map<String, Object>> stale = Db.query("SELECT id, interval_seconds FROM crawler_task WHERE status = 'running' ORDER BY id LIMIT 100");
            if (stale.isEmpty()) break;
            for (Map<String, Object> row : stale) {
                long id = asLong(row.get("id"));
                long interval = asLong(row.get("interval_seconds"));
                Db.execute("UPDATE crawler_task SET status = 'fail', last_status = 'fail', last_message = '服务重启，执行中断',"
                        + " next_run_at = ? WHERE id = ?", interval > 0 ? now + interval : 0, id);
                addLog(id, "服务重启，执行中断");
                interrupted++;
            }
        }
        if (interrupted > 0) System.out.println("[任务] 服务重启：" + interrupted + " 个执行中任务已判定中断");
        try {
            ws.start(wsPort, new WsServer.Handler() {
                @Override
                public void onOpen(long connId, String ip) {
                    helloDeadline.put(connId, System.currentTimeMillis());
                    connIp.put(connId, ip == null ? "" : ip);
                }

                @Override
                public void onMessage(long connId, String text) {
                    try {
                        handleMessage(connId, text);
                    } catch (Exception e) {
                        System.out.println("[任务] 设备消息处理出错（连接 " + connId + "）：" + e.getMessage());
                        ws.close(connId, "消息处理出错");
                    }
                }

                @Override
                public void onClose(long connId) {
                    DeviceControlBroker.closed(connId);
                    TaskProgressMonitor.closed(connId);
                    helloDeadline.remove(connId);
                    connIp.remove(connId);
                    DeviceConn d = devices.remove(connId);
                    if (d != null) deviceOffline(d);
                }
            });
        } catch (Exception e) {
            throw new RuntimeException("[错误] WebSocket 端口 " + wsPort + " 启动失败：" + e.getMessage()
                    + "。可换端口启动：java -cp out App 8080 " + (wsPort + 1), e);
        }
        ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "task-ticker");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleWithFixedDelay(TaskManager::tick, TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
        TaskProgressMonitor.start(ws);
        DeviceControlBroker.start(ws);
        } catch (RuntimeException | Error failure) {
            shutdown();
            throw failure;
        }
    }

    public static synchronized void shutdown() {
        DeviceControlBroker.stop();
        TaskProgressMonitor.stop();
        if (ticker != null) ticker.shutdownNow();
        if (ws != null) ws.stop();
        ticker = null;
        ws = null;
        devices.clear();
        helloDeadline.clear();
        connIp.clear();
    }

    /** 建业务表（幂等，风格同 AuthManager.ensureTables） */
    private static void ensureTables() {
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_device (id BIGINT PRIMARY KEY AUTO_INCREMENT,"
                + " name VARCHAR(64) NOT NULL UNIQUE, username VARCHAR(32) NOT NULL DEFAULT '',"
                + " types VARCHAR(512) NOT NULL DEFAULT '', ip VARCHAR(45) NOT NULL DEFAULT '',"
                + " online TINYINT NOT NULL DEFAULT 0, enabled TINYINT NOT NULL DEFAULT 1,"
                + " registered_at BIGINT NOT NULL DEFAULT 0, last_online_at BIGINT NOT NULL DEFAULT 0,"
                + " task_ok INT NOT NULL DEFAULT 0, task_fail INT NOT NULL DEFAULT 0)"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='爬虫执行器设备（WS 长连接自动注册）'");
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_business (id BIGINT PRIMARY KEY AUTO_INCREMENT,"
                + " code VARCHAR(64) NOT NULL UNIQUE, name VARCHAR(64) NOT NULL,"
                + " descr VARCHAR(255) NOT NULL DEFAULT '', default_params VARCHAR(4000) NOT NULL DEFAULT '',"
                + " param_schema MEDIUMTEXT NULL,"
                + " enabled TINYINT NOT NULL DEFAULT 1, created_at BIGINT NOT NULL DEFAULT 0)"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='爬虫业务类型目录'");
        ensureBusinessParamSchema();
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_task (id BIGINT PRIMARY KEY AUTO_INCREMENT,"
                + " name VARCHAR(128) NOT NULL, biz_code VARCHAR(64) NOT NULL,"
                + " level TINYINT NOT NULL DEFAULT 0, parent_id BIGINT NOT NULL DEFAULT 0,"
                + " params VARCHAR(4000) NOT NULL DEFAULT '', submitter VARCHAR(32) NOT NULL,"
                + " interval_seconds INT NOT NULL DEFAULT 0, timeout_seconds INT NOT NULL DEFAULT " + DEFAULT_TIMEOUT + ","
                + " enabled TINYINT NOT NULL DEFAULT 1, status VARCHAR(16) NOT NULL DEFAULT 'pending',"
                + " device_name VARCHAR(64) NOT NULL DEFAULT '', last_status VARCHAR(16) NOT NULL DEFAULT '',"
                + " last_message VARCHAR(1000) NOT NULL DEFAULT '', run_count INT NOT NULL DEFAULT 0,"
                + " created_at BIGINT NOT NULL DEFAULT 0, next_run_at BIGINT NOT NULL DEFAULT 0,"
                + " last_run_at BIGINT NOT NULL DEFAULT 0, last_finish_at BIGINT NOT NULL DEFAULT 0,"
                + " KEY idx_sched (enabled, status, next_run_at), KEY idx_parent (parent_id),"
                + " KEY idx_status_id (status, id), KEY idx_submitter_id (submitter, id))"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='爬虫任务（0跟任务/1一级/2二级）'");
        // CREATE TABLE IF NOT EXISTS does not upgrade older installations.
        if (Db.query("SHOW INDEX FROM crawler_task WHERE Key_name = 'idx_status_id'").isEmpty())
            Db.execute("ALTER TABLE crawler_task ADD INDEX idx_status_id (status, id)");
        if (Db.query("SHOW INDEX FROM crawler_task WHERE Key_name = 'idx_submitter_id'").isEmpty())
            Db.execute("ALTER TABLE crawler_task ADD INDEX idx_submitter_id (submitter, id)");
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_task_log (id BIGINT PRIMARY KEY AUTO_INCREMENT,"
                + " task_id BIGINT NOT NULL, line VARCHAR(2000) NOT NULL, created_at BIGINT NOT NULL,"
                + " KEY idx_task (task_id, id))"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='爬虫任务运行日志（每任务保留最近5000行）'");
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_task_executor (task_id BIGINT NOT NULL,"
                + " username VARCHAR(32) NOT NULL, PRIMARY KEY (task_id, username),"
                + " KEY idx_executor (username), FOREIGN KEY (task_id) REFERENCES crawler_task(id) ON DELETE CASCADE)"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='管理员授权执行任务的账号'");
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_business_device (business_id BIGINT NOT NULL,"
                + " device_id BIGINT NOT NULL, PRIMARY KEY (business_id, device_id), KEY idx_device (device_id),"
                + " FOREIGN KEY (business_id) REFERENCES crawler_business(id) ON DELETE CASCADE,"
                + " FOREIGN KEY (device_id) REFERENCES crawler_device(id) ON DELETE CASCADE)"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='云端业务设备绑定'");
    }

    // ---------------- WS 消息 ----------------

    private static void handleMessage(long connId, String text) {
        Map<String, Object> m;
        try {
            m = Json.readMap(text);
        } catch (Exception e) {
            ws.close(connId, "消息不是合法 JSON");
            return;
        }
        String action = str(m.get("action"));
        if (DeviceControlBroker.handle(connId, m)) {
            if (DeviceControlBroker.authenticated(connId)) { helloDeadline.remove(connId); connIp.remove(connId); }
            return;
        }
        if (TaskProgressMonitor.handle(connId, m)) {
            if (TaskProgressMonitor.authenticated(connId)) { helloDeadline.remove(connId); connIp.remove(connId); }
            return;
        }
        DeviceConn sender = devices.get(connId);
        if ("hello".equals(action)) {
            if (sender != null) ws.close(connId, "重复发送 hello");
            else hello(connId, m);
            return;
        }
        if (sender == null || !sender.username.equals(AuthManager.usernameOf(sender.token))) {
            ws.close(connId, "设备未认证或登录已失效");
            return;
        }
        switch (action) {
            case "status" -> {
                DeviceConn d = devices.get(connId);
                if (d != null) {
                    String st = str(m.get("status"));
                    if (st.equals("success") || st.equals("fail")) {
                        reportTask(d.name, d.username, asLong(m.get("taskId")), st, str(m.get("message")), asInt(m.get("runCount")));
                    }
                }
            }
            case "log" -> {
                DeviceConn d = devices.get(connId);
                if (d != null) appendLogLines(d.name, d.username, asLong(m.get("taskId")), Json.write(m.get("lines")), asInt(m.get("runCount")));
            }
            case "spawn" -> spawn(sender, m);
            default -> ws.close(connId, "未知 action：" + str(m.get("action")));
        }
    }

    private static void hello(long connId, Map<String, Object> m) {
        String token = str(m.get("token"));
        String username = AuthManager.usernameOf(token);
        if (username == null) {
            bye(connId, "token 无效或已过期，请先调用 Auth.Login");
            return;
        }
        String name = safeName(str(m.get("name")));
        if (name.isEmpty()) name = "device-" + connId;
        Set<String> types = new HashSet<>();
        if (m.get("types") instanceof List<?> l) {
            for (Object o : l) {
                String t = cut(str(o), TYPE_MAX_LEN);
                if (!t.isEmpty()) types.add(t);
                if (types.size() >= TYPES_MAX) break;
            }
        }
        // 已停用的设备直接拒绝（不置在线）
        for (Map<String, Object> row : Db.query("SELECT id, enabled, username FROM crawler_device WHERE name = ?", name)) {
            if (asInt(row.get("enabled")) == 0) {
                bye(connId, "设备已被停用，请联系管理员在设备管理中启用");
                return;
            }
            if (!username.equals(str(row.get("username")))) {
                bye(connId, "设备名已绑定其他账号，请使用自己的设备名");
                return;
            }
        }
        // 同名旧连接替换（设备名须唯一；半开连接因此自愈）。旧连接的执行中任务由其离线清理判失败
        for (DeviceConn old : devices.values()) {
            if (old.name.equals(name)) ws.close(old.connId, "同名设备重新接入，旧连接被替换");
        }
        long now = now();
        Db.execute(
                "INSERT INTO crawler_device (name, username, types, ip, online, enabled, registered_at, last_online_at)"
                        + " VALUES (?, ?, ?, ?, 1, 1, ?, ?) ON DUPLICATE KEY UPDATE"
                        + " types = IF(username = VALUES(username), VALUES(types), types),"
                        + " ip = IF(username = VALUES(username), VALUES(ip), ip),"
                        + " online = IF(username = VALUES(username), 1, online),"
                        + " last_online_at = IF(username = VALUES(username), VALUES(last_online_at), last_online_at)",
                name, username, String.join(",", types), connIp.getOrDefault(connId, ""), now, now);
        // 设备 id 一律按 name 重查：ON DUPLICATE KEY UPDATE 命中更新路径时 OK 包的 insertId 行为依版本而定，不可依赖
        long deviceId = 0;
        for (Map<String, Object> row : Db.query("SELECT id, username FROM crawler_device WHERE name = ?", name)) {
            if (!username.equals(str(row.get("username")))) {
                bye(connId, "设备名已绑定其他账号，请使用自己的设备名");
                return;
            }
            deviceId = asLong(row.get("id"));
        }
        connIp.remove(connId);
        DeviceConn d = new DeviceConn();
        d.connId = connId;
        d.deviceId = deviceId;
        d.name = name;
        d.username = username;
        d.token = token;
        d.types = types;
        devices.put(connId, d);
        // 竞态兜底：两次同时 hello 同名时，保留后注册者
        for (DeviceConn other : devices.values()) {
            if (other.connId != connId && other.name.equals(name)) ws.close(other.connId, "同名设备重复接入");
        }
        helloDeadline.remove(connId);
        Map<String, Object> welcome = new LinkedHashMap<>();
        welcome.put("action", "welcome");
        welcome.put("deviceId", deviceId);
        welcome.put("name", name);
        ws.send(connId, Json.write(welcome));
        System.out.println("[任务] 设备上线：" + name + "（账号 " + username + "，执行器声明：" + (types.isEmpty() ? "按后台绑定" : String.join("/", types)) + "）");
    }

    private static void bye(long connId, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", "bye");
        m.put("reason", reason);
        ws.send(connId, Json.write(m));
        ws.close(connId, reason);
    }

    /** 设备名归一：剔除控制字符、截断到上限（hello 与拉取注册共用） */
    private static String safeName(String name) {
        if (name == null) return "";
        return cut(name.replaceAll("[\\p{Cntrl}]", ""), NAME_MAX_LEN);
    }

    /**
     * 结算一次任务执行（四个入口共用：WS 回报 / HTTP 拉取回报 / 超时清扫 / 设备离线清理）。
     * reporterName = 回报设备名（超时清扫与离线清理传 null）：非空时校验任务确实派给了该设备（防串报）。
     * WS 设备并发额度（DeviceConn.running）只在结算成功时归还一次：迟到的重复回报在 status 检查处被
     * 直接忽略、不重复扣减（超时清扫/离线清理路径已代为归还），保证每次派单的 +1 恰好对应一次 -1。
     */
    private static void settleTask(String reporterName, long taskId, String status, String message, int runCount) {
        synchronized (Db.class) {
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_task WHERE id = ?", taskId);
        if (rows.isEmpty()) return;
        Map<String, Object> row = rows.get(0);
        if (runCount <= 0 || asInt(row.get("run_count")) != runCount) return;
        if (reporterName != null && !reporterName.equals(str(row.get("device_name")))) return; // 非本设备任务，忽略
        if (!"running".equals(str(row.get("status")))) return; // 已被超时/离线/重复回报结算过，迟到回报忽略
        Db.txBegin();
        try {
        if ("success".equals(status)) producerSuccess.accept(taskId, runCount);
        long interval = asLong(row.get("interval_seconds"));
        String deviceName = str(row.get("device_name"));
        long now = now();
        // 条件更新保证并发下（回报 vs 超时清扫 vs 断连清理）只有一方生效
        Map<String, Object> r = Db.execute(
                "UPDATE crawler_task SET status = ?, last_status = ?, last_message = ?, last_finish_at = ?,"
                        + " next_run_at = ? WHERE id = ? AND status = 'running' AND run_count = ? AND device_name = ?",
                status, status, cut(message, MSG_MAX_LEN), now, interval > 0 ? now + interval : 0, taskId, runCount, deviceName);
        if (asLong(r.get("affectedRows")) == 0) { Db.txRollback(); return; }
        // 归还该次派单占用的 WS 并发额度（拉取设备无连接句柄，findDeviceByName 自然为 null 跳过）
        if (!deviceName.isEmpty()) {
            Db.execute("UPDATE crawler_device SET task_ok = task_ok + ?, task_fail = task_fail + ? WHERE name = ?",
                    "success".equals(status) ? 1 : 0, "fail".equals(status) ? 1 : 0, deviceName);
        }
        addLog(taskId, "执行结束：" + ("success".equals(status) ? "成功" : "失败") + (message.isEmpty() ? "" : " — " + cut(message, MSG_MAX_LEN)));
        pruneLogs(taskId);
        Db.txCommit();
        TaskProgressMonitor.completed(taskId, runCount);
        DeviceConn owner = findDeviceByName(deviceName);
        if (owner != null) owner.running.updateAndGet(v -> Math.max(0, v - 1));
        } catch (RuntimeException | Error failure) {
            try { Db.txRollback(); } catch (RuntimeException ignored) { }
            throw failure;
        }
        }
    }

    /** WS 回报入口（HTTP 拉取回报走 api 层直接调 settleTask） */
    private static void finishTask(String device, long taskId, int runCount, String status, String message) {
        settleTask(device, taskId, status, message, runCount);
    }

    /** 执行器批量写日志（WS 与 HTTP 拉取共用；只允许写自己名下的任务，防串写与孤儿行） */
    private static void appendLog(String deviceName, long taskId, Object lines) {
        if (!(lines instanceof List<?> l) || l.isEmpty()) return;
        Object owner = Db.cell("SELECT device_name FROM crawler_task WHERE id = ?", taskId);
        if (owner == null || !deviceName.equals(str(owner))) return;
        if (!"running".equals(str(Db.cell("SELECT status FROM crawler_task WHERE id = ?", taskId)))) return;
        long now = now();
        StringBuilder sql = new StringBuilder("INSERT INTO crawler_task_log (task_id, line, created_at) VALUES ");
        List<Object> ps = new ArrayList<>();
        int n = 0;
        for (Object o : l) {
            String line = cut(str(o), LOG_LINE_MAX);
            if (line.isEmpty()) continue;
            if (n > 0) sql.append(',');
            sql.append("(?, ?, ?)");
            ps.add(taskId);
            ps.add(line);
            ps.add(now);
            if (++n >= LOG_BATCH_MAX) break;
        }
        if (n > 0) {
            Db.execute(sql.toString(), ps.toArray());
            pruneLogs(taskId);
        }
    }

    /** WS spawn 消息入口：构建回执发回连接 */
    private static void spawn(DeviceConn reporter, Map<String, Object> m) {
        ws.send(reporter.connId, Json.write(spawnChild(reporter.username, reporter.name,
                asLong(m.get("parentTaskId")), str(m.get("name")), str(m.get("bizCode")),
                m.get("params"), asLong(m.get("intervalSeconds")), asInt(m.get("runCount")))));
    }

    /**
     * 派生子任务核心（WS spawn 消息与 HTTP Task.Spawn 共用）：跑完「列表」后把发现的「详情」登记成下级任务
     * （级别=父+1，封顶 2 级）。paramsVal 兼容 JSON 对象或 JSON 字符串。
     * 返回回执 {action:"spawned", parentTaskId, taskId（0=被拒）, message}。
     */
    public static Map<String, Object> spawnChild(String username, String deviceName, long parentId,
                                                  String name, String bizCode, Object paramsVal, long intervalSeconds, int runCount) {
        // Match API cleanup/claim locking: a validated WS/HTTP spawn cannot insert
        // a child after another request has removed its parent. Keep auth before DB.
        synchronized (AuthManager.class) {
            synchronized (Db.class) {
                Map<String, Object> assigned = requireAssignedTask(username, deviceName, parentId, runCount);
                requireActiveAssignment(assigned, username, deviceName);
                return spawnChildLocked(username, deviceName, parentId, name, bizCode, paramsVal, intervalSeconds);
            }
        }
    }

    private static Map<String, Object> spawnChildLocked(String username, String deviceName, long parentId,
                                                       String name, String bizCode, Object paramsVal, long intervalSeconds) {
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("action", "spawned");
        reply.put("parentTaskId", parentId);
        List<Map<String, Object>> parents = Db.query("SELECT * FROM crawler_task WHERE id = ?", parentId);
        if (parents.isEmpty()) {
            reply.put("taskId", 0L);
            reply.put("message", "父任务不存在");
            return reply;
        }
        Map<String, Object> parent = parents.get(0);
        String deviceOwner = str(Db.cell("SELECT username FROM crawler_device WHERE name = ?", deviceName));
        if (!canExecute(parent, username) || !username.equals(deviceOwner)
                || !"running".equals(str(parent.get("status")))
                || !deviceName.equals(str(parent.get("device_name")))) {
            reply.put("taskId", 0L);
            reply.put("message", "父任务未授权、未执行或不属于当前设备");
            return reply;
        }
        int pLevel = asInt(parent.get("level"));
        if (pLevel >= MAX_LEVEL) {
            reply.put("taskId", 0L);
            reply.put("message", "2级任务之下不允许再派生");
            return reply;
        }
        int level = pLevel + 1;
        String taskName = name == null || name.isEmpty() ? str(parent.get("name")) + "-L" + level : name;
        String biz = bizCode == null || bizCode.isEmpty() ? "" : cut(bizCode, 64);
        if (biz.isEmpty()) biz = str(parent.get("biz_code"));
        // params 兼容两种形态：JSON 对象（执行器方便）或 JSON 字符串，统一归一化成字符串存储
        String params;
        if (paramsVal instanceof Map<?, ?> pm) {
            params = cut(Json.write(pm), SPAWN_PARAMS_MAX);
        } else {
            params = cut(paramsVal == null ? "" : str(paramsVal), SPAWN_PARAMS_MAX);
        }
        if (!params.isEmpty()) {
            try {
                Json.readMap(params);
            } catch (Exception e) {
                reply.put("taskId", 0L);
                reply.put("message", "params 不是合法 JSON 对象");
                return reply;
            }
        }
        long interval = Math.max(0, intervalSeconds);
        if (interval > 0 && interval < MIN_INTERVAL_SEC) interval = MIN_INTERVAL_SEC;
        long now = now();
        Map<String, Object> r = Db.execute(
                "INSERT INTO crawler_task (name, biz_code, level, parent_id, params, submitter,"
                        + " interval_seconds, timeout_seconds, enabled, status, created_at, next_run_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, 'pending', ?, ?)",
                cut(taskName, SPAWN_NAME_MAX), biz, level, parentId, params, str(parent.get("submitter")),
                interval, Math.max(MIN_TIMEOUT_SEC, asLong(parent.get("timeout_seconds"))), now, now);
        long newId = asLong(r.get("insertId"));
        reply.put("taskId", newId);
        reply.put("message", "");
        addLog(parentId, "已派生" + levelName(level) + " #" + newId + "（" + cut(taskName, 60) + "）");
        return reply;
    }

    // ---------------- 调度循环 ----------------

    private static void tick() {
        try {
            sweepHello();
            dispatch();
            sweepTimeout();
            sweepPullOnline();
        } catch (Exception e) {
            System.out.println("[任务] 调度轮出错：" + e.getMessage());
        }
    }

    /** 拉取模式设备在线清扫：无活跃 WS 连接且超过 60 秒没来拉取/回报的置离线（WS 设备由断连即置离线，不受影响） */
    private static void sweepPullOnline() {
        for (Map<String, Object> row : Db.query("SELECT name, last_online_at FROM crawler_device WHERE online = 1")) {
            String name = str(row.get("name"));
            if (findDeviceByName(name) != null) continue; // WS 在线设备，在线状态由连接管理
            if (asLong(row.get("last_online_at")) + 60 < now()) {
                Db.execute("UPDATE crawler_device SET online = 0 WHERE name = ? AND online = 1", name);
            }
        }
    }

    /** 连上后超时未发 hello 的连接踢掉 */
    private static void sweepHello() {
        long now = System.currentTimeMillis();
        for (Map.Entry<Long, Long> e : helloDeadline.entrySet()) {
            if (now - e.getValue() > HELLO_TIMEOUT_MS) {
                ws.close(e.getKey(), "超时未发送 hello 认证");
            }
        }
    }

    /** 把到期任务分给支持该业务且最空闲的在线设备 */
    private static void dispatch() {
        if (devices.isEmpty()) return;
        List<DeviceConn> candidates = new ArrayList<>();
        List<Object> eligibilityParams = new ArrayList<>();
        StringBuilder eligibility = new StringBuilder();
        for (DeviceConn d : devices.values()) {
            if (!d.username.equals(AuthManager.usernameOf(d.token))) {
                ws.close(d.connId, "登录已失效");
                continue;
            }
            if (d.running.get() >= MAX_PER_DEVICE) continue;
            AuthManager.User user = AuthManager.findUser(d.username);
            if (user == null) continue;
            candidates.add(d);
            if (eligibility.length() > 0) eligibility.append(" OR ");
            eligibility.append('(');
            // Admin-selected business/device bindings authorize execution for this device.
            eligibility.append("1=1");
            if (!d.types.isEmpty()) {
                eligibility.append(" AND t.biz_code IN (")
                        .append(String.join(",", java.util.Collections.nCopies(d.types.size(), "?"))).append(')');
                eligibilityParams.addAll(d.types);
            }
            eligibility.append(" AND EXISTS (SELECT 1 FROM crawler_business_device bd"
                    + " JOIN crawler_business b ON b.id = bd.business_id"
                    + " JOIN crawler_device dd ON dd.id = bd.device_id"
                    + " WHERE bd.device_id = ? AND b.code = t.biz_code AND b.enabled = 1 AND dd.enabled = 1)");
            eligibilityParams.add(d.deviceId);
            eligibility.append(')');
        }
        if (candidates.isEmpty()) return;
        long now = now();
        long afterAt = Long.MIN_VALUE;
        long afterId = 0;
        int sent = 0;
        // 按游标扫描到期任务：前面的任务没有获授权的在线设备时，不挡住后面的可执行任务。
        while (sent < DISPATCH_BATCH) {
            List<Object> args = new ArrayList<>();
            args.add(now);
            args.addAll(eligibilityParams);
            args.add(afterAt);
            args.add(afterAt);
            args.add(afterId);
            List<Map<String, Object>> due = Db.query(
                    "SELECT t.* FROM crawler_task t LEFT JOIN crawler_task p ON p.id = t.parent_id"
                            + " WHERE t.enabled = 1 AND t.status <> 'running' AND t.next_run_at <= ?"
                            + " AND (t.interval_seconds > 0 OR t.status = 'pending') AND (" + eligibility + ")"
                            + " AND (t.next_run_at > ? OR (t.next_run_at = ? AND t.id > ?))"
                            + " ORDER BY t.next_run_at, t.id LIMIT 100", args.toArray());
            if (due.isEmpty()) break;
            for (Map<String, Object> row : due) {
                afterAt = asLong(row.get("next_run_at"));
                afterId = asLong(row.get("id"));
                String biz = str(row.get("biz_code"));
                DeviceConn best = null;
                for (DeviceConn d : candidates) {
                    if (devices.get(d.connId) != d) continue;
                    if (!d.types.isEmpty() && !d.types.contains(biz)) continue;
                    if (d.running.get() >= MAX_PER_DEVICE) continue;
                    if (!canExecute(row, d.username)) continue;
                    if (!deviceAllows(d.name, biz)) continue;
                    if (best == null || d.running.get() < best.running.get()) best = d;
                }
                if (best == null) continue; // 没有可用设备，留到下一轮
                long id = asLong(row.get("id"));
                int prevRun = asInt(row.get("run_count"));
                if (!claimTask(id, best.name, prevRun)) continue; // 并发下已被处理，跳过
                best.running.incrementAndGet();
                Map<String, Object> run = new LinkedHashMap<>();
                run.put("action", "run");
                run.put("taskId", id);
                run.put("name", str(row.get("name")));
                run.put("bizCode", biz);
                run.put("level", asInt(row.get("level")));
                run.put("parentTaskId", asLong(row.get("parent_id")));
                run.put("timeoutSeconds", asInt(row.get("timeout_seconds")));
                run.put("runCount", prevRun + 1);
                run.put("params", TaskParamSchema.payloadParams(str(row.get("params"))));
                if (!ws.send(best.connId, Json.write(run))) {
                    // 设备恰好断了：连接已被 onClose 清理，任务退回待执行等重连/其他设备
                    // （带 status 守卫：若离线清理已判失败则不覆盖其结果）
                    best.running.decrementAndGet();
                    Db.execute("UPDATE crawler_task SET status = 'pending', device_name = '',"
                            + " last_message = '下发失败：设备连接中断' WHERE id = ? AND status = 'running'", id);
                    continue;
                }
                addLog(id, "已下发设备 " + best.name + "（第 " + (prevRun + 1) + " 次执行）");
                if (++sent >= DISPATCH_BATCH) break;
            }
            if (due.size() < 100) break;
        }
    }

    /** 原子认领任务给设备（status<>'running' 守卫，防 WS 推送与 HTTP 拉取双抢）。成功返回 true */
    private static boolean claimTask(long id, String deviceName, int prevRunCount) {
        // The single shared DB connection is also the serialization boundary for
        // dependency inspection and the claim. Parent completion/retry cannot
        // interleave between these statements in this server.
        synchronized (AuthManager.class) { synchronized (Db.class) {
            List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_task WHERE id = ?", id);
            String username = str(Db.cell("SELECT username FROM crawler_device WHERE name = ?", deviceName));
            if (DeviceControlBroker.blocksTask(deviceName) || rows.isEmpty() || asInt(rows.get(0).get("enabled")) != 1
                    || "running".equals(str(rows.get(0).get("status")))
                    || asLong(rows.get(0).get("next_run_at")) > now()
                    || asInt(rows.get(0).get("run_count")) != prevRunCount
                    || !canExecute(rows.get(0), username)
                    || !deviceAllows(deviceName, str(rows.get(0).get("biz_code")))
                    || Db.cell("SELECT 1 FROM crawler_task WHERE device_name = ? AND status = 'running' LIMIT 1", deviceName) != null
                    || !collectionClaim.test(username, id) || !dependencyReady(rows.get(0))) return false;
            Map<String, Object> upd = Db.execute(
                    "UPDATE crawler_task SET status = 'running', device_name = ?, run_count = ?,"
                            + " last_run_at = ?, last_status = '', last_message = '' WHERE id = ?"
                            + " AND enabled = 1 AND status <> 'running' AND next_run_at <= ?"
                            + " AND (interval_seconds > 0 OR status = 'pending') AND run_count = ?",
                    deviceName, prevRunCount + 1, now(), id, now(), prevRunCount);
            return asLong(upd.get("affectedRows")) == 1;
        } }
    }

    /** Optional dependency on a successful producer run; old tasks keep their behavior. */
    private static boolean dependencyReady(Map<String, Object> row) {
        Map<String, Object> params;
        try { params = TaskParamSchema.executionParams(str(row.get("params"))); }
        catch (RuntimeException invalid) { return false; }
        if (!params.containsKey("_wait_task_id") && !params.containsKey("_wait_run_count")) return true;
        Object id = params.get("_wait_task_id"), run = params.get("_wait_run_count");
        if (!(id instanceof Long || id instanceof Integer) || !(run instanceof Long || run instanceof Integer)
                || asLong(id) <= 0 || asLong(run) <= 0 || asLong(id) == asLong(row.get("id"))) return false;
        List<Map<String, Object>> parents = Db.query("SELECT enabled,status,run_count FROM crawler_task WHERE id = ?", asLong(id));
        if (parents.isEmpty()) return collectionDependency.test(row);
        Map<String, Object> parent = parents.get(0);
        return (asInt(parent.get("enabled")) == 1 && "success".equals(str(parent.get("status")))
                && asLong(parent.get("run_count")) >= asLong(run)) || collectionDependency.test(row);
    }

    /** 执行超时清扫：running 且超过 timeout_seconds 无回应的判失败（间隔任务自动重排） */
    private static void sweepTimeout() {
        long ceiling = asLong(Db.cell("SELECT MAX(id) FROM crawler_task WHERE status = 'running'"));
        long cursor = 0;
        while (cursor < ceiling) {
            List<Map<String, Object>> batch = Db.query(
                    "SELECT id,run_count,device_name,last_run_at,timeout_seconds FROM crawler_task"
                            + " WHERE status = 'running' AND last_run_at > 0 AND id > ? AND id <= ? ORDER BY id LIMIT 100", cursor, ceiling);
            if (batch.isEmpty()) break;
            for (Map<String, Object> row : batch) {
                cursor = asLong(row.get("id"));
                synchronized (AuthManager.class) { synchronized (Db.class) {
                    // Re-read under the settlement lock: a batch row can finish/restart while being scanned.
                    List<Map<String, Object>> current = Db.query("SELECT id,run_count,device_name,last_run_at,timeout_seconds"
                            + " FROM crawler_task WHERE id=? AND status='running' AND run_count=?", cursor, asInt(row.get("run_count")));
                    if (current.isEmpty()) continue;
                    String reason = TaskProgressMonitor.failureReason(current.get(0));
                    if (reason != null) finishTask(str(row.get("device_name")), cursor, asInt(row.get("run_count")), "fail", reason);
                } }
            }
        }
    }

    /** 设备离线：置 offline，其未完成的 running 任务判失败 */
    private static void deviceOffline(DeviceConn d) {
        try {
            Db.execute("UPDATE crawler_device SET online = 0, last_online_at = ? WHERE id = ?", now(), d.deviceId);
            for (Map<String, Object> row : Db.query(
                    "SELECT id,run_count FROM crawler_task WHERE device_name = ? AND status = 'running'", d.name)) {
                finishTask(d.name, asLong(row.get("id")), asInt(row.get("run_count")), "fail", "设备断开连接");
            }
        } catch (Exception e) {
            System.out.println("[任务] 设备离线清理出错：" + e.getMessage());
        }
        System.out.println("[任务] 设备离线：" + d.name);
    }

    // ---------------- 供 api 层调用（全部自带属主/管理员校验） ----------------

    /** 设备列表（online 为库中实时状态） */
    public static List<Map<String, Object>> deviceInfos() {
        Map<Long, List<Map<String, Object>>> bindings = new HashMap<>();
        for (Map<String, Object> row : Db.query("SELECT bd.device_id, b.id, b.code, b.name, b.enabled"
                + " FROM crawler_business_device bd JOIN crawler_business b ON b.id = bd.business_id"
                + " ORDER BY bd.device_id, b.id")) {
            bindings.computeIfAbsent(asLong(row.get("device_id")), key -> new ArrayList<>()).add(Map.of(
                    "id", asLong(row.get("id")), "code", str(row.get("code")),
                    "name", str(row.get("name")), "enabled", asInt(row.get("enabled")) == 1));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : Db.query("SELECT * FROM crawler_device ORDER BY online DESC, id")) {
            Map<String, Object> m = new LinkedHashMap<>();
            long id = asLong(r.get("id"));
            m.put("id", id);
            m.put("boundBusinesses", bindings.getOrDefault(id, List.of()));
            m.put("name", str(r.get("name")));
            m.put("username", str(r.get("username")));
            List<String> types = new ArrayList<>();
            for (String t : str(r.get("types")).split(",")) {
                if (!t.isEmpty()) types.add(t);
            }
            m.put("types", types);
            m.put("ip", str(r.get("ip")));
            m.put("online", asInt(r.get("online")) == 1);
            m.put("enabled", asInt(r.get("enabled")) == 1);
            m.put("registeredAt", asLong(r.get("registered_at")));
            m.put("lastOnlineAt", asLong(r.get("last_online_at")));
            m.put("taskOk", asInt(r.get("task_ok")));
            m.put("taskFail", asInt(r.get("task_fail")));
            DeviceConn d = findDeviceByName(str(r.get("name")));
            m.put("runningNow", d == null ? 0 : d.running.get());
            out.add(m);
        }
        return out;
    }

    /** 启用/停用设备（停用立即断开其连接；拉取设备无连接，直接置离线以便删除） */
    public static void deviceSetEnabled(long id, boolean enabled) {
        Db.execute("UPDATE crawler_device SET enabled = ? WHERE id = ?", enabled ? 1 : 0, id);
        if (!enabled) {
            DeviceControlBroker.deviceDisabled(id);
            boolean hasConn = false;
            for (DeviceConn d : devices.values()) {
                if (d.deviceId == id) {
                    hasConn = true;
                    ws.close(d.connId, "设备已被停用");
                }
            }
            if (!hasConn) Db.execute("UPDATE crawler_device SET online = 0 WHERE id = ?", id);
        }
    }

    /** 删除设备记录（在线设备拒绝） */
    public static void deviceDelete(long id) {
        for (Map<String, Object> r : Db.query("SELECT name, online FROM crawler_device WHERE id = ?", id)) {
            if (asInt(r.get("online")) == 1) throw new ApiException("设备在线，请先停用（断开连接）后再删除");
            Db.execute("DELETE FROM crawler_device WHERE id = ?", id);
            return;
        }
        throw new ApiException("设备不存在：" + id);
    }

    /** WS 协议文档数据（/wsproto）：调度与限制数值取自本类实现常量，保证文档与行为不漂移 */
    public static Map<String, Object> engineFacts() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("wsPort", activeWsPort);
        m.put("tickSeconds", TICK_SECONDS);
        m.put("dispatchBatch", DISPATCH_BATCH);
        m.put("maxPerDevice", MAX_PER_DEVICE);
        m.put("helloTimeoutSec", HELLO_TIMEOUT_MS / 1000);
        m.put("maxLevel", MAX_LEVEL);
        m.put("defaultTimeoutSec", DEFAULT_TIMEOUT);
        m.put("nameMaxLen", NAME_MAX_LEN);
        m.put("typeMaxLen", TYPE_MAX_LEN);
        m.put("typesMax", TYPES_MAX);
        m.put("logKeepPerTask", LOG_KEEP);
        m.put("logBatchMax", LOG_BATCH_MAX);
        m.put("logLineMaxLen", LOG_LINE_MAX);
        m.put("statusMsgMaxLen", MSG_MAX_LEN);
        m.put("spawnNameMaxLen", SPAWN_NAME_MAX);
        m.put("spawnParamsMaxLen", SPAWN_PARAMS_MAX);
        // null 表示不设数量上限；保留字段名兼容既有协议事实消费者。
        m.put("spawnMaxPerParent", null);
        m.put("taskMaxTotal", null);
        m.put("minIntervalSec", MIN_INTERVAL_SEC);
        m.put("minTimeoutSec", MIN_TIMEOUT_SEC);
        return m;
    }

    // ---------------- 拉取模式（HTTP 轮询执行器，与 WS 推送共用调度语义） ----------------

    /** 拉取设备登记/心跳：首拉自动建档（同 hello 规则），停用设备拒绝；每次拉取/回报刷新在线状态 */
    private static void pullTouch(String deviceName, String username) {
        if (deviceName.isEmpty()) throw new ApiException("设备名不能为空");
        for (Map<String, Object> row : Db.query("SELECT id, enabled, username FROM crawler_device WHERE name = ?", deviceName)) {
            if (asInt(row.get("enabled")) == 0) throw new ApiException("设备已被停用，请联系管理员在设备管理中启用");
            if (!username.equals(str(row.get("username")))) {
                throw new ApiException(403, "设备名已绑定其他账号，请使用自己的设备名");
            }
        }
        long t = now();
        Db.execute("INSERT INTO crawler_device (name, username, types, ip, online, enabled, registered_at, last_online_at)"
                + " VALUES (?, ?, '', '', 1, 1, ?, ?) ON DUPLICATE KEY UPDATE"
                + " online = IF(username = VALUES(username), 1, online),"
                + " last_online_at = IF(username = VALUES(username), VALUES(last_online_at), last_online_at)",
                deviceName, username, t, t);
        if (!username.equals(str(Db.cell("SELECT username FROM crawler_device WHERE name = ?", deviceName)))) {
            throw new ApiException(403, "设备名已绑定其他账号，请使用自己的设备名");
        }
    }

    /** 拉取模式的设备名：显式参数优先，缺省用登录账号名（一机一号） */
    private static String pullDevice(String deviceParam, String username) {
        String device = safeName(deviceParam);
        return device.isEmpty() ? safeName(username) : device;
    }

    /** Must be checked again at the atomic claim boundary, including WS callers. */
    private static boolean deviceAllows(String deviceName, String bizCode) {
        return Db.cell("SELECT 1 FROM crawler_business_device bd"
                + " JOIN crawler_business b ON b.id = bd.business_id"
                + " JOIN crawler_device d ON d.id = bd.device_id"
                + " WHERE d.name = ? AND b.code = ? AND d.enabled = 1 AND b.enabled = 1 LIMIT 1",
                deviceName, bizCode) != null;
    }

    /** Check before collection reuse as well as ordinary claims; never grants account permissions. */
    public static boolean deviceReadyForTask(String username, long taskId, String deviceParam) {
        synchronized (AuthManager.class) {
            synchronized (Db.class) {
                List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_task WHERE id = ?", taskId);
                if (rows.isEmpty()) throw new ApiException("任务不存在：" + taskId);
                requireExecutor(rows.get(0), username);
                String device = pullDevice(deviceParam, username);
                pullTouch(device, username);
                return deviceAllows(device, str(rows.get(0).get("biz_code")))
                        && Db.cell("SELECT 1 FROM crawler_task WHERE device_name = ? AND status = 'running' LIMIT 1", device) == null;
            }
        }
    }

    /** Cheap registration/heartbeat; no task scan and no change to business bindings. */
    public static Map<String, Object> deviceHeartbeat(String username, String deviceParam) {
        String device = pullDevice(deviceParam, username);
        synchronized (AuthManager.class) { synchronized (Db.class) {
            if (AuthManager.findUser(username) == null) throw new ApiException(401, "账号不存在");
            pullTouch(device, username);
        } }
        return Map.of("device", device, "online", true);
    }

    /** Discovery is read-only after the short registration boundary; Pull rechecks all grants atomically. */
    public static Map<String, Object> deviceSync(String username, String deviceParam, long afterAt, long afterId) {
        String device = str(deviceHeartbeat(username, deviceParam).get("device"));
        List<String> codes = new ArrayList<>();
        List<Map<String, Object>> targets = new ArrayList<>();
        for (Map<String, Object> row : Db.query("SELECT b.code,cp.target_app FROM crawler_business_device bd"
                + " JOIN crawler_business b ON b.id = bd.business_id JOIN crawler_device d ON d.id = bd.device_id"
                + " LEFT JOIN crawler_collection_policy cp ON cp.biz_code = b.code"
                + " WHERE d.name = ? AND d.username = ? AND d.enabled = 1 AND b.enabled = 1 ORDER BY b.code", device, username)) {
            codes.add(str(row.get("code")));
            targets.add(Map.of("bizCode", str(row.get("code")), "targetApp", str(row.get("target_app"))));
        }
        List<Long> ids = new ArrayList<>();
        List<Map<String, Object>> hints = new ArrayList<>();
        List<Map<String, Object>> rows = List.of();
        if (!codes.isEmpty() && Db.cell("SELECT 1 FROM crawler_task WHERE device_name = ? AND status = 'running' LIMIT 1", device) == null) {
            rows = deviceCandidates(username, device, afterAt, afterId);
            Set<Long> ready = readyDependencies(rows);
            for (Map<String, Object> row : rows) {
                if (ready.contains(asLong(row.get("id")))) {
                    long taskId = asLong(row.get("id"));
                    ids.add(taskId);
                    // Discovery hints only: RuntimeConfig and Pull still recheck the
                    // current policy, bindings and task state before any execution.
                    hints.add(Map.of("taskId", taskId, "bizCode", str(row.get("biz_code")),
                            "targetApp", str(row.get("target_app"))));
                }
            }
        }
        boolean more = rows.size() == 100;
        Map<String, Object> last = rows.isEmpty() ? Map.of() : rows.get(rows.size() - 1);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("device", device);
        out.put("bizCodes", codes);
        out.put("bizTargets", targets);
        out.put("taskIds", ids);
        out.put("taskHints", hints);
        out.put("hasMore", more);
        out.put("afterAt", more ? asLong(last.get("next_run_at")) : 0L);
        out.put("afterId", more ? asLong(last.get("id")) : 0L);
        return out;
    }

    private static List<Map<String, Object>> deviceCandidates(String username, String device, long afterAt, long afterId) {
        // This join proves the same business execution grant as canExecuteTask, in a single SQL snapshot.
        return Db.query("SELECT t.id,t.params,t.next_run_at,t.biz_code,cp.target_app FROM crawler_task t"
                            + " JOIN crawler_business b ON b.code = t.biz_code AND b.enabled = 1"
                            + " JOIN crawler_business_device bd ON bd.business_id = b.id"
                            + " JOIN crawler_device d ON d.id = bd.device_id"
                            + " LEFT JOIN crawler_collection_policy cp ON cp.biz_code = t.biz_code"
                            + " WHERE d.name = ? AND d.username = ? AND d.enabled = 1 AND t.enabled = 1 AND t.status <> 'running'"
                            + " AND t.next_run_at <= ? AND (t.interval_seconds > 0 OR t.status = 'pending')"
                            + " AND (t.next_run_at > ? OR (t.next_run_at = ? AND t.id > ?))"
                            + " ORDER BY t.next_run_at, t.id LIMIT 100",
                            device, username, now(), afterAt, afterAt, afterId);
    }

    /** At most two dependency queries per page, regardless of repeated parent/source references. */
    private static Set<Long> readyDependencies(List<Map<String, Object>> rows) {
        Set<Long> ready = new HashSet<>(), parentIds = new HashSet<>();
        Map<Long, long[]> waiting = new HashMap<>();
        for (Map<String, Object> row : rows) {
            long taskId = asLong(row.get("id"));
            Map<String, Object> params;
            try { params = TaskParamSchema.executionParams(str(row.get("params"))); }
            catch (RuntimeException invalid) { continue; }
            if (!params.containsKey("_wait_task_id") && !params.containsKey("_wait_run_count")) { ready.add(taskId); continue; }
            Object id = params.get("_wait_task_id"), run = params.get("_wait_run_count");
            if (!(id instanceof Long || id instanceof Integer) || !(run instanceof Long || run instanceof Integer)
                    || asLong(id) <= 0 || asLong(run) <= 0 || asLong(id) == taskId) continue;
            waiting.put(taskId, new long[]{asLong(id), asLong(run)}); parentIds.add(asLong(id));
        }
        Map<Long, Map<String, Object>> parents = new HashMap<>();
        if (!parentIds.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(parentIds.size(), "?"));
            for (Map<String, Object> parent : Db.query("SELECT id,enabled,status,run_count FROM crawler_task WHERE id IN (" + placeholders + ")", parentIds.toArray()))
                parents.put(asLong(parent.get("id")), parent);
        }
        List<Map<String, Object>> fallback = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            long id = asLong(row.get("id")); long[] wait = waiting.get(id);
            if (wait == null) continue;
            Map<String, Object> parent = parents.get(wait[0]);
            if (parent != null && asInt(parent.get("enabled")) == 1 && "success".equals(str(parent.get("status")))
                    && asLong(parent.get("run_count")) >= wait[1]) ready.add(id);
            else fallback.add(row);
        }
        if (!fallback.isEmpty()) ready.addAll(collectionBatchDependency.apply(fallback));
        return ready;
    }

    public static List<Map<String, Object>> bizDevices(long businessId) {
        synchronized (Db.class) {
            requireBiz(businessId);
            return Db.query("SELECT d.id, d.name, d.username, d.enabled, d.online FROM crawler_business_device bd"
                    + " JOIN crawler_device d ON d.id = bd.device_id WHERE bd.business_id = ? ORDER BY d.name", businessId);
        }
    }

    public static void setBizDevices(long businessId, List<Long> deviceIds) {
        synchronized (Db.class) {
            requireBiz(businessId);
            for (long id : deviceIds) {
                if (Db.cell("SELECT id FROM crawler_device WHERE id = ?", id) == null)
                    throw new ApiException("设备不存在：" + id);
            }
            Db.txBegin();
            try {
                Db.execute("DELETE FROM crawler_business_device WHERE business_id = ?", businessId);
                for (long id : deviceIds) Db.execute(
                        "INSERT INTO crawler_business_device (business_id, device_id) VALUES (?, ?)", businessId, id);
                Db.txCommit();
            } catch (RuntimeException | Error failure) {
                try { Db.txRollback(); } catch (RuntimeException ignored) { }
                throw failure;
            }
        }
    }

    /**
     * HTTP 拉取：按编号认领任务。到期（pending 一次性 / 间隔到点）则原子认领并返回完整任务；
     * 未到期/被抢先返回 claimed=false 供礼貌轮询。首次拉取自动注册设备档，停用设备拒绝。
     */
    public static Map<String, Object> pullTask(String username, long taskId, String deviceParam) {
        if (!deviceReadyForTask(username, taskId, deviceParam))
            return Map.of("taskId", taskId, "claimed", false, "reason", "设备未绑定该业务、业务已停用或设备忙碌");
        String device = pullDevice(deviceParam, username);
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_task WHERE id = ?", taskId);
        if (rows.isEmpty()) throw new ApiException("任务不存在：" + taskId);
        Map<String, Object> row = rows.get(0);
        requireExecutor(row, username);
        pullTouch(device, username);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", taskId);
        if (asInt(row.get("enabled")) == 0) {
            out.put("claimed", false);
            out.put("reason", "任务已停用");
            out.put("status", str(row.get("status")));
            return out;
        }
        long t = now();
        if (!dependencyReady(row)) {
            out.put("claimed", false);
            out.put("reason", "等待上级任务成功完成");
            out.put("status", str(row.get("status")));
            return out;
        }
        boolean due = !"running".equals(str(row.get("status"))) && asLong(row.get("next_run_at")) <= t
                && (asLong(row.get("interval_seconds")) > 0 || "pending".equals(str(row.get("status"))));
        if (!due) {
            out.put("claimed", false);
            out.put("status", str(row.get("status")));
            out.put("nextRunAt", asLong(row.get("next_run_at")));
            out.put("intervalSeconds", asLong(row.get("interval_seconds")));
            return out;
        }
        if (!claimTask(taskId, device, asInt(row.get("run_count")))) {
            out.put("claimed", false);
            out.put("reason", "已被其他设备认领");
            out.put("status", "running");
            return out;
        }
        addLog(taskId, "拉取执行：设备 " + device + "（第 " + (asInt(row.get("run_count")) + 1) + " 次）");
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("taskId", taskId);
        task.put("name", str(row.get("name")));
        task.put("bizCode", str(row.get("biz_code")));
        task.put("level", asInt(row.get("level")));
        task.put("parentTaskId", asLong(row.get("parent_id")));
        task.put("timeoutSeconds", asInt(row.get("timeout_seconds")));
        task.put("progressWsPort", activeWsPort);
        task.put("params", TaskParamSchema.payloadParams(str(row.get("params"))));
        out.put("claimed", true);
        out.put("task", task);
        return out;
    }

    /** HTTP 拉取：默认只列可执行子任务；递归模式额外返回有可执行后代的一级节点。 */
    public static List<Map<String, Object>> childTasks(String username, long parentTaskId) {
        return childTasks(username, parentTaskId, false);
    }

    public static List<Map<String, Object>> childTasks(String username, long parentTaskId,
                                                       boolean includeAncestors) {
        return (List<Map<String, Object>>) childTaskPage(username, parentTaskId, includeAncestors, 0, 100).get("items");
    }

    public static Map<String, Object> childTaskPage(String username, long parentTaskId,
                                                   boolean includeAncestors, long afterId, int limit) {
        if (afterId < 0 || limit < 1 || limit > 100) throw new ApiException("分页参数超出范围");
        synchronized (AuthManager.class) { synchronized (Db.class) {
            List<Map<String, Object>> parents = Db.query("SELECT * FROM crawler_task WHERE id = ?", parentTaskId);
            if (parents.isEmpty()) throw new ApiException("任务不存在：" + parentTaskId);
            requireExecutor(parents.get(0), username);
            String eligible = "(t.enabled = 1 AND t.status <> 'running'"
                    + " AND (t.interval_seconds > 0 OR t.status = 'pending'))";
            String descendants = includeAncestors
                    ? " OR (t.level = 1 AND t.enabled = 1 AND EXISTS (SELECT 1 FROM crawler_task c"
                        + " WHERE c.parent_id = t.id AND c.enabled = 1 AND c.status <> 'running'"
                        + " AND (c.interval_seconds > 0 OR c.status = 'pending')))"
                    : "";
            List<Map<String, Object>> out = new ArrayList<>();
            List<Map<String, Object>> rows = Db.query(
                    "SELECT t.id, t.name, t.biz_code, t.level, t.parent_id, t.params, t.submitter, t.status,"
                            + " t.next_run_at, t.timeout_seconds, t.interval_seconds"
                            + " FROM crawler_task t WHERE t.parent_id = ? AND (" + eligible + descendants
                            + ") AND t.id > ? ORDER BY t.id LIMIT ?", parentTaskId, afterId, limit + 1);
            boolean more = rows.size() > limit;
            long cursor = afterId;
            for (Map<String, Object> r : rows.subList(0, Math.min(rows.size(), limit))) {
                cursor = asLong(r.get("id"));
                if (!canExecute(r, username)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("taskId", asLong(r.get("id")));
                m.put("name", str(r.get("name")));
                m.put("bizCode", str(r.get("biz_code")));
                m.put("level", asInt(r.get("level")));
                m.put("status", str(r.get("status")));
                m.put("nextRunAt", asLong(r.get("next_run_at")));
                m.put("timeoutSeconds", asInt(r.get("timeout_seconds")));
                m.put("intervalSeconds", asLong(r.get("interval_seconds")));
                m.put("params", TaskParamSchema.payloadParams(str(r.get("params"))));
                out.add(m);
            }
            return Map.of("items", out, "nextCursor", cursor, "hasMore", more);
        } }
    }

    /** HTTP 回报结算（与 WS status 同规则：校验设备名防串报、条件更新、间隔任务重排、迟到回报忽略） */
    public static void reportTask(String deviceParam, String username, long taskId, String status, String message, int runCount) {
        synchronized (AuthManager.class) { synchronized (Db.class) {
        String device = pullDevice(deviceParam, username);
        Map<String,Object> assigned = requireAssignedTask(username, device, taskId, runCount);
        if ("success".equals(status) && "running".equals(assigned.get("status")))
            requireActiveAssignment(assigned, username, device);
        settleTask(device, taskId, status, message, runCount);
        } }
    }

    /** HTTP 追加运行日志（linesJson 为 JSON 数组串；与 WS log 同规则：单条≤2000 字、单次≤100 条、只认自己名下任务） */
    public static void appendLogLines(String deviceParam, String username, long taskId, String linesJson, int runCount) {
        Object lines;
        try {
            lines = Json.read(linesJson);
        } catch (Exception e) {
            throw new ApiException("lines 不是合法 JSON 数组");
        }
        if (!(lines instanceof List<?> l) || l.isEmpty()) throw new ApiException("lines 须为非空 JSON 数组");
        String device = pullDevice(deviceParam, username);
        synchronized (AuthManager.class) { synchronized (Db.class) {
        requireAssignedTask(username, device, taskId, runCount);
        appendLog(device, taskId, lines);
        } }
    }

    /** Upgrade existing databases before accepting requests; fresh tables already contain this column. */
    private static void ensureBusinessParamSchema() {
        String exists = "SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE()"
                + " AND table_name = 'crawler_business' AND column_name = 'param_schema'";
        if (Db.cell(exists) != null) return;
        try {
            Db.execute("ALTER TABLE crawler_business ADD COLUMN param_schema MEDIUMTEXT NULL");
        } catch (RuntimeException failure) {
            // Another server using this database can finish the same migration concurrently.
            if (Db.cell(exists) == null) throw failure;
        }
    }

    /** 业务目录（含在用任务数） */
    public static List<Map<String, Object>> bizList() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : Db.query("SELECT b.*, (SELECT COUNT(*) FROM crawler_task t WHERE t.biz_code = b.code) AS task_count"
                + " FROM crawler_business b ORDER BY b.id")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", asLong(r.get("id")));
            m.put("code", str(r.get("code")));
            m.put("name", str(r.get("name")));
            m.put("descr", str(r.get("descr")));
            m.put("defaultParams", str(r.get("default_params")));
            TaskParamSchema schema = TaskParamSchema.read(str(r.get("param_schema")));
            m.put("paramSchema", schema == null ? null : schema.json());
            m.put("enabled", asInt(r.get("enabled")) == 1);
            m.put("createdAt", asLong(r.get("created_at")));
            m.put("taskCount", asInt(r.get("task_count")));
            out.add(m);
        }
        return out;
    }

    /** 新增/编辑业务（id=0 新增） */
    public static void bizSave(long id, String code, String name, String descr, String defaultParams, boolean enabled) {
        bizSave(id, code, name, descr, defaultParams, enabled, null);
    }

    public static void bizSave(long id, String code, String name, String descr, String defaultParams, boolean enabled, String paramSchema) {
        TaskParamSchema schema = TaskParamSchema.read(paramSchema);
        String schemaJson = schema == null ? null : schema.storageJson();
        code = cut(code, 64).trim();
        name = cut(name, 64).trim();
        if (!code.matches("[A-Za-z0-9_\\-]{2,64}")) throw new ApiException("业务编码需为 2-64 位字母/数字/下划线/横线");
        if (name.isEmpty()) throw new ApiException("业务名称不能为空");
        defaultParams = defaultParams == null ? "" : defaultParams.trim();
        if (!defaultParams.isEmpty()) {
            try {
                Json.readMap(defaultParams);
            } catch (Exception e) {
                throw new ApiException("默认参数不是合法的 JSON 对象");
            }
        }
        descr = cut(descr, 255);
        if (id > 0) {
            Map<String, Object> cur = requireBiz(id);
            // 已被任务引用的业务禁止改编码（前端禁了输入框，API 层同样拦）：改码会让旧任务的业务引用悬空
            if (!code.equals(str(cur.get("code")))) {
                Object used = Db.cell("SELECT COUNT(*) FROM crawler_task WHERE biz_code = ?", str(cur.get("code")));
                if (asLong(used) > 0) {
                    throw new ApiException("业务已被 " + asLong(used) + " 个任务引用，不能修改编码（可停用后按新编码新建）");
                }
            }
            for (Map<String, Object> r : Db.query("SELECT id FROM crawler_business WHERE code = ? AND id <> ?", code, id)) {
                throw new ApiException("业务编码已存在：" + code);
            }
            Db.execute("UPDATE crawler_business SET code = ?, name = ?, descr = ?, default_params = ?, enabled = ?,"
                            + " param_schema = CASE WHEN ? = 1 THEN ? ELSE param_schema END WHERE id = ?",
                    code, name, descr, defaultParams, enabled ? 1 : 0, paramSchema == null ? 0 : 1, schemaJson, id);
        } else {
            for (Map<String, Object> r : Db.query("SELECT id FROM crawler_business WHERE code = ?", code)) {
                throw new ApiException("业务编码已存在：" + code);
            }
            Db.execute("INSERT INTO crawler_business (code, name, descr, default_params, enabled, created_at, param_schema) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    code, name, descr, defaultParams, enabled ? 1 : 0, now(), schemaJson);
        }
    }

    /** 删除业务（有任务引用时拒绝） */
    public static void bizDelete(long id) {
        Map<String, Object> biz = requireBiz(id);
        for (Map<String, Object> r : Db.query("SELECT COUNT(*) AS c FROM crawler_task WHERE biz_code = ?", str(biz.get("code")))) {
            if (asInt(r.get("c")) > 0) throw new ApiException("业务已被任务使用，不能删除（可改为停用）");
        }
        Db.execute("DELETE FROM crawler_business WHERE id = ?", id);
    }

    /**
     * 提交任务。level：0 跟任务（可设间隔周期跑）、1/2 下级任务（必须指定上级，且上级 level 相邻）。
     * params 留空时自动带上业务的默认参数。返回新任务 id。
     */
    public static long taskSubmit(String username, boolean isAdmin, String name, String bizCode,
                                  int level, long parentId, String params, long intervalSeconds, long timeoutSeconds) {
        name = cut(name, 128).trim();
        if (name.isEmpty()) throw new ApiException("任务名称不能为空");
        if (level < LEVEL_TRACK || level > MAX_LEVEL) throw new ApiException("任务级别需为 0（跟任务）/1（一级）/2（二级）");
        List<Map<String, Object>> bizs = Db.query("SELECT * FROM crawler_business WHERE code = ?", cut(bizCode, 64));
        if (bizs.isEmpty()) throw new ApiException("业务不存在：" + bizCode + "（先在业务管理中创建）");
        Map<String, Object> biz = bizs.get(0);
        if (asInt(biz.get("enabled")) == 0) throw new ApiException("业务已停用：" + bizCode);
        if (level == LEVEL_TRACK) {
            parentId = 0;
        } else {
            if (parentId <= 0) throw new ApiException(levelName(level) + "必须指定上级任务");
            List<Map<String, Object>> parents = Db.query("SELECT * FROM crawler_task WHERE id = ?", parentId);
            if (parents.isEmpty()) throw new ApiException("上级任务不存在：" + parentId);
            Map<String, Object> parent = parents.get(0);
            if (asInt(parent.get("level")) != level - 1) {
                throw new ApiException(levelName(level) + "的上级必须是" + levelName(level - 1)
                        + "（所选任务为" + levelName(asInt(parent.get("level"))) + "）");
            }
            if (!isAdmin && !username.equals(str(parent.get("submitter")))) {
                throw new ApiException(403, "只能在自己的任务下创建下级任务");
            }
        }
        String paramsJson = TaskParamSchema.resolve(biz, level, params, true);
        if (intervalSeconds < 0 || (intervalSeconds > 0 && intervalSeconds < 10)) {
            throw new ApiException("执行间隔需为 0（一次性）或不小于 10 秒");
        }
        if (timeoutSeconds <= 0) timeoutSeconds = DEFAULT_TIMEOUT;
        if (timeoutSeconds < 10 || timeoutSeconds > 86400) throw new ApiException("超时需在 10 ~ 86400 秒之间");
        long now = now();
        Map<String, Object> r = Db.execute(
                "INSERT INTO crawler_task (name, biz_code, level, parent_id, params, submitter, interval_seconds,"
                        + " timeout_seconds, enabled, status, created_at, next_run_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, 'pending', ?, ?)",
                name, str(biz.get("code")), level, parentId, paramsJson, username, intervalSeconds, timeoutSeconds, now, now);
        return asLong(r.get("insertId"));
    }

    /** 管理员设置某任务的执行账号；授权自动覆盖该任务的下级任务。空列表表示撤销直接授权。 */
    public static void setExecutors(long taskId, List<String> usernames) {
        synchronized (AuthManager.class) {
            requireTask(taskId, "", true);
            Set<String> unique = new HashSet<>();
            for (String value : usernames) {
                String username = value == null ? "" : value.trim();
                if (username.isEmpty()) continue;
                if (AuthManager.findUser(username) == null) throw new ApiException("用户不存在：" + username);
                unique.add(username);
            }
            synchronized (Db.class) {
                Db.txBegin();
                try {
                    Db.execute("DELETE FROM crawler_task_executor WHERE task_id = ?", taskId);
                    for (String username : unique) {
                        Db.execute("INSERT INTO crawler_task_executor (task_id, username) VALUES (?, ?)", taskId, username);
                    }
                    Db.txCommit();
                } catch (RuntimeException e) {
                    try {
                        Db.txRollback();
                    } catch (RuntimeException rollbackError) {
                        e.addSuppressed(rollbackError);
                    }
                    throw e;
                }
            }
        }
    }

    /** 仅返回任务本身的直接授权；上级任务授权由执行时自动继承。 */
    public static List<String> executorList(long taskId) {
        requireTask(taskId, "", true);
        List<String> out = new ArrayList<>();
        for (Map<String, Object> row : Db.query(
                "SELECT username FROM crawler_task_executor WHERE task_id = ? ORDER BY username", taskId)) {
            out.add(str(row.get("username")));
        }
        return out;
    }

    /**
     * 兼容数组任务列表（id 倒序，每次最多100条）。管理界面使用 Task.Page。
     * level=-1 不过滤，parentId=0 不过滤，status 空不过滤。
     */
    public static List<Map<String, Object>> taskList(String username, boolean isAdmin, int level, String status,
                                                     long parentId, boolean mine) {
        return taskList(username, isAdmin, level, status, parentId, mine, 0, 100);
    }

    public static List<Map<String, Object>> taskList(String username, boolean isAdmin, int level, String status,
                                                     long parentId, boolean mine, long beforeId, int limit) {
        if (beforeId < 0 || limit < 1 || limit > 100) throw new ApiException("分页参数超出范围");
        StringBuilder sql = new StringBuilder(
                "SELECT t.*, (SELECT COUNT(*) FROM crawler_task c WHERE c.parent_id = t.id) AS child_count"
                        + " FROM crawler_task t WHERE 1=1");
        List<Object> ps = new ArrayList<>();
        if (!isAdmin || mine) {
            sql.append(" AND t.submitter = ?");
            ps.add(username);
        }
        if (level >= LEVEL_TRACK && level <= MAX_LEVEL) {
            sql.append(" AND t.level = ?");
            ps.add(level);
        }
        status = status == null ? "" : status.trim();
        if (!status.isEmpty()) {
            sql.append(" AND t.status = ?");
            ps.add(status);
        }
        if (parentId > 0) {
            sql.append(" AND t.parent_id = ?");
            ps.add(parentId);
        }
        if (beforeId > 0) { sql.append(" AND t.id < ?"); ps.add(beforeId); }
        sql.append(" ORDER BY t.id DESC LIMIT ?"); ps.add(limit);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : Db.query(sql.toString(), ps.toArray())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", asLong(r.get("id")));
            m.put("name", str(r.get("name")));
            m.put("bizCode", str(r.get("biz_code")));
            m.put("level", asInt(r.get("level")));
            m.put("parentId", asLong(r.get("parent_id")));
            m.put("params", str(r.get("params")));
            m.put("submitter", str(r.get("submitter")));
            m.put("intervalSeconds", asLong(r.get("interval_seconds")));
            m.put("timeoutSeconds", asLong(r.get("timeout_seconds")));
            m.put("enabled", asInt(r.get("enabled")) == 1);
            m.put("status", str(r.get("status")));
            m.put("deviceName", str(r.get("device_name")));
            m.put("lastStatus", str(r.get("last_status")));
            m.put("lastMessage", str(r.get("last_message")));
            m.put("lastFinishAt", asLong(r.get("last_finish_at")));
            m.put("runCount", asInt(r.get("run_count")));
            m.put("createdAt", asLong(r.get("created_at")));
            m.put("nextRunAt", asLong(r.get("next_run_at")));
            m.put("lastRunAt", asLong(r.get("last_run_at")));
            m.put("childCount", asInt(r.get("child_count")));
            out.add(m);
        }
        return out;
    }

    /** 兼容内部旧调用；任务日志按行号正序返回。 */
    public static List<Map<String, Object>> taskLog(String username, boolean isAdmin, long taskId, int limit) {
        return taskLog(username, isAdmin, taskId, limit, 0, 0);
    }

    public static List<Map<String, Object>> taskLog(String username, boolean isAdmin, long taskId, int limit,
                                                      long afterId, long beforeId) {
        requireTask(taskId, username, isAdmin);
        if (afterId < 0 || beforeId < 0 || (afterId > 0 && beforeId > 0))
            throw new ApiException("afterId 和 beforeId 只能传入一个非负行号");
        if (limit <= 0) limit = 500;
        limit = Math.min(limit, LOG_KEEP);
        String range = afterId > 0 ? " AND id > ?" : beforeId > 0 ? " AND id < ?" : "";
        List<Object> params = new ArrayList<>(); params.add(taskId);
        if (afterId > 0 || beforeId > 0) params.add(afterId > 0 ? afterId : beforeId);
        params.add(limit);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : Db.query("SELECT * FROM (SELECT id, line, created_at FROM crawler_task_log"
                + " WHERE task_id = ?" + range + " ORDER BY id " + (afterId > 0 ? "ASC" : "DESC")
                + " LIMIT ?) t ORDER BY id", params.toArray())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", asLong(r.get("id")));
            m.put("line", str(r.get("line")));
            m.put("createdAt", asLong(r.get("created_at")));
            out.add(m);
        }
        return out;
    }

    /** 立即执行一次（执行中拒绝；暂停中的任务会一并恢复调度；不影响间隔配置） */
    public static void taskRun(long id, String username, boolean isAdmin) {
        Map<String, Object> t = requireTask(id, username, isAdmin);
        if ("running".equals(str(t.get("status")))) {
            throw new ApiException("任务正在执行中，不能立即执行（等本轮结束）");
        }
        Db.execute("UPDATE crawler_task SET status = 'pending', enabled = 1, next_run_at = ? WHERE id = ?"
                + " AND status <> 'running'", now(), id);
    }

    public static void taskPause(long id, String username, boolean isAdmin) {
        requireTask(id, username, isAdmin);
        Db.execute("UPDATE crawler_task SET enabled = 0 WHERE id = ?", id);
    }

    public static void taskResume(long id, String username, boolean isAdmin) {
        requireTask(id, username, isAdmin);
        Db.execute("UPDATE crawler_task SET enabled = 1 WHERE id = ?", id);
    }

    /**
     * 编辑任务：名称/参数/执行间隔/超时（传了才改；resetParams=true 时清空参数恢复为业务默认）。
     * 间隔有变化且任务不在执行中时，从现在起按新间隔重排 next_run_at（正在执行的不动，
     * 本轮结束回报时自然按新间隔排下一轮）。
     */
    public static void taskUpdate(long id, String username, boolean isAdmin, String name, String params,
                                  boolean resetParams, Long intervalSeconds, Long timeoutSeconds) {
        synchronized (Db.class) {
            updateTaskFields(id, username, isAdmin, name, params, resetParams, intervalSeconds, timeoutSeconds);
        }
    }

    private static void updateTaskFields(long id, String username, boolean isAdmin, String name, String params,
                                         boolean resetParams, Long intervalSeconds, Long timeoutSeconds) {
        Map<String, Object> t = requireTask(id, username, isAdmin);
        if (name == null && params == null && !resetParams && intervalSeconds == null && timeoutSeconds == null) {
            throw new ApiException("没有要修改的内容（名称/参数/执行间隔/超时至少传一项）");
        }
        String newName = null;
        if (name != null) {
            newName = cut(name, 128).trim();
            if (newName.isEmpty()) throw new ApiException("任务名称不能为空");
        }
        if (intervalSeconds != null && (intervalSeconds < 0 || (intervalSeconds > 0 && intervalSeconds < 10))) {
            throw new ApiException("执行间隔需为 0（一次性）或不小于 10 秒");
        }
        if (timeoutSeconds != null) {
            if (timeoutSeconds <= 0) timeoutSeconds = (long) DEFAULT_TIMEOUT;
            if (timeoutSeconds < 10 || timeoutSeconds > 86400) throw new ApiException("超时需在 10 ~ 86400 秒之间");
        }
        String newParams = null;
        if (resetParams || params != null) {
            List<Map<String, Object>> bizs = Db.query("SELECT * FROM crawler_business WHERE code = ?", str(t.get("biz_code")));
            newParams = TaskParamSchema.resolve(bizs.isEmpty() ? Map.of() : bizs.get(0), asInt(t.get("level")),
                    resetParams ? null : params, resetParams);
        }
        boolean running = "running".equals(str(t.get("status")));
        boolean intervalChanged = intervalSeconds != null && asLong(t.get("interval_seconds")) != intervalSeconds;
        List<String> sets = new ArrayList<>();
        List<Object> ps = new ArrayList<>();
        if (newName != null) { sets.add("name = ?"); ps.add(newName); }
        if (newParams != null) { sets.add("params = ?"); ps.add(newParams); }
        if (intervalSeconds != null) { sets.add("interval_seconds = ?"); ps.add(intervalSeconds); }
        if (timeoutSeconds != null) { sets.add("timeout_seconds = ?"); ps.add(timeoutSeconds); }
        if (intervalChanged && !running && intervalSeconds > 0) {
            sets.add("next_run_at = ?");
            ps.add(now() + intervalSeconds);
        }
        ps.add(id);
        Db.execute("UPDATE crawler_task SET " + String.join(", ", sets) + " WHERE id = ?", ps.toArray());
    }

    /** 删除任务及其日志（执行中/有下级任务时拒绝） */
    public static void taskDelete(long id, String username, boolean isAdmin) {
        synchronized (AuthManager.class) { synchronized (Db.class) {
        Db.txBegin();
        try {
        Map<String, Object> t = requireTask(id, username, isAdmin);
        if ("running".equals(str(t.get("status")))) {
            throw new ApiException("任务正在执行中，不能删除（等本轮结束或超时判定后）");
        }
        if (asInt(t.get("child_count")) > 0) throw new ApiException("存在下级任务，请先删除下级任务");
        Db.execute("DELETE FROM crawler_task_log WHERE task_id = ?", id);
        Db.execute("DELETE FROM crawler_task WHERE id = ?", id);
        Db.txCommit();
        } catch (RuntimeException | Error failure) {
            try { Db.txRollback(); } catch (RuntimeException ignored) { }
            throw failure;
        }
        } }
    }

    // ---------------- 内部工具 ----------------

    /** 校验任务存在与属主权限，返回带 childCount 的行 */
    private static Map<String, Object> requireTask(long id, String username, boolean isAdmin) {
        List<Map<String, Object>> rows = Db.query(
                "SELECT t.*, (SELECT COUNT(*) FROM crawler_task c WHERE c.parent_id = t.id) AS child_count"
                        + " FROM crawler_task t WHERE t.id = ?", id);
        if (rows.isEmpty()) throw new ApiException("任务不存在：" + id);
        Map<String, Object> t = rows.get(0);
        if (!isAdmin && !username.equals(str(t.get("submitter")))) {
            throw new ApiException(403, "只能操作自己提交的任务");
        }
        return t;
    }

    /** Binding grants are dynamic and scoped to the task's own business; never inherited by another business. */
    public static boolean businessExecutionGrant(String username, String bizCode) {
        return Db.cell("SELECT 1 FROM crawler_business_device bd"
                + " JOIN crawler_business b ON b.id = bd.business_id"
                + " JOIN crawler_device d ON d.id = bd.device_id"
                + " WHERE d.username = ? AND b.code = ? AND d.enabled = 1 AND b.enabled = 1 LIMIT 1",
                username, bizCode) != null;
    }

    /** Shared execution authorization; task management remains owner/admin-only. */
    public static boolean canExecuteTask(Map<String, Object> task, String username) {
        if (username == null) return false;
        AuthManager.User user = AuthManager.findUser(username);
        if (user == null) return false;
        if (username.equals(str(task.get("submitter")))) return true;
        if (AuthManager.ADMIN_GROUP.equals(user.group)) return true;
        if (businessExecutionGrant(username, str(task.get("biz_code")))) return true;
        // Unbinding/stopping a business must not revoke reports for an already assigned run.
        if ("running".equals(str(task.get("status"))) && Db.cell(
                "SELECT 1 FROM crawler_device WHERE name = ? AND username = ? LIMIT 1",
                str(task.get("device_name")), username) != null) return true;
        return hasExplicitExecutionGrant(task, username);
    }

    private static boolean canExecute(Map<String, Object> task, String username) {
        return canExecuteTask(task, username);
    }

    private static boolean hasExplicitExecutionGrant(Map<String, Object> task, String username) {
        long id = asLong(task.get("id"));
        long parentId = asLong(task.get("parent_id"));
        for (int depth = 0; depth <= MAX_LEVEL && id > 0; depth++) {
            if (Db.cell("SELECT 1 FROM crawler_task_executor WHERE task_id = ? AND username = ? LIMIT 1",
                    id, username) != null) return true;
            id = parentId;
            if (id > 0) {
                Object next = Db.cell("SELECT parent_id FROM crawler_task WHERE id = ?", id);
                if (next == null) break;
                parentId = asLong(next);
            }
        }
        return false;
    }

    private static void requireExecutor(Map<String, Object> task, String username) {
        if (!canExecute(task, username)) throw new ApiException(403, "未获授权执行此任务");
    }

    static Map<String, Object> requireAssignedTask(String username, String deviceName, long taskId, int runCount) {
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_task WHERE id = ?", taskId);
        if (rows.isEmpty()) throw new ApiException("任务不存在：" + taskId);
        Map<String, Object> task = rows.get(0);
        if (runCount <= 0 || asInt(task.get("run_count")) != runCount)
            throw new ApiException(409, "任务执行轮次已变化或缺少runCount，请更新执行器");
        requireExecutor(task, username);
        String owner = str(Db.cell("SELECT username FROM crawler_device WHERE name = ?", deviceName));
        if (!username.equals(owner) || !deviceName.equals(str(task.get("device_name")))) {
            throw new ApiException(403, "任务未分配给当前账号的设备");
        }
        return task;
    }

    /** Pause only stops future claims; an enabled device may finish its current valid run. */
    private static void requireActiveAssignment(Map<String, Object> task, String username, String deviceName) {
        if (!"running".equals(str(task.get("status")))) throw new ApiException(409, "任务已停止");
        Object enabled = Db.cell("SELECT enabled FROM crawler_device WHERE name = ? AND username = ?", deviceName, username);
        if (asLong(enabled) != 1) throw new ApiException(403, "设备已停用");
        if (!TaskProgressMonitor.deadlineValid(task)) throw new ApiException(409, "当前任务轮次已超时");
    }

    private static Map<String, Object> requireBiz(long id) {
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_business WHERE id = ?", id);
        if (rows.isEmpty()) throw new ApiException("业务不存在：" + id);
        return rows.get(0);
    }

    private static DeviceConn findDeviceByName(String name) {
        for (DeviceConn d : devices.values()) {
            if (d.name.equals(name)) return d;
        }
        return null;
    }

    private static void addLog(long taskId, String line) {
        Db.execute("INSERT INTO crawler_task_log (task_id, line, created_at) VALUES (?, ?, ?)",
                taskId, cut(line, 2000), now());
        pruneLogs(taskId);
    }

    static void progressLog(long taskId, String line) { addLog(taskId, line); }

    /** 每任务只保留最近 LOG_KEEP 行 */
    private static void pruneLogs(long taskId) {
        Db.execute("DELETE FROM crawler_task_log WHERE task_id = ? AND id <"
                        + " (SELECT min_id FROM (SELECT id AS min_id FROM crawler_task_log WHERE task_id = ?"
                        + " ORDER BY id DESC LIMIT 1 OFFSET ?) x)",
                taskId, taskId, LOG_KEEP - 1);
    }

    /** 任务级别中文名（进日志与报错文案） */
    public static String levelName(int level) {
        return switch (level) {
            case LEVEL_TRACK -> "跟任务";
            case LEVEL_1 -> "1级任务";
            case LEVEL_2 -> "2级任务";
            default -> "未知级别(" + level + ")";
        };
    }

    private static long now() {
        return System.currentTimeMillis() / 1000;
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static long asLong(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    private static int asInt(Object o) {
        return (int) asLong(o);
    }
}
