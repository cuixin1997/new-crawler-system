package framework;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** MCP credentials are separate from interactive sessions. Never persist a raw secret. */
public final class McpAccess {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ThreadLocal<Context> REQUEST = new ThreadLocal<>();
    private static final Map<String, String> SCOPES = new LinkedHashMap<>();
    static {
        SCOPES.put("task:read", "查询任务、子任务、来源和日志");
        SCOPES.put("task:write", "创建、编辑和调度任务");
        SCOPES.put("task:delete", "预览和删除任务");
        SCOPES.put("business:read", "查询业务");
        SCOPES.put("business:write", "管理业务与设备绑定（管理员）");
        SCOPES.put("device:read", "查询设备和应用目录");
        SCOPES.put("device:write", "管理设备（管理员）");
        SCOPES.put("script:read", "读取已发布脚本");
        SCOPES.put("script:draft", "编辑和校验脚本草稿（管理员）");
        SCOPES.put("script:publish", "发布和回滚脚本（管理员）");
        SCOPES.put("script:delete", "删除脚本（管理员）");
        SCOPES.put("task:admin", "任务执行授权及业务批量重置（管理员）");
        SCOPES.put("resources:read", "读取项目契约资源");
        SCOPES.put("prompts:read", "读取排障与开发工作流");
    }
    private static final Set<String> ADMIN_SCOPES = Set.of("business:write", "device:write", "script:draft",
            "script:publish", "script:delete", "task:admin");

    private McpAccess() { }

    public record Auth(String username, String token, Set<String> scopes, boolean admin, String clientId) {
        public Auth { scopes = Set.copyOf(scopes); }
        public void requireScope(String scope) {
            synchronized (AuthManager.class) {
                Context c = requireContext(this);
                validate(c.row, true);
                if (!scopes.contains(scope)) throw new ApiException(403, "MCP 凭据缺少权限范围：" + scope);
                if (ADMIN_SCOPES.contains(scope) && !isAdmin(username))
                    throw new ApiException(403, "此 MCP 能力仅管理员可用");
            }
        }
    }

    private record Context(Auth auth, Map<String, Object> row, AuthManager.Session session) { }

