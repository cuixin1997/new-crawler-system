package api;

import framework.ApiException;
import framework.AuthManager;
import framework.Db;
import framework.Json;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Device-owned snapshots of launchable application names/package names, without application data. */
final class DeviceAppStore {
    private static String schema = "";

    private static void ensure() {
        String identity = Json.write(Db.info());
        if (identity.equals(schema)) return;
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_device_app_catalog (device_id BIGINT PRIMARY KEY,"
                + " apps MEDIUMTEXT NOT NULL, reported_at BIGINT NOT NULL,"
                + " FOREIGN KEY (device_id) REFERENCES crawler_device(id) ON DELETE CASCADE)"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='设备可启动应用名称和包名快照'");
        schema = identity;
    }

    static Object report(String username, String token, String deviceName, String raw) {
        List<Map<String, Object>> apps = normalize(raw);
        synchronized (AuthManager.class) {
            CollectionStore.requireSession(username, token);
            synchronized (Db.class) {
                List<Map<String, Object>> devices = Db.query("SELECT id,username,enabled FROM crawler_device WHERE name = ?", deviceName);
                if (devices.isEmpty()) throw new ApiException("设备尚未注册，请先同步上线");
                Map<String, Object> device = devices.get(0);
                if (!username.equals(device.get("username")) || number(device.get("enabled")) != 1)
                    throw new ApiException(403, "只能上报当前账号已启用设备的应用列表");
                ensure();
                long at = System.currentTimeMillis() / 1000;
                Db.execute("INSERT INTO crawler_device_app_catalog (device_id,apps,reported_at) VALUES (?,?,?)"
                        + " ON DUPLICATE KEY UPDATE apps=VALUES(apps),reported_at=VALUES(reported_at)",
                        device.get("id"), Json.write(apps), at);
                return Map.of("count", apps.size(), "updatedAt", at);
            }
        }
    }

    static Object read(String username, String token, long deviceId) {
        synchronized (AuthManager.class) {
            CollectionStore.requireSession(username, token);
            AuthManager.User user = AuthManager.findUser(username);
            if (!AuthManager.ADMIN_GROUP.equals(user.group)) throw new ApiException(403, "应用列表仅管理员可读取");
            synchronized (Db.class) {
                List<Map<String, Object>> devices = Db.query("SELECT id,name,online,enabled FROM crawler_device WHERE id = ?", deviceId);
                if (devices.isEmpty()) throw new ApiException("设备不存在");
                ensure();
                Map<String, Object> device = devices.get(0);
                List<Map<String, Object>> snapshots = Db.query("SELECT apps,reported_at FROM crawler_device_app_catalog WHERE device_id = ?", deviceId);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("deviceId", deviceId);
                out.put("deviceName", device.get("name"));
                out.put("online", number(device.get("online")) == 1);
                out.put("enabled", number(device.get("enabled")) == 1);
                out.put("updatedAt", snapshots.isEmpty() ? 0L : number(snapshots.get(0).get("reported_at")));
                out.put("apps", snapshots.isEmpty() ? List.of() : Json.read(String.valueOf(snapshots.get(0).get("apps"))));
                return out;
            }
        }
    }

    private static List<Map<String, Object>> normalize(String raw) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > 262144) throw new ApiException("应用列表最多256 KiB");
        Object parsed;
        try { parsed = Json.read(raw); } catch (RuntimeException invalid) { throw new ApiException("apps 必须为应用列表 JSON 数组"); }
        if (!(parsed instanceof List<?> list) || list.size() > 1000) throw new ApiException("apps 必须为最多1000个应用的 JSON 数组");
        Map<String, Map<String, Object>> unique = new LinkedHashMap<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> app) || !(app.get("packageName") instanceof String pkg)
                    || pkg.length() > 255 || !pkg.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
                    || !(app.get("label") instanceof String label) || label.length() > 128
                    || label.chars().anyMatch(Character::isISOControl)) throw new ApiException("应用名称或包名无效");
            unique.putIfAbsent(pkg, Map.of("packageName", pkg, "label", label.isBlank() ? pkg : label.trim()));
        }
        List<Map<String, Object>> apps = new ArrayList<>(unique.values());
        apps.sort(Comparator.comparing(app -> String.valueOf(app.get("packageName"))));
        return apps;
    }

    private static long number(Object value) { return value instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(value)); }
}
