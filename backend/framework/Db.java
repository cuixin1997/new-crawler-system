package framework;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据库访问门面（零依赖 MySQL，单连接复用 + 断线自动重连，全方法加锁线程安全）。
 *
 * 配置：backend/data/db.json（模板见 data/db.example.json，含密码不入库；改完调用 Database.Reload 或重启生效）：
 * <pre>{ "host": "127.0.0.1", "port": 3306, "user": "root", "password": "xx", "database": "xx", "timeoutSeconds": 120 }</pre>
 *
 * 业务接口里的用法（静态调用；任何语句都走预处理参数绑定，等价 JDBC PreparedStatement，防注入）：
 * <pre>
 * List&lt;Map&lt;String,Object&gt;&gt; rows = Db.query("SELECT * FROM task WHERE status = ?", "done");
 * Map&lt;String,Object&gt; r = Db.execute("INSERT INTO task(name) VALUES(?)", "t1"); // {affectedRows, insertId}
 * Object cnt = Db.cell("SELECT COUNT(*) FROM task");
 * </pre>
 */
public final class Db {

    private static final Path CFG_FILE = Path.of("data", "db.json");
    private static final long IDLE_PING_MS = 60_000;

    private static MySql conn;
    private static long lastUsed;
    private static Map<String, Object> cfg;

    private Db() {
    }

    /** 是否已配置（data/db.json 存在且 host/user/database 齐全） */
    public static synchronized boolean enabled() {
        return loadCfg() != null;
    }

    /** 连接信息（不含密码） */
    public static synchronized Map<String, Object> info() {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> c = loadCfg();
        m.put("configured", c != null);
        if (c != null) {
            m.put("host", c.get("host"));
            m.put("port", c.get("port"));
            m.put("user", c.get("user"));
            m.put("database", c.get("database"));
        }
        return m;
    }

    /** SELECT/SHOW/DESC：返回结果集（List&lt;LinkedHashMap&gt;，按列名取值；无结果集的语句报 400） */
    public static List<Map<String, Object>> query(String sql, Object... params) {
        MySql.Result r = run(sql, params);
        if (!r.isQuery()) throw new ApiException(400, "该语句没有返回结果集，请用 Db.execute");
        return r.maps();
    }

    /** INSERT/UPDATE/DELETE/DDL：返回 {affectedRows, insertId} */
    public static Map<String, Object> execute(String sql, Object... params) {
        MySql.Result r = run(sql, params);
        if (r.isQuery()) throw new ApiException(400, "该语句返回了结果集，请用 Db.query");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("affectedRows", r.affectedRows);
        m.put("insertId", r.insertId);
        return m;
    }

    /** 第一行第一列（COUNT/SUM 等单值查询；无结果返回 null） */
    public static Object cell(String sql, Object... params) {
        MySql.Result r = run(sql, params);
        return r.rows.isEmpty() || r.cols.isEmpty() ? null : r.rows.get(0)[0];
    }

    /**
     * 底层执行：SQL 模板 + 绑定参数（全部走 COM_STMT 预处理），查询/更新通吃。
     * 网络故障会自动重连并重试一次；注意非幂等语句（如 INSERT）在"已到达服务器但响应丢失"的
     * 极端场景下可能被执行两次，对重复敏感的业务请用唯一键约束兜底。
     * 例外：事务进行中的连接故障不重试（防语句脱离事务自动提交），由上层走回滚。
     *
     * 加锁：单连接上两条语句的收发绝对不允许交叉（协议流会错乱且无法恢复），
     * 故本方法必须串行——query/execute/cell 全部经由它，此处加锁即覆盖全部语句执行。
     */
    public static synchronized MySql.Result run(String sql, Object... params) {
        MySql c = connection();
        try {
            MySql.Result r = runStmt(c, sql, params);
            lastUsed = System.currentTimeMillis();
            return r;
        } catch (IOException e) { // 连接级故障：重连一次重试（SQL 语法/约束错误是 SqlException，不会走到这）
            close();
            if (inTx) {
                throw new ApiException(500, "数据库连接在事务中中断，本次事务将整体回滚：" + e.getMessage());
            }
            MySql c2 = connection();
            try {
                MySql.Result r = runStmt(c2, sql, params);
                lastUsed = System.currentTimeMillis();
                return r;
            } catch (IOException e2) {
                close();
                throw new ApiException(500, "数据库操作失败（已重连重试）：" + e2.getMessage());
            }
        }
    }