    public static void ensure() {
        Db.execute("CREATE TABLE IF NOT EXISTS auth_mcp_credential ("
                + "id VARCHAR(32) NOT NULL PRIMARY KEY, username VARCHAR(32) NOT NULL UNIQUE,"
                + "owner_version CHAR(64) NOT NULL, name VARCHAR(80) NOT NULL, secret_hash CHAR(64) NOT NULL,"
                + "scopes TEXT NOT NULL, created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL,"
                + "revoked_at BIGINT NOT NULL DEFAULT 0, INDEX idx_mcp_owner (username,created_at))"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    public static List<Map<String, Object>> scopeInfo(String username) {
        boolean admin = isAdmin(username);
        List<Map<String, Object>> result = new ArrayList<>();
        SCOPES.forEach((name, title) -> {
            if (admin || !ADMIN_SCOPES.contains(name))
                result.add(Map.of("name", name, "description", title, "admin", ADMIN_SCOPES.contains(name)));
        });
        return result;
    }

    public static Map<String, Object> create(String username, String expectedCredentialId) {
        synchronized (AuthManager.class) {
            AuthManager.User user = requireUser(username);
            synchronized (Db.class) {
                Map<String,Object> previous = ownCredential(username);
                String currentId = previous == null ? "" : String.valueOf(previous.get("id"));
                if (!currentId.equals(expectedCredentialId == null ? "" : expectedCredentialId))
                    throw new ApiException(409, "账号Token已变化，请刷新后再重新生成");
                String id = randomHex(16), secret = "mcp_" + id + "_" + randomHex(32);
                long created = now(), expires = 253402300799L;
                // Unique username and a single atomic statement ensure exactly one current token.
                Db.execute("INSERT INTO auth_mcp_credential (id,username,owner_version,name,secret_hash,scopes,created_at,expires_at,revoked_at) VALUES (?,?,?,?,?,?,?,?,0)"
                        + " ON DUPLICATE KEY UPDATE id=VALUES(id),owner_version=VALUES(owner_version),name=VALUES(name),secret_hash=VALUES(secret_hash),scopes=VALUES(scopes),created_at=VALUES(created_at),expires_at=VALUES(expires_at),revoked_at=0",
                        id, username, ownerVersion(user), "账号 MCP 通讯Token", hash(secret), Json.write(new ArrayList<>(SCOPES.keySet())), created, expires);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("credentialId", id); out.put("username", username); out.put("secret", secret);
                out.put("createdAt", created); out.put("active", true);
                return out;
            }
        }
    }

    public static List<Map<String, Object>> list(String username) {
        synchronized (AuthManager.class) {
            AuthManager.User user = requireUser(username);
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> row : Db.query("SELECT id,username,owner_version,name,created_at,expires_at,revoked_at FROM auth_mcp_credential WHERE username = ? LIMIT 1", username)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("credentialId", row.get("id")); item.put("name", row.get("name"));
                item.put("createdAt", row.get("created_at")); item.put("expiresAt", row.get("expires_at"));
                item.put("revokedAt", row.get("revoked_at"));
                item.put("active", number(row.get("revoked_at")) == 0 && number(row.get("expires_at")) > now()
                        && ownerVersion(user).equals(row.get("owner_version")));
                out.add(item);
            }
            return out;
        }
    }

    public static Map<String,Object> info(String username) {
        List<Map<String,Object>> rows = list(username);
        if (rows.isEmpty()) return Map.of("exists", false, "active", false, "credentialId", "", "username", username);
        Map<String,Object> out = new LinkedHashMap<>(rows.get(0));
        out.put("exists", true); out.put("username", username);
        return out;
    }

    private static Map<String,Object> ownCredential(String username) {
        List<Map<String,Object>> rows = Db.query("SELECT id FROM auth_mcp_credential WHERE username = ? LIMIT 1", username);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public static void revoke(String username, String credentialId) {
        synchronized (AuthManager.class) {
            requireUser(username);
            if (credentialId == null || !credentialId.matches("[0-9a-f]{32}")) throw new ApiException("凭据编号无效");
            Map<String,Object> current = ownCredential(username);
            if (current == null || !credentialId.equals(current.get("id")))
                throw new ApiException(409, "账号Token已变化，请刷新后再撤销");
            Db.execute("UPDATE auth_mcp_credential SET revoked_at = ? WHERE id = ? AND username = ? AND revoked_at = 0", now(), credentialId, username);
        }
    }

    public static Auth authenticate(String bearer) {
        clearRequest();
        if (bearer == null || !bearer.matches("mcp_[0-9a-f]{32}_[0-9a-f]{64}")) throw unauthorized();
        synchronized (AuthManager.class) {
            String id = bearer.substring(4, 36);
            Map<String, Object> row = load(id);
            if (row == null || !MessageDigest.isEqual(hash(bearer).getBytes(StandardCharsets.US_ASCII),
                    String.valueOf(row.get("secret_hash")).getBytes(StandardCharsets.US_ASCII))) throw unauthorized();
            validate(row, false);
            LinkedHashSet<String> scopes = new LinkedHashSet<>();
            Object parsed = Json.read(String.valueOf(row.get("scopes")));
            if (!(parsed instanceof List<?> values)) throw unauthorized();
            for (Object value : values) if (value instanceof String scope && SCOPES.containsKey(scope)) scopes.add(scope);
            String username = String.valueOf(row.get("username"));
            Auth auth = new Auth(username, "mcp-internal-" + randomHex(32), scopes, isAdmin(username), id);
            AuthManager.Session session = new AuthManager.Session();
            session.username = username; session.token = auth.token(); session.loginAt = now();
            session.expireAt = number(row.get("expires_at"));
            REQUEST.set(new Context(auth, row, session));
            return auth;
        }
    }

    /** Called only by AuthManager; leaked internal tokens cannot authenticate another thread. */
    static AuthManager.Session delegatedSession(String token) {
        Context c = REQUEST.get();
        if (c == null || !c.auth.token().equals(token)) return null;
        try { validate(c.row, true); return c.session; }
        catch (ApiException denied) { clearRequest(); return null; }
    }

    public static void clearRequest() { REQUEST.remove(); }

    public static boolean delegated() { return REQUEST.get() != null; }

    /** Identity only; never exports a raw credential to background device work. */
    public static String debugCredentialIdentity() {
        Context context = REQUEST.get();
        return context == null ? "" : context.auth.clientId();
    }

    /** Background authorization for a device lease; account/credential changes apply immediately. */
    public static boolean debugCredentialValid(String username, String credentialId) {
        synchronized (AuthManager.class) {
            Map<String,Object> row = load(credentialId);
            if (row == null || !username.equals(row.get("username"))) return false;
            try { validate(row, false); return true; }
            catch (ApiException denied) { return false; }
        }
    }


    /** Stable across token rotation, isolated from a deleted/recreated or rekeyed account. */
    static String receiptPrincipal(Auth auth) {
        Context c = requireContext(auth);
        return auth.username() + "\n" + c.row.get("owner_version");
    }

    private static Context requireContext(Auth auth) {
        Context c = REQUEST.get();
        if (c == null || c.auth != auth) throw unauthorized();
        return c;
    }

    private static void validate(Map<String, Object> row, boolean reload) {
        Map<String, Object> current = reload ? load(String.valueOf(row.get("id"))) : row;
        if (current == null || number(current.get("revoked_at")) != 0 || number(current.get("expires_at")) <= now()) throw unauthorized();
        AuthManager.User user = AuthManager.findUser(String.valueOf(current.get("username")));
        if (user == null || !ownerVersion(user).equals(current.get("owner_version"))) throw unauthorized();
        if (!String.valueOf(row.get("scopes")).equals(String.valueOf(current.get("scopes")))) throw unauthorized();
    }

    private static Map<String, Object> load(String id) {
        List<Map<String, Object>> rows = Db.query("SELECT id,username,owner_version,name,secret_hash,scopes,created_at,expires_at,revoked_at FROM auth_mcp_credential WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }
    private static AuthManager.User requireUser(String username) {
        AuthManager.User user = AuthManager.findUser(username);
        if (user == null) throw unauthorized();
        return user;
    }
    private static boolean isAdmin(String username) {
        AuthManager.User user = AuthManager.findUser(username);
        return user != null && AuthManager.ADMIN_GROUP.equals(user.group);
    }
    private static String ownerVersion(AuthManager.User user) { return hash(user.username + "\n" + user.salt + "\n" + user.hash + "\n" + user.createdAt); }
    private static ApiException unauthorized() { return new ApiException(401, "MCP 凭据无效、已过期或已撤销，请在网页 MCP 接入页重新创建"); }
    private static long now() { return System.currentTimeMillis() / 1000; }
    private static long number(Object value) { return value instanceof Number n ? n.longValue() : 0; }
    private static String randomHex(int bytes) { byte[] data = new byte[bytes]; RANDOM.nextBytes(data); return java.util.HexFormat.of().formatHex(data); }
    private static String hash(String value) {
        try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
