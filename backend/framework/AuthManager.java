package framework;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录与权限管控引擎（零依赖，数据持久化到 MySQL 的 auth_* 表；旧 data/auth.json 首次启动自动迁移并备份）。
 *
 * 权限模型（简洁版，只有权限分组一层）：
 * <ol>
 *   <li>每个权限组直接勾选一批接口（类.方法 精确 / 类.* 通配 / * 全部）——组内用户即可调用这些接口</li>
 *   <li>未被任何组勾选的接口默认公开（无需登录）；被至少一个组勾选后，仅勾选它的组（登录后）可用</li>
 * </ol>
 * 内置语义：
 * <ul>
 *   <li>admin 组为超级管理员：默认拥有全部权限、无需配置，Admin.* 管理接口仅 admin 组可调用</li>
 *   <li>Auth.Login / Auth.Logout 公开；Auth.Me / Auth.ChangePassword 需登录</li>
 *   <li>Database.* 数据库管理接口仅 admin 组可调用（连接配置见 data/db.json）</li>
 *   <li>会话只存用户名，权限实时取用户表：改组/删用户立即生效</li>
 *   <li>同一账号连续 5 次密码错误临时锁定 10 分钟（重置密码/删用户即解除）</li>
 * </ul>
 */
public final class AuthManager {

    /** 超级管理员组名（不可删除） */
    public static final String ADMIN_GROUP = "admin";
    /** 内置管理员账号（不可删除），首次启动默认密码 admin123 */
    public static final String ADMIN_USER = "admin";
    /** 旧版文件持久化路径：仅作一次性迁移源（迁完备份为 auth.json.bak） */
    private static final Path DATA_FILE = Path.of("data", "auth.json");
    private static final long DEFAULT_TOKEN_HOURS = 168; // 7 天

    // ---------------- 数据模型 ----------------

    /** 平台用户：一个用户只属一个权限组 */
    public static class User {
        public String username;
        public String salt;   // 密码盐（hex）
        public String hash;   // sha256(salt+password) 的 hex
        public String group;  // 所属权限组名
        public long createdAt;