    /** 连接检测：{ok, serverVersion, latencyMs, ...连接信息} */
    public static synchronized Map<String, Object> ping() {
        long t0 = System.currentTimeMillis();
        MySql c = connection();
        try {
            c.ping();
        } catch (IOException e) {
            close();
            c = connection();
            try {
                c.ping();
            } catch (IOException e2) {
                throw new ApiException(500, "数据库 ping 失败：" + e2.getMessage());
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("serverVersion", c.serverVersion());
        m.put("latencyMs", System.currentTimeMillis() - t0);
        m.putAll(info());
        return m;
    }

    /** 丢弃连接与已加载配置（修改 db.json 后调用，下次访问按新配置重连） */
    public static synchronized void reload() {
        close();
        cfg = null;
    }

    // ---------------- 事务控制（仅框架内部全量写回使用） ----------------

    /** 事务进行中标志：事务内的连接故障不重试——重跑会让语句脱离事务自动提交，造成部分提交 */
    private static boolean inTx;

    /** 事务开始；事务期间调用方必须持有 Db.class 锁，防止其他请求的语句混进同一事务 */
    public static void txBegin() {
        txFixed("START TRANSACTION");
        inTx = true;
    }

    public static void txCommit() {
        try {
            txFixed("COMMIT");
        } finally {
            inTx = false;
        }
    }

    public static void txRollback() {
        try {
            txFixed("ROLLBACK");
        } finally {
            inTx = false;
        }
    }

    private static void txFixed(String fixed) {
        MySql c = connection();
        try {
            c.txControl(fixed);
        } catch (IOException e) {
            close(); // 事务控制失败：连接已不可信，直接丢弃不重试（服务端断连自动回滚未提交事务）
            throw new ApiException(500, "数据库事务控制失败（" + fixed + "）：" + e.getMessage());
        }
    }

    public static synchronized void close() {
        if (conn != null) {
            conn.close();
            conn = null;
        }
    }

    private static MySql.Result runStmt(MySql c, String sql, Object[] params) throws IOException {
        try (MySql.Stmt st = c.prepare(sql)) {
            return c.execute(st, params == null ? new Object[0] : params);
        }
    }

    private static MySql connection() {
        Map<String, Object> c = loadCfg();
        if (c == null) {
            throw new ApiException(500, "数据库未配置：请创建 backend/data/db.json（模板见 data/db.example.json），改完调用 Database.Reload 或重启服务");
        }
        if (conn != null && System.currentTimeMillis() - lastUsed > IDLE_PING_MS) {
            try {
                conn.ping(); // 空闲较久先探活，避免拿死连接执行到一半失败
            } catch (IOException e) {
                close();
            }
        }
        if (conn == null) {
            String host = str(c.get("host"));
            long port = asLong(c.get("port"), 3306);
            String user = str(c.get("user"));
            String pass = str(c.get("password"));
            String db = str(c.get("database"));
            long timeoutSec = asLong(c.get("timeoutSeconds"), 120);
            try {
                conn = MySql.connect(host, (int) port, user, pass, db, 10_000, (int) (timeoutSec * 1000));
                lastUsed = System.currentTimeMillis();
            } catch (IOException e) {
                throw new ApiException(500, "数据库连接失败（" + host + ":" + port + " " + db + "）：" + e.getMessage());
            } catch (MySql.SqlException e) {
                throw new ApiException(500, "数据库拒绝连接：" + e.getMessage());
            }
        }
        return conn;
    }

    private static Map<String, Object> loadCfg() {
        if (cfg != null) return cfg;
        try {
            if (!Files.exists(CFG_FILE)) return null;
            Map<String, Object> m = Json.readMap(Files.readString(CFG_FILE, StandardCharsets.UTF_8));
            if (str(m.get("host")).isEmpty() || str(m.get("user")).isEmpty() || str(m.get("database")).isEmpty()) {
                return null;
            }
            return cfg = m;
        } catch (Exception e) {
            throw new ApiException(500, "data/db.json 解析失败：" + e.getMessage());
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static long asLong(Object o, long def) {
        if (o instanceof Number n) return n.longValue();
        if (o instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }
}
