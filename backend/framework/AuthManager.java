package framework;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录与权限管控引擎（零依赖，数据持久化到 MySQL 的 auth_* 表；旧 data/auth.json 首次启动自动迁移并备份）。
 *
 * 权限模型（多维度，精确优先）：
 * <ol>
 *   <li>接口级规则：如 Demo.echo -&gt; 仅权限组「组1」可访问</li>
 *   <li>API 分组级规则：接口属于某 API 分组（成员支持 类.* 通配），按分组批量授权；命中多条时授权取并集（更宽松的生效）</li>
 *   <li>默认：公开（未配置任何规则的接口任何人可访问）</li>
 * </ol>
 * 规则的访问级别三选一：public（公开）/ login（任何登录用户）/ groups（需登录且属于指定权限组）。
 *
 * 内置语义：
 * <ul>
 *   <li>admin 组为超级管理员：永远拥有全部权限，Admin.* 管理接口仅 admin 组可调用</li>
 *   <li>Auth.Login / Auth.Logout 公开；Auth.Me / Auth.ChangePassword 需登录</li>
 *   <li>Database.* 数据库管理接口仅 admin 组可调用（连接配置见 data/db.json）</li>
 *   <li>会话只存用户名，权限实时取用户表：改组/删用户立即生效</li>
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

    /** 权限组 */
    public static class Group {
        public String name;
        public String desc;
    }

    /** API 分组：把一批接口（支持 类.方法 精确 / 类.* 通配 / * 全部）归为一组便于批量授权 */
    public static class ApiGroup {
        public String name;
        public String desc;
        public List<String> apis = new ArrayList<>();
    }

    /** 访问规则：serviceRules 的 target 为 类.方法；apiGroupRules 的 target 为 API 分组名 */
    public static class Rule {
        public String target;
        public String access; // public / login / groups
        public List<String> allowGroups = new ArrayList<>();

        Map<String, Object> info() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("target", target);
            m.put("access", access);
            m.put("allowGroups", allowGroups);
            return m;
        }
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
    private static final List<ApiGroup> apiGroups = new ArrayList<>();
    private static final List<Rule> serviceRules = new ArrayList<>();
    private static final List<Rule> apiGroupRules = new ArrayList<>();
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
            System.out.println("[权限] 已从 MySQL 加载：用户 " + users.size() + " 个，权限组 "
                    + groups.size() + " 个，API 分组 " + apiGroups.size() + " 个，接口规则 "
                    + (serviceRules.size() + apiGroupRules.size()) + " 条");
        } catch (Exception e) {
            throw new RuntimeException("[错误] 权限数据存于 MySQL，但加载失败：" + e.getMessage()
                    + "。请检查 backend/data/db.json 与数据库连通性后重启。", e);
        }
    }

    /** 建 auth_* 六张表（幂等；group/desc 是 MySQL 保留字，列名用 grp/descr） */
    private static void ensureTables() {
        Db.execute("CREATE TABLE IF NOT EXISTS auth_user (username VARCHAR(32) PRIMARY KEY,"
                + " salt CHAR(32) NOT NULL, hash CHAR(64) NOT NULL, grp VARCHAR(64) NOT NULL,"
                + " created_at BIGINT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='平台用户'");
        Db.execute("CREATE TABLE IF NOT EXISTS auth_group (name VARCHAR(64) PRIMARY KEY,"
                + " descr VARCHAR(255) NOT NULL DEFAULT '') ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='权限组'");
        Db.execute("CREATE TABLE IF NOT EXISTS auth_api_group (name VARCHAR(64) PRIMARY KEY,"
                + " descr VARCHAR(255) NOT NULL DEFAULT '') ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='API 分组'");
        Db.execute("CREATE TABLE IF NOT EXISTS auth_api_group_apis (group_name VARCHAR(64) NOT NULL,"
                + " api VARCHAR(128) NOT NULL, PRIMARY KEY (group_name, api))"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='API 分组成员（类.方法 / 类.* / *）'");
        Db.execute("CREATE TABLE IF NOT EXISTS auth_rule (scope VARCHAR(16) NOT NULL,"
                + " target VARCHAR(128) NOT NULL, access VARCHAR(16) NOT NULL,"
                + " allow_groups VARCHAR(2048) NOT NULL DEFAULT '', PRIMARY KEY (scope, target))"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='访问规则（scope=service/apiGroup，access=public/login/groups）'");
        Db.execute("CREATE TABLE IF NOT EXISTS auth_setting (k VARCHAR(32) PRIMARY KEY,"
                + " v VARCHAR(255) NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='配置项（如 tokenExpireHours）'");
    }

    /** 从 MySQL 读入内存模型；库中无任何用户（空库/新装）返回 false */
    private static boolean loadFromDb() {
        users.clear();
        groups.clear();
        apiGroups.clear();
        serviceRules.clear();
        apiGroupRules.clear();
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
        for (Map<String, Object> r : Db.query("SELECT name, descr FROM auth_group ORDER BY name")) {
            Group g = new Group();
            g.name = str(r.get("name"));
            g.desc = str(r.get("descr"));
            if (!g.name.isEmpty()) groups.add(g);
        }
        Map<String, ApiGroup> agm = new LinkedHashMap<>();
        for (Map<String, Object> r : Db.query("SELECT name, descr FROM auth_api_group ORDER BY name")) {
            ApiGroup g = new ApiGroup();
            g.name = str(r.get("name"));
            g.desc = str(r.get("descr"));
            if (!g.name.isEmpty()) {
                apiGroups.add(g);
                agm.put(g.name, g);
            }
        }
        for (Map<String, Object> r : Db.query("SELECT group_name, api FROM auth_api_group_apis ORDER BY group_name, api")) {
            ApiGroup g = agm.get(str(r.get("group_name")));
            String api = str(r.get("api")).trim();
            if (g != null && !api.isEmpty()) g.apis.add(api);
        }
        for (Map<String, Object> r : Db.query("SELECT scope, target, access, allow_groups FROM auth_rule")) {
            Rule x = new Rule();
            x.target = str(r.get("target"));
            x.access = str(r.get("access"));
            for (String g : str(r.get("allow_groups")).split(",")) {
                if (!g.trim().isEmpty()) x.allowGroups.add(g.trim());
            }
            if (!x.target.isEmpty() && List.of("public", "login", "groups").contains(x.access)) {
                if ("apiGroup".equals(str(r.get("scope")))) apiGroupRules.add(x);
                else serviceRules.add(x);
            }
        }
        for (Map<String, Object> r : Db.query("SELECT v FROM auth_setting WHERE k = ?", "tokenExpireHours")) {
            tokenExpireHours = asLong(r.get("v"), DEFAULT_TOKEN_HOURS);
        }
        return true;
    }

    private static void initDefaults() {
        groups.clear();
        users.clear();
        apiGroups.clear();
        serviceRules.clear();
        apiGroupRules.clear();
        Group g = new Group();
        g.name = ADMIN_GROUP;
        g.desc = "超级管理员（拥有全部权限，可管理用户与权限配置）";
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

    /** 从解析后的 JSON Map 填充内存模型 */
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
        for (Object o : asList(m.get("apiGroups"))) {
            Map<?, ?> g = asMap(o);
            ApiGroup x = new ApiGroup();
            x.name = str(g.get("name"));
            x.desc = str(g.get("desc"));
            for (Object p : asList(g.get("apis"))) {
                String s = str(p).trim();
                if (!s.isEmpty()) x.apis.add(s);
            }
            if (!x.name.isEmpty()) apiGroups.add(x);
        }
        for (Object o : asList(m.get("serviceRules"))) applyRule(o, serviceRules);
        for (Object o : asList(m.get("apiGroupRules"))) applyRule(o, apiGroupRules);
    }

    private static void applyRule(Object o, List<Rule> out) {
        Map<?, ?> r = asMap(o);
        Rule x = new Rule();
        x.target = str(r.get("target"));
        x.access = str(r.get("access"));
        for (Object g : asList(r.get("allowGroups"))) {
            String s = str(g).trim();
            if (!s.isEmpty()) x.allowGroups.add(s);
        }
        if (!x.target.isEmpty() && List.of("public", "login", "groups").contains(x.access)) out.add(x);
    }

    /** 无论库中数据如何，保证 admin 组与 admin 账号始终存在（有补建立即落库，避免内存与库不一致） */
    private static synchronized void ensureBuiltin() {
        boolean changed = false;
        boolean hasGroup = groups.stream().anyMatch(g -> ADMIN_GROUP.equals(g.name));
        if (!hasGroup) {
            Group g = new Group();
            g.name = ADMIN_GROUP;
            g.desc = "超级管理员（拥有全部权限，可管理用户与权限配置）";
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

    private static void rewriteAll() {
        Db.execute("DELETE FROM auth_user");
        Db.execute("DELETE FROM auth_group");
        Db.execute("DELETE FROM auth_api_group");
        Db.execute("DELETE FROM auth_api_group_apis");
        Db.execute("DELETE FROM auth_rule");
        Db.execute("DELETE FROM auth_setting");
        for (User u : users) {
            Db.execute("INSERT INTO auth_user (username, salt, hash, grp, created_at) VALUES (?, ?, ?, ?, ?)",
                    u.username, u.salt, u.hash, u.group, u.createdAt);
        }
        for (Group g : groups) {
            Db.execute("INSERT INTO auth_group (name, descr) VALUES (?, ?)", g.name, g.desc);
        }
        for (ApiGroup g : apiGroups) {
            Db.execute("INSERT INTO auth_api_group (name, descr) VALUES (?, ?)", g.name, g.desc);
            for (String api : g.apis) {
                Db.execute("INSERT INTO auth_api_group_apis (group_name, api) VALUES (?, ?)", g.name, api);
            }
        }
        for (Rule r : serviceRules) insertRule("service", r);
        for (Rule r : apiGroupRules) insertRule("apiGroup", r);
        Db.execute("INSERT INTO auth_setting (k, v) VALUES ('tokenExpireHours', ?)", String.valueOf(tokenExpireHours));
    }

    private static void insertRule(String scope, Rule r) {
        Db.execute("INSERT INTO auth_rule (scope, target, access, allow_groups) VALUES (?, ?, ?, ?)",
                scope, r.target, r.access, String.join(",", r.allowGroups));
    }

    private static List<Map<String, Object>> ruleInfos(List<Rule> rules) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Rule r : rules) out.add(r.info());
        return out;
    }

    // ---------------- 鉴权（框架拦截入口） ----------------

    /**
     * 请求拦截校验：放行返回 null；拒绝返回带 401/403 的 ApiResult。
     * admin 组用户直接放行一切接口。
     */
    public static ApiResult check(String service, String token) {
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
        // groups：属于任一允许的权限组
        @SuppressWarnings("unchecked")
        List<String> allow = (List<String>) eff.get("allowGroups");
        if (allow != null && allow.contains(u.group)) return null;
        return ApiResult.fail(403, "无权访问接口 " + service + "，需要权限组：" + String.join(" / ", allow == null ? List.of() : allow));
    }

    /**
     * 计算接口的生效权限（文档展示与鉴权共用同一逻辑）：
     * 内置豁免 -&gt; 接口级规则 -&gt; API 分组规则（多条取并集，更宽松的生效） -&gt; 默认公开。
     * 返回 {access: public|login|groups, allowGroups: [...], source: 规则来源说明}
     */
    public static synchronized Map<String, Object> effective(String service) {
        String svc = service == null ? "" : service.trim();
        String low = svc.toLowerCase();
        // 内置豁免
        if (low.equals("auth.login") || low.equals("auth.logout")) {
            return eff("public", List.of(), "内置（登录接口公开）");
        }
        if (low.equals("auth.me") || low.equals("auth.changepassword")) {
            return eff("login", List.of(), "内置（登录用户可用）");
        }
        if (low.startsWith("admin.")) {
            return eff("groups", List.of(ADMIN_GROUP), "内置（管理接口仅 admin 组）");
        }
        if (low.startsWith("database.")) {
            return eff("groups", List.of(ADMIN_GROUP), "内置（数据库管理接口仅 admin 组）");
        }
        // 接口级规则（精确匹配，忽略大小写）
        for (Rule r : serviceRules) {
            if (r.target.equalsIgnoreCase(svc)) {
                return eff(r.access, r.allowGroups, "接口级规则");
            }
        }
        // API 分组级规则（可能命中多条，授权并集：public > login > groups）
        boolean anyLogin = false;
        Set<String> union = new LinkedHashSet<>();
        List<String> hitNames = new ArrayList<>();
        for (ApiGroup g : apiGroups) {
            if (!matchAny(g.apis, svc)) continue;
            for (Rule r : apiGroupRules) {
                if (!r.target.equals(g.name)) continue;
                hitNames.add(g.name);
                if ("public".equals(r.access)) return eff("public", List.of(), "API分组:" + g.name);
                if ("login".equals(r.access)) anyLogin = true;
                else union.addAll(r.allowGroups);
            }
        }
        if (!hitNames.isEmpty()) {
            if (anyLogin) return eff("login", List.of(), "API分组:" + String.join("+", hitNames));
            if (!union.isEmpty()) return eff("groups", new ArrayList<>(union), "API分组:" + String.join("+", hitNames));
        }
        return eff("public", List.of(), "默认公开");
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

    /** 校验用户名密码，成功创建会话并返回；失败抛 ApiException（ret=401）。连续失败过多临时锁定 */
    public static synchronized Session login(String username, String password) {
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
        if (s == null) return null;
        if (System.currentTimeMillis() / 1000 >= s.expireAt || findUser(s.username) == null) {
            sessions.remove(token);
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
        users.add(u);
        save();
    }

    public static synchronized void userDel(String username) {
        if (ADMIN_USER.equals(username)) throw new ApiException("内置管理员 admin 不可删除");
        User u = findUser(username);
        if (u == null) throw new ApiException("用户不存在：" + username);
        users.remove(u);
        sessions.values().removeIf(s -> s.username.equals(u.username));
        LOGIN_FAILS.remove(u.username);
        save();
    }

    public static synchronized void userSetGroup(String username, String group) {
        User u = requireUser(username);
        requireGroup(group);
        if (ADMIN_USER.equals(u.username) && !ADMIN_GROUP.equals(group)) {
            throw new ApiException("内置管理员 admin 必须属于 admin 组");
        }
        u.group = group;
        save(); // 会话只存用户名，改组后权限立即生效
    }

    /** 管理员重置他人密码：重置后该用户所有会话下线，登录锁定一并解除 */
    public static synchronized void userResetPassword(String username, String newPassword) {
        User u = requireUser(username);
        if (newPassword == null || newPassword.length() < 6) throw new ApiException("密码至少 6 位");
        String[] sh = hashPassword(newPassword);
        u.salt = sh[0];
        u.hash = sh[1];
        sessions.values().removeIf(s -> s.username.equals(u.username));
        LOGIN_FAILS.remove(u.username);
        save();
    }

    /** 用户自助改密（需验证旧密码），成功后当前会话保留 */
    public static synchronized void userChangePassword(String username, String oldPassword, String newPassword) {
        User u = requireUser(username);
        if (!verifyPassword(u, oldPassword)) throw new ApiException("旧密码不正确");
        if (newPassword == null || newPassword.length() < 6) throw new ApiException("新密码至少 6 位");
        String[] sh = hashPassword(newPassword);
        u.salt = sh[0];
        u.hash = sh[1];
        save();
    }

    // ---------------- 权限组 ----------------

    public static synchronized List<Group> groupList() {
        List<Group> out = new ArrayList<>();
        for (Group g : groups) {
            Group c = new Group();
            c.name = g.name;
            c.desc = g.desc;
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
        groups.add(g);
        save();
    }

    public static synchronized void groupDel(String name) {
        if (ADMIN_GROUP.equals(name)) throw new ApiException("内置 admin 组不可删除");
        Group g = findGroup(name);
        if (g == null) throw new ApiException("权限组不存在：" + name);
        boolean used = users.stream().anyMatch(u -> name.equals(u.group));
        if (used) throw new ApiException("权限组下仍有用户，请先移走用户再删除");
        groups.remove(g);
        // 同步清理引用了该组的规则
        for (Rule r : serviceRules) r.allowGroups.remove(name);
        for (Rule r : apiGroupRules) r.allowGroups.remove(name);
        serviceRules.removeIf(r -> "groups".equals(r.access) && r.allowGroups.isEmpty());
        save();
    }

    public static synchronized void groupSetDesc(String name, String desc) {
        Group g = requireGroup(name);
        g.desc = desc == null ? "" : desc.trim();
        save();
    }

    // ---------------- API 分组 ----------------

    public static synchronized List<ApiGroup> apiGroupList() {
        List<ApiGroup> out = new ArrayList<>();
        for (ApiGroup g : apiGroups) {
            ApiGroup c = new ApiGroup();
            c.name = g.name;
            c.desc = g.desc;
            c.apis = new ArrayList<>(g.apis);
            out.add(c);
        }
        return out;
    }

    public static synchronized void apiGroupAdd(String name, String desc, List<String> apis) {
        if (name == null || name.trim().isEmpty()) throw new ApiException("API 分组名不能为空");
        name = name.trim();
        if (findApiGroup(name) != null) throw new ApiException("API 分组已存在：" + name);
        ApiGroup g = new ApiGroup();
        g.name = name;
        g.desc = desc == null ? "" : desc.trim();
        g.apis = normalizePatterns(apis);
        apiGroups.add(g);
        save();
    }

    public static synchronized void apiGroupSetApis(String name, List<String> apis) {
        ApiGroup g = requireApiGroup(name);
        g.apis = normalizePatterns(apis);
        save();
    }

    public static synchronized void apiGroupDel(String name) {
        ApiGroup g = requireApiGroup(name);
        apiGroups.remove(g);
        apiGroupRules.removeIf(r -> r.target.equals(name)); // 关联的分组规则一并清理
        save();
    }

    private static List<String> normalizePatterns(List<String> apis) {
        List<String> out = new ArrayList<>();
        if (apis != null) {
            for (String p : apis) {
                String t = p == null ? "" : p.trim();
                if (!t.isEmpty()) out.add(t);
            }
        }
        if (out.isEmpty()) throw new ApiException("API 分组至少需要一个接口（支持 类.方法 或 类.* 通配）");
        return out;
    }

    // ---------------- 规则 ----------------

    public static synchronized List<Map<String, Object>> serviceRuleList() {
        return ruleInfos(serviceRules);
    }

    public static synchronized List<Map<String, Object>> apiGroupRuleList() {
        return ruleInfos(apiGroupRules);
    }

    /** 配置接口级规则（target 为 类.方法），access=groups 时 allowGroups 必填且组需存在 */
    public static synchronized void ruleSetService(String service, String access, List<String> allowGroups) {
        if (service == null || !service.trim().contains(".")) {
            throw new ApiException("接口名格式应为 类名.方法名");
        }
        Rule r = upsertRule(serviceRules, service.trim(), access, allowGroups);
        if (r != null) save();
    }

    public static synchronized void ruleDelService(String service) {
        if (serviceRules.removeIf(r -> r.target.equalsIgnoreCase(service))) save();
        else throw new ApiException("该接口没有配置规则（默认公开）");
    }

    /** 配置 API 分组级规则（对分组内全部接口批量生效） */
    public static synchronized void ruleSetApiGroup(String apiGroup, String access, List<String> allowGroups) {
        requireApiGroup(apiGroup);
        Rule r = upsertRule(apiGroupRules, apiGroup, access, allowGroups);
        if (r != null) save();
    }

    public static synchronized void ruleDelApiGroup(String apiGroup) {
        requireApiGroup(apiGroup);
        if (apiGroupRules.removeIf(r -> r.target.equals(apiGroup))) save();
        else throw new ApiException("该 API 分组没有配置规则（默认公开）");
    }

    /** 新建或更新规则；access 为 public/login 时相当于仅设登录级别 */
    private static Rule upsertRule(List<Rule> rules, String target, String access, List<String> allowGroups) {
        if (!List.of("public", "login", "groups").contains(access)) {
            throw new ApiException("access 只能为 public / login / groups");
        }
        Rule r = null;
        for (Rule x : rules) if (x.target.equalsIgnoreCase(target)) { r = x; break; }
        if (r == null) {
            r = new Rule();
            r.target = target;
            rules.add(r);
        }
        r.access = access;
        r.allowGroups = new ArrayList<>();
        if ("groups".equals(access)) {
            if (allowGroups == null || allowGroups.isEmpty()) {
                throw new ApiException("access=groups 时必须指定至少一个权限组");
            }
            for (String g : allowGroups) {
                String t = g == null ? "" : g.trim();
                if (!t.isEmpty()) {
                    requireGroup(t);
                    r.allowGroups.add(t);
                }
            }
            if (r.allowGroups.isEmpty()) throw new ApiException("allowGroups 无有效权限组");
        }
        return r;
    }

    // ---------------- 其他配置 ----------------

    public static synchronized long tokenExpireHours() {
        return tokenExpireHours;
    }

    public static synchronized void setTokenExpireHours(long hours) {
        if (hours < 1 || hours > 24 * 365) throw new ApiException("token 有效期需在 1 小时 ~ 1 年之间");
        tokenExpireHours = hours;
        save();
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
        User u = findUser(username);
        if (u == null) throw new ApiException("用户不存在：" + username);
        return u;
    }

    private static ApiGroup findApiGroup(String name) {
        for (ApiGroup g : apiGroups) if (g.name.equals(name)) return g;
        return null;
    }

    private static ApiGroup requireApiGroup(String name) {
        ApiGroup g = findApiGroup(name == null ? "" : name.trim());
        if (g == null) throw new ApiException("API 分组不存在：" + name);
        return g;
    }

    private static Map<?, ?> asMap(Object o) {
        return o instanceof Map<?, ?> m ? m : Collections.emptyMap();
    }

    private static List<?> asList(Object o) {
        return o instanceof List<?> l ? l : Collections.emptyList();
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