        /** 对外展示（不含密码信息） */
        Map<String, Object> info() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("username", username);
            m.put("group", group);
            m.put("createdAt", createdAt);
            return m;
        }
    }

    /** 权限组：勾选的接口列表即组内用户可用的接口 */
    public static class Group {
        public String name;
        public String desc;
        public List<String> apis = new ArrayList<>(); // 类.方法 / 类.* / *
    }

    /** 登录会话（仅存用户名，权限实时查用户表） */
    public static class Session {
        public String token;
        public String username;
        public long loginAt;
        public long expireAt;
    }

    // ---------------- 状态（全部经 synchronized 方法访问） ----------------

    private static final List<User> users = new ArrayList<>();
    private static final List<Group> groups = new ArrayList<>();
    private static final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static long tokenExpireHours = DEFAULT_TOKEN_HOURS;

    private AuthManager() {
    }

    // ---------------- 初始化与持久化 ----------------

    /**
     * 启动时调用：自动建表 → 从 MySQL 加载。数据库无用户数据时：
     * 存在旧 data/auth.json 则一次性迁移（原文件备份为 auth.json.bak），否则初始化默认数据。
     * 数据库不可用直接抛错终止启动——权限数据全在库里，绝不静默降级成默认管理员。
     */
    public static synchronized void load() {
        try {
            ensureTables();
            if (!loadFromDb()) {
                if (Files.exists(DATA_FILE)) {
                    applyLoaded(Json.readMap(Files.readString(DATA_FILE, StandardCharsets.UTF_8)));
                    save();
                    try {
                        Files.move(DATA_FILE, DATA_FILE.resolveSibling("auth.json.bak"),
                                StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException ignored) {
                    }
                    System.out.println("[权限] 已把 data/auth.json 迁移到 MySQL（原文件备份为 auth.json.bak）");
                } else {
                    initDefaults();
                    save();
                    System.out.println("[权限] 首次初始化：内置管理员账号 admin / admin123（请登录后尽快修改密码）");
                }
            }
            ensureBuiltin();
            System.out.println("[权限] 已从 MySQL 加载：用户 " + users.size() + " 个，权限组 " + groups.size() + " 个");
        } catch (Exception e) {
            throw new RuntimeException("[错误] 权限数据存于 MySQL，但加载失败：" + e.getMessage()
                    + "。请检查 backend/data/db.json 与数据库连通性后重启。", e);
        }
    }

    private static void initDefaults() {
        groups.clear();
        users.clear();
        Group g = new Group();
        g.name = ADMIN_GROUP;
        g.desc = "超级管理员（默认拥有全部权限，可管理用户与权限配置）";
        groups.add(g);
        User u = new User();
        u.username = ADMIN_USER;
        String[] sh = hashPassword("admin123");
        u.salt = sh[0];
        u.hash = sh[1];
        u.group = ADMIN_GROUP;
        u.createdAt = System.currentTimeMillis() / 1000;
        users.add(u);
    }

    /** 从旧版 auth.json 迁移（仅用户/组/配置；旧模型里的 API 分组与规则数据不迁移） */
    private static void applyLoaded(Map<String, Object> m) {
        tokenExpireHours = asLong(m.get("tokenExpireHours"), DEFAULT_TOKEN_HOURS);
        for (Object o : asList(m.get("groups"))) {
            Map<?, ?> g = asMap(o);
            Group x = new Group();
            x.name = str(g.get("name"));
            x.desc = str(g.get("desc"));
            if (!x.name.isEmpty()) groups.add(x);
        }
        for (Object o : asList(m.get("users"))) {
            Map<?, ?> u = asMap(o);
            User x = new User();
            x.username = str(u.get("username"));
            x.salt = str(u.get("salt"));
            x.hash = str(u.get("hash"));
            x.group = str(u.get("group"));
            x.createdAt = asLong(u.get("createdAt"), 0);
            if (!x.username.isEmpty() && !x.salt.isEmpty() && !x.hash.isEmpty()) users.add(x);
        }
    }

    /** 无论库中数据如何，保证 admin 组与 admin 账号始终存在（有补建立即落库，避免内存与库不一致） */
    private static synchronized void ensureBuiltin() {
        boolean changed = false;
        boolean hasGroup = groups.stream().anyMatch(g -> ADMIN_GROUP.equals(g.name));
        if (!hasGroup) {
            Group g = new Group();
            g.name = ADMIN_GROUP;
            g.desc = "超级管理员（默认拥有全部权限，可管理用户与权限配置）";
            groups.add(g);
            changed = true;
        }
        boolean hasUser = users.stream().anyMatch(u -> ADMIN_USER.equals(u.username));
        if (!hasUser) {
            User u = new User();
            u.username = ADMIN_USER;
            String[] sh = hashPassword("admin123");
            u.salt = sh[0];
            u.hash = sh[1];
            u.group = ADMIN_GROUP;
            u.createdAt = System.currentTimeMillis() / 1000;
            users.add(u);
            changed = true;
        }
        if (changed) save();
    }

    /** 建 auth_* 表（幂等；group/desc 是 MySQL 保留字，列名用 grp/descr）。旧模型的 API 分组/规则表一并清理 */
    private static void ensureTables() {
        Db.execute("CREATE TABLE IF NOT EXISTS auth_user (username VARCHAR(32) PRIMARY KEY,"
                + " salt CHAR(32) NOT NULL, hash CHAR(64) NOT NULL, grp VARCHAR(64) NOT NULL,"
                + " created_at BIGINT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='平台用户'");
        Db.execute("CREATE TABLE IF NOT EXISTS auth_group (name VARCHAR(64) PRIMARY KEY,"
                + " descr VARCHAR(255) NOT NULL DEFAULT '') ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='权限组'");
        Db.execute("CREATE TABLE IF NOT EXISTS auth_group_apis (group_name VARCHAR(64) NOT NULL,"
                + " api VARCHAR(128) NOT NULL, PRIMARY KEY (group_name, api))"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='权限组勾选的接口授权（类.方法 / 类.* / *）'");
        Db.execute("CREATE TABLE IF NOT EXISTS auth_setting (k VARCHAR(32) PRIMARY KEY,"
                + " v VARCHAR(255) NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='配置项（如 tokenExpireHours）'");
        Db.execute("CREATE TABLE IF NOT EXISTS auth_deleted_user (principal VARCHAR(32) PRIMARY KEY,"
                + " username VARCHAR(32) NOT NULL, deleted_at BIGINT NOT NULL)"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='已删除账号的历史归属映射'");
        Db.execute("DROP TABLE IF EXISTS auth_api_group");
        Db.execute("DROP TABLE IF EXISTS auth_api_group_apis");
        Db.execute("DROP TABLE IF EXISTS auth_rule");
    }

    /** 从 MySQL 读入内存模型；库中无任何用户（空库/新装）返回 false */
    private static boolean loadFromDb() {
        users.clear();
        groups.clear();
        for (Map<String, Object> r : Db.query("SELECT username, salt, hash, grp, created_at FROM auth_user")) {
            User u = new User();
            u.username = str(r.get("username"));
            u.salt = str(r.get("salt"));
            u.hash = str(r.get("hash"));
            u.group = str(r.get("grp"));
            u.createdAt = asLong(r.get("created_at"), 0);
            if (!u.username.isEmpty() && !u.salt.isEmpty() && !u.hash.isEmpty()) users.add(u);
        }
        if (users.isEmpty()) return false;
        Map<String, Group> gm = new LinkedHashMap<>();
        for (Map<String, Object> r : Db.query("SELECT name, descr FROM auth_group ORDER BY name")) {
            Group g = new Group();
            g.name = str(r.get("name"));
            g.desc = str(r.get("descr"));
            if (!g.name.isEmpty()) {
                groups.add(g);
                gm.put(g.name, g);
            }
        }
        for (Map<String, Object> r : Db.query("SELECT group_name, api FROM auth_group_apis ORDER BY group_name, api")) {
            Group g = gm.get(str(r.get("group_name")));
            String api = str(r.get("api")).trim();
            if (g != null && !api.isEmpty()) g.apis.add(api);
        }
        for (Map<String, Object> r : Db.query("SELECT v FROM auth_setting WHERE k = ?", "tokenExpireHours")) {
            tokenExpireHours = asLong(r.get("v"), DEFAULT_TOKEN_HOURS);
        }
        return true;
    }

    /** 全量写回 MySQL：持 Db 锁 + 单事务整表重写（防并发混入语句、防写一半断连丢数据；所有值参数绑定） */
    public static synchronized void save() {
        synchronized (Db.class) {
            Db.txBegin();
            try {
                rewriteAll();
                Db.txCommit();
            } catch (Exception e) {
                try {
                    Db.txRollback();
                } catch (Exception ignored) {
                    // 连接已断时回滚必然失败：服务端会在断连时自动回滚未提交事务
                }
                throw e;
            }
        }
    }

    /** Publish in-memory mutations only together with their database transaction. */
    private static void persistChange(Runnable change) {
        List<User> oldUsers = new ArrayList<>();
        for (User u : users) {
            User copy = new User();
            copy.username=u.username; copy.salt=u.salt; copy.hash=u.hash; copy.group=u.group; copy.createdAt=u.createdAt;
            oldUsers.add(copy);
        }
        List<Group> oldGroups = groupList();
        Map<String, Session> oldSessions = new LinkedHashMap<>(sessions);
        Map<String, Fail> oldFailures = new LinkedHashMap<>(LOGIN_FAILS);
        long oldHours = tokenExpireHours;
        synchronized (Db.class) {
            Db.txBegin();
            try {
                change.run();
                rewriteAll();
                Db.txCommit();
            } catch (RuntimeException | Error failure) {
                try { Db.txRollback(); } catch (RuntimeException rollback) { failure.addSuppressed(rollback); }
                users.clear(); users.addAll(oldUsers);
                groups.clear(); groups.addAll(oldGroups);
                sessions.clear(); sessions.putAll(oldSessions);
                LOGIN_FAILS.clear(); LOGIN_FAILS.putAll(oldFailures);
                tokenExpireHours = oldHours;
                throw failure;
            }
        }
    }

    private static void rewriteAll() {
        Db.execute("DELETE FROM auth_user");
        Db.execute("DELETE FROM auth_group");
        Db.execute("DELETE FROM auth_group_apis");
        Db.execute("DELETE FROM auth_setting");
        for (User u : users) {
            Db.execute("INSERT INTO auth_user (username, salt, hash, grp, created_at) VALUES (?, ?, ?, ?, ?)",
                    u.username, u.salt, u.hash, u.group, u.createdAt);
        }
        for (Group g : groups) {
            Db.execute("INSERT INTO auth_group (name, descr) VALUES (?, ?)", g.name, g.desc);
            for (String a : g.apis) {
                Db.execute("INSERT INTO auth_group_apis (group_name, api) VALUES (?, ?)", g.name, a);
            }
        }
        Db.execute("INSERT INTO auth_setting (k, v) VALUES ('tokenExpireHours', ?)", String.valueOf(tokenExpireHours));
    }

    // ---------------- 鉴权（框架拦截入口） ----------------

    /**
     * 请求拦截校验：放行返回 null；拒绝返回带 401/403 的 ApiResult。
     * admin 组用户直接放行一切接口。
     */
    public static synchronized ApiResult check(String service, String token) {
        Map<String, Object> eff = effective(service);
        String access = str(eff.get("access"));
        if ("public".equals(access)) return null;

        String username = usernameOf(token);
        if (username == null) {
            return ApiResult.fail(401, "未登录或登录已过期，请先调用 Auth.Login 获取 token");
        }
        User u = findUser(username);
        if (u == null) {
            return ApiResult.fail(401, "账号已被删除，登录失效");
        }
        if (ADMIN_GROUP.equals(u.group)) return null; // 超级管理员放行
        if ("login".equals(access)) return null;
        // groups：属于任一勾选了该接口的权限组
        @SuppressWarnings("unchecked")
        List<String> allow = (List<String>) eff.get("allowGroups");
        if (allow != null && allow.contains(u.group)) return null;
        return ApiResult.fail(403, "无权访问接口 " + service + "，需要权限组：" + String.join(" / ", allow == null ? List.of() : allow));
    }

    /**
     * 计算接口的生效权限（文档展示与鉴权共用同一逻辑）：
     * 内置固定权限（Auth/Admin/Database）-&gt; 权限组勾选（勾选了该接口的组可用）-&gt; 默认公开。
     * 返回 {access: public|login|groups, allowGroups: [...], source: 说明}
     */
    public static synchronized Map<String, Object> effective(String service) {
        String svc = service == null ? "" : service.trim();
        String low = svc.toLowerCase();
        // 内置固定权限
        if (low.equals("auth.login") || low.equals("auth.logout") || low.equals("auth.checkcredentials")) {
            return eff("public", List.of(), "内置（登录接口公开）");
        }
        if (low.equals("auth.me") || low.equals("auth.changepassword") || low.startsWith("mcp.")) {
            return eff("login", List.of(), "内置（登录用户可用）");
        }
        if (low.equals("devicedebug.upload") || low.equals("devicedebug.connectinfo")) {
            return eff("login", List.of(), "内置（执行器仅访问自己的设备）");
        }
        if (low.startsWith("devicedebug.")) {
            return eff("groups", List.of(ADMIN_GROUP), "内置（设备页面与控制仅 admin 组）");
        }
        if (low.startsWith("admin.")) {
            return eff("groups", List.of(ADMIN_GROUP), "内置（管理接口仅 admin 组）");
        }
        if (low.startsWith("database.")) {
            return eff("groups", List.of(ADMIN_GROUP), "内置（数据库管理接口仅 admin 组）");
        }
        if (low.equals("task.executorlist") || low.equals("task.setexecutors")) {
            return eff("groups", List.of(ADMIN_GROUP), "内置（执行器任务授权仅 admin 组）");
        }
        // 爬虫任务/脚本仓库模块：登录用户可用（Task/Biz/Script 的写操作与 Device 管理接口在业务层另校验 admin 组）
        if (low.startsWith("task.") || low.startsWith("biz.") || low.startsWith("device.") || low.startsWith("script.")) {
            return eff("login", List.of(), "内置（爬虫任务模块，登录用户可用）");
        }
        // 权限组勾选：被至少一个组勾选的接口仅勾选它的组（登录后）可用，未被任何组勾选的默认公开
        List<String> matched = new ArrayList<>();
        for (Group g : groups) {
            if (matchAny(g.apis, svc)) matched.add(g.name);
        }
        if (matched.isEmpty()) return eff("public", List.of(), "默认公开（未被任何权限组勾选）");
        return eff("groups", matched, "权限组勾选");
    }

    private static Map<String, Object> eff(String access, List<String> allowGroups, String source) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("access", access);
        m.put("allowGroups", allowGroups);
        m.put("source", source);
        return m;
    }

    /** 通配匹配：* 全部 / 类.* 整类 / 类.方法 精确（均忽略大小写） */
    private static boolean matchAny(List<String> patterns, String service) {
        for (String p : patterns) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            if ("*".equals(t)) return true;
            if (t.endsWith(".*")) {
                String cls = t.substring(0, t.length() - 2);
                int dot = service.indexOf('.');
                if (dot > 0 && cls.equalsIgnoreCase(service.substring(0, dot))) return true;
            } else if (t.equalsIgnoreCase(service)) {
                return true;
            }
        }
        return false;
    }

    // ---------------- 会话（登录状态） ----------------

    /** 连续登录失败计数与临时锁定（防在线爆破；仅对已存在的用户名计数，避免随机用户名撑爆内存） */
    private static final Map<String, Fail> LOGIN_FAILS = new ConcurrentHashMap<>();
    private static final int MAX_LOGIN_FAILS = 5;
    private static final long LOGIN_LOCK_MS = 10 * 60 * 1000L;

    private static final class Fail {
        int count;
        long lockUntil;
    }

    /** 记录一次登录失败：达到上限则临时锁定（锁定期间正确密码也拒绝） */
    private static void recordLoginFail(String username) {
        LOGIN_FAILS.compute(username, (k, old) -> {
            Fail f = old == null ? new Fail() : old;
            f.count++;
            if (f.count >= MAX_LOGIN_FAILS) {
                f.lockUntil = System.currentTimeMillis() + LOGIN_LOCK_MS;
                f.count = 0;
            }
            return f;
        });
    }

    private static boolean isLoginLocked(String username) {
        Fail f = LOGIN_FAILS.get(username);
        return f != null && f.lockUntil > System.currentTimeMillis();
    }

    /** Verify credentials using the same lockout as login, without creating or replacing a session. */
    public static synchronized String checkCredentials(String username, String password) {
        return verifiedUser(username, password).username;
    }

    private static User verifiedUser(String username, String password) {
        User u = findUser(username);
        if (u == null) {
            throw new ApiException(401, "用户名或密码错误");
        }
        if (isLoginLocked(u.username)) {
            long leftMin = 1 + (LOGIN_FAILS.get(u.username).lockUntil - System.currentTimeMillis()) / 60000;
            throw new ApiException(401, "登录失败次数过多，账号已临时锁定，请约 " + leftMin + " 分钟后再试");
        }
        if (!verifyPassword(u, password)) {
            recordLoginFail(u.username);
            throw new ApiException(401, "用户名或密码错误");
        }
        LOGIN_FAILS.remove(u.username);
        return u;
    }

    /** 校验用户名密码并创建会话；失败计数与不创建会话的连接测试共用。 */
    public static synchronized Session login(String username, String password) {
        User u = verifiedUser(username, password);
        // 同一用户重复登录：踢掉旧会话，保持一处在线（可按需放开为多端并存）
        sessions.values().removeIf(s -> s.username.equals(u.username));
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        Session s = new Session();
        s.token = sb.toString();
        s.username = u.username;
        s.loginAt = System.currentTimeMillis() / 1000;
        s.expireAt = s.loginAt + tokenExpireHours * 3600;
        sessions.put(s.token, s);
        return s;
    }

    /** 登出：删除会话，返回是否确有此会话 */
    public static synchronized boolean logout(String token) {
        cleanExpired();
        return token != null && sessions.remove(token) != null;
    }

    /** 查会话：无效/过期/用户已删返回 null */
    public static synchronized Session session(String token) {
        if (token == null || token.isEmpty()) return null;
        Session s = sessions.get(token);
        // Delegation exists only on the authenticated MCP request thread. It never
        // joins the ordinary login session map or changes single-login behavior.
        if (s == null) return McpAccess.delegatedSession(token);
        if (System.currentTimeMillis() / 1000 >= s.expireAt || findUser(s.username) == null) {
            sessions.remove(s.token);
            return null;
        }
        return s;
    }

    /** token -&gt; 当前用户名（无有效会话返回 null） */
    public static String usernameOf(String token) {
        Session s = session(token);
        return s == null ? null : s.username;
    }

    /** 在线会话列表（先清理过期的） */
    public static synchronized List<Map<String, Object>> sessionList() {
        cleanExpired();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Session s : sessions.values()) {
            User u = findUser(s.username);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("token", s.token);
            m.put("username", s.username);
            m.put("group", u == null ? "" : u.group);
            m.put("loginAt", s.loginAt);
            m.put("expireAt", s.expireAt);
            out.add(m);
        }
        out.sort((a, c) -> Long.compare(asLong(c.get("loginAt"), 0), asLong(a.get("loginAt"), 0)));
        return out;
    }

    /** 踢下线指定会话 */
    public static synchronized boolean sessionKick(String token) {
        return token != null && sessions.remove(token) != null;
    }

    private static void cleanExpired() {
        long now = System.currentTimeMillis() / 1000;
        sessions.values().removeIf(s -> now >= s.expireAt || findUser(s.username) == null);
    }

    // ---------------- 用户 ----------------

    public static synchronized List<Map<String, Object>> userInfos() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (User u : users) out.add(u.info());
        return out;
    }

    public static synchronized User findUser(String username) {
        User u = mutableUser(username);
        if (u == null) return null;
        User copy = new User();
        copy.username=u.username; copy.salt=u.salt; copy.hash=u.hash; copy.group=u.group; copy.createdAt=u.createdAt;
        return copy;
    }

    private static User mutableUser(String username) {
        if (username == null) return null;
        for (User u : users) if (u.username.equals(username)) return u;
        return null;
    }

    public static synchronized void userAdd(String username, String password, String group) {
        if (username == null || !username.trim().matches("[\\w\\-\\u4e00-\\u9fa5]{2,32}")) {
            throw new ApiException("用户名需为 2-32 位字母/数字/下划线/横线/中文");
        }
        if (password == null || password.length() < 6) {
            throw new ApiException("密码至少 6 位");
        }
        requireGroup(group);
        if (findUser(username.trim()) != null) throw new ApiException("用户名已存在：" + username);
        User u = new User();
        u.username = username.trim();
        String[] sh = hashPassword(password);
        u.salt = sh[0];
        u.hash = sh[1];
        u.group = group;
        u.createdAt = System.currentTimeMillis() / 1000;
        persistChange(() -> users.add(u));
    }

    public static synchronized void userDel(String username) {
        if (ADMIN_USER.equals(username)) throw new ApiException("内置管理员 admin 不可删除");
        User u = mutableUser(username);
        if (u == null) throw new ApiException("用户不存在：" + username);
        // Historical ownership must not be rebound when this username is registered again.
        // The ! prefix cannot be registered, and the mapping preserves the original display name.
        byte[] archiveBytes = new byte[11];
        RANDOM.nextBytes(archiveBytes);
        StringBuilder archive = new StringBuilder("!deleted:");
        for (byte value : archiveBytes) archive.append(String.format("%02x", value));
        String principal = archive.toString();
        persistChange(() -> {
            Db.execute("INSERT INTO auth_deleted_user (principal, username, deleted_at) VALUES (?, ?, ?)",
                    principal, u.username, System.currentTimeMillis() / 1000);
            Db.execute("DELETE FROM crawler_task_executor WHERE username = ?", u.username);
            Db.execute("DELETE FROM crawler_business_device WHERE device_id IN"
                    + " (SELECT id FROM crawler_device WHERE username = ?)", u.username);
            Db.execute("UPDATE crawler_device SET username = ?, enabled = 0, online = 0 WHERE username = ?", principal, u.username);
            Db.execute("UPDATE crawler_task SET submitter = ? WHERE submitter = ?", principal, u.username);
            Db.execute("UPDATE crawler_collection_source SET source_submitter = ? WHERE source_submitter = ?", principal, u.username);
            users.remove(u);
            sessions.values().removeIf(s -> s.username.equals(u.username));
            LOGIN_FAILS.remove(u.username);
        });
    }

    public static synchronized void userSetGroup(String username, String group) {
        User u = requireUser(username);
        requireGroup(group);
        if (ADMIN_USER.equals(u.username) && !ADMIN_GROUP.equals(group)) {
            throw new ApiException("内置管理员 admin 必须属于 admin 组");
        }
        persistChange(() -> u.group = group);
    }

    /** 管理员重置他人密码：重置后该用户所有会话下线，登录锁定一并解除 */
    public static synchronized void userResetPassword(String username, String newPassword) {
        User u = requireUser(username);
        if (newPassword == null || newPassword.length() < 6) throw new ApiException("密码至少 6 位");
        String[] sh = hashPassword(newPassword);
        persistChange(() -> {
            u.salt = sh[0]; u.hash = sh[1];
            sessions.values().removeIf(s -> s.username.equals(u.username));
            LOGIN_FAILS.remove(u.username);
        });
    }

    /** 用户自助改密（需验证旧密码），成功后当前会话保留 */
    public static synchronized void userChangePassword(String username, String oldPassword, String newPassword) {
        User u = requireUser(username);
        if (!verifyPassword(u, oldPassword)) throw new ApiException("旧密码不正确");
        if (newPassword == null || newPassword.length() < 6) throw new ApiException("新密码至少 6 位");
        String[] sh = hashPassword(newPassword);
        persistChange(() -> { u.salt = sh[0]; u.hash = sh[1]; });
    }

    // ---------------- 权限组 ----------------

    public static synchronized List<Group> groupList() {
        List<Group> out = new ArrayList<>();
        for (Group g : groups) {
            Group c = new Group();
            c.name = g.name;
            c.desc = g.desc;
            c.apis = new ArrayList<>(g.apis);
            out.add(c);
        }
        return out;
    }

    public static synchronized void groupAdd(String name, String desc) {
        if (name == null || name.trim().isEmpty()) throw new ApiException("组名不能为空");
        name = name.trim();
        if (findGroup(name) != null) throw new ApiException("权限组已存在：" + name);
        Group g = new Group();
        g.name = name;
        g.desc = desc == null ? "" : desc.trim();
        persistChange(() -> groups.add(g));
    }

    public static synchronized void groupDel(String name) {
        if (ADMIN_GROUP.equals(name)) throw new ApiException("内置 admin 组不可删除");
        Group g = findGroup(name);
        if (g == null) throw new ApiException("权限组不存在：" + name);
        boolean used = users.stream().anyMatch(u -> name.equals(u.group));
        if (used) throw new ApiException("权限组下仍有用户，请先移走用户再删除");
        persistChange(() -> groups.remove(g));
    }

    public static synchronized void groupSetDesc(String name, String desc) {
        Group g = requireGroup(name);
        persistChange(() -> g.desc = desc == null ? "" : desc.trim());
    }

    /**
     * 设置权限组勾选的接口列表（类.方法 精确 / 类.* 整类 / * 全部）。
     * 空列表 = 该组没有专属权限（仅能用公开接口与登录接口）。
     */
    public static synchronized void groupSetApis(String name, List<String> apis) {
        Group g = requireGroup(name);
        if (ADMIN_GROUP.equals(name)) {
            throw new ApiException("admin 组为超级管理员默认拥有全部权限，无需配置");
        }
        List<String> out = new ArrayList<>();
        if (apis != null) {
            for (String p : apis) {
                String t = p == null ? "" : p.trim();
                if (!t.isEmpty()) out.add(t);
            }
        }
        for (String p : out) {
            if (!p.equals("*") && !p.matches("\\w+\\.\\*") && !p.matches("\\w+\\.\\w+")) {
                throw new ApiException("接口格式应为 类名.方法名 / 类名.* / *：" + p);
            }
        }
        persistChange(() -> g.apis = out);
    }

    // ---------------- 其他配置 ----------------

    public static synchronized long tokenExpireHours() {
        return tokenExpireHours;
    }

    public static synchronized void setTokenExpireHours(long hours) {
        if (hours < 1 || hours > 24 * 365) throw new ApiException("token 有效期需在 1 小时 ~ 1 年之间");
        persistChange(() -> tokenExpireHours = hours);
    }

    // ---------------- 密码工具 ----------------

    /** 返回 [salt, hash]：sha256(salt + password) */
    private static String[] hashPassword(String password) {
        byte[] sb = new byte[16];
        RANDOM.nextBytes(sb);
        StringBuilder salt = new StringBuilder();
        for (byte x : sb) salt.append(String.format("%02x", x));
        return new String[]{salt.toString(), sha256(salt + password)};
    }

    /** 常量时间比较，防时序攻击 */
    private static boolean verifyPassword(User u, String password) {
        if (password == null) return false;
        return MessageDigest.isEqual(
                sha256(u.salt + password).getBytes(StandardCharsets.UTF_8),
                u.hash.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest(s.getBytes(StandardCharsets.UTF_8))) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new RuntimeException(e); // JDK 规范保证 SHA-256 存在
        }
    }

    // ---------------- 查找与类型辅助 ----------------

    private static Group findGroup(String name) {
        for (Group g : groups) if (g.name.equals(name)) return g;
        return null;
    }

    private static Group requireGroup(String name) {
        Group g = findGroup(name == null ? "" : name.trim());
        if (g == null) throw new ApiException("权限组不存在：" + name + "（可用组："
                + String.join(" / ", groups.stream().map(x -> x.name).toList()) + "）");
        return g;
    }

    private static User requireUser(String username) {
        User u = mutableUser(username);
        if (u == null) throw new ApiException("用户不存在：" + username);
        return u;
    }

    private static Map<?, ?> asMap(Object o) {
        return o instanceof Map<?, ?> m ? m : java.util.Collections.emptyMap();
    }

    private static List<?> asList(Object o) {
        return o instanceof List<?> l ? l : java.util.Collections.emptyList();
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
