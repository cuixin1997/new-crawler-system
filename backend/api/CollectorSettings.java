package api;

import framework.ApiException;
import framework.Json;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.ZoneId;
import java.util.*;

/** Local private configuration. Credentials are never returned by configuration APIs. */
final class CollectorSettings {
    private static final Path FILE = Path.of("data", "collector.json");
    private static Map<String, Object> cached;
    private CollectorSettings() {}

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?>)) throw new ApiException("配置必须是 JSON 对象");
        return new LinkedHashMap<>((Map<String, Object>) value);
    }
    static String str(Map<String, Object> m, String k, String fallback) {
        Object v = m.get(k); return v == null ? fallback : String.valueOf(v);
    }
    static boolean bool(Map<String, Object> m, String k) { return Boolean.TRUE.equals(m.get(k)); }
    static int number(Map<String, Object> m, String k, int fallback, int min, int max) {
        Object v = m.get(k);
        if (v == null) return fallback;
        if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue() != n.intValue()
                || n.intValue() < min || n.intValue() > max) throw new ApiException(k + " 必须是 " + min + "~" + max + " 的整数");
        return n.intValue();
    }
    private static Map<String, Object> defaults() {
        Map<String, Object> c = new LinkedHashMap<>();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("enabled", false); r.put("host", ""); r.put("port", 5672); r.put("tls", false);
        r.put("managementPort", 15672); r.put("managementTls", false);
        r.put("username", ""); r.put("password", ""); r.put("virtualHost", "/");
        r.put("exchange", ""); r.put("routingKey", ""); r.put("timeoutSeconds", 10);
        r.put("queueMode", "fixed"); r.put("queuePrefix", "");
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("enabled", false); d.put("webhook", ""); d.put("secret", "");
        d.put("events", List.of("quota", "upload_failure", "task_failure")); d.put("minimumIntervalSeconds", 300);
        c.put("rabbit", r); c.put("ding", d); c.put("limits", List.of()); return c;
    }
    static synchronized Map<String, Object> snapshot() {
        if (cached == null) {
            try { cached = Files.exists(FILE) ? validate(object(Json.read(Files.readString(FILE, StandardCharsets.UTF_8))), defaults(), false) : defaults(); }
            catch (Exception e) { throw new ApiException(500, "采集配置文件读取失败，请检查 data/collector.json"); }
        }
        return object(Json.read(Json.write(cached)));
    }
    static synchronized Map<String, Object> publicConfig() {
        Map<String, Object> c = snapshot();
        Map<String, Object> r = object(c.get("rabbit")), d = object(c.get("ding"));
        r.put("hasPassword", !str(r,"password","").isEmpty()); r.remove("password");
        d.put("hasWebhook", !str(d,"webhook","").isEmpty()); d.put("hasSecret", !str(d,"secret","").isEmpty());
        d.remove("webhook"); d.remove("secret"); c.put("rabbit", r); c.put("ding", d); return c;
    }
    static synchronized void save(String json) {
        Map<String, Object> next;
        try { next = validate(object(Json.read(json)), snapshot(), true); }
        catch (ApiException e) { throw e; }
        catch (Exception e) { throw new ApiException("配置 JSON 无效"); }
        Path tmp = FILE.resolveSibling("collector.json.tmp");
        try {
            Files.createDirectories(FILE.getParent()); Files.writeString(tmp, Json.write(next), StandardCharsets.UTF_8);
            try { Files.move(tmp, FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, FILE, StandardCopyOption.REPLACE_EXISTING); }
            cached = next;
        } catch (Exception e) { throw new ApiException(500, "采集配置保存失败"); }
    }
    private static void text(Map<String, Object> m, String key, int max) {
        String v = str(m,key,"");
        if (v.length() > max || v.chars().anyMatch(x -> x < 32 || x == 127)) throw new ApiException(key + " 长度超限或包含控制字符");
        m.put(key,v);
    }
    private static Map<String, Object> validate(Map<String, Object> raw, Map<String, Object> old, boolean preserveSecrets) {
        Map<String, Object> c = new LinkedHashMap<>();
        Map<String, Object> r = object(raw.getOrDefault("rabbit", old.get("rabbit")));
        Map<String, Object> d = object(raw.getOrDefault("ding", old.get("ding")));
        Map<String, Object> prevR = object(old.get("rabbit")), prevD = object(old.get("ding"));
        if (preserveSecrets) {
            for (String k : List.of("password")) if (str(r,k,"").isEmpty() && !bool(r,"clearPassword")) r.put(k,prevR.get(k));
            for (String k : List.of("webhook","secret")) if (str(d,k,"").isEmpty() && !bool(d,"clear" + Character.toUpperCase(k.charAt(0)) + k.substring(1))) d.put(k,prevD.get(k));
        }
        Map<String,Object> nr = new LinkedHashMap<>(), nd = new LinkedHashMap<>();
        nr.put("enabled", bool(r,"enabled")); nr.put("tls",bool(r,"tls"));
        nr.put("port",number(r,"port",bool(r,"tls")?5671:5672,1,65535));
        nr.put("managementTls", bool(r,"managementTls"));
        nr.put("managementPort",number(r,"managementPort",bool(r,"managementTls")?15671:15672,1,65535));
        nr.put("timeoutSeconds",number(r,"timeoutSeconds",10,2,30));
        String queueMode = str(r,"queueMode","fixed");
        if (!Set.of("fixed","url").contains(queueMode)) throw new ApiException("queueMode 仅支持 fixed/url");
        String queuePrefix = str(r,"queuePrefix","");
        if (queuePrefix.length()>64 || !queuePrefix.matches("[A-Za-z0-9_]*")) throw new ApiException("队列前缀仅支持64位以内字母、数字和下划线");
        nr.put("queueMode",queueMode); nr.put("queuePrefix",queuePrefix);
        for (String k : List.of("host","username","password","virtualHost","exchange","routingKey")) {
            nr.put(k,str(r,k,k.equals("virtualHost")?"/":"")); text(nr,k,k.equals("password")?4096:255);
        }
        for (String k : List.of("username","virtualHost","exchange","routingKey")) if (str(nr,k,"").getBytes(StandardCharsets.UTF_8).length > 255) throw new ApiException(k+" UTF-8 长度不能超过255字节");
        if (bool(nr,"enabled") && (str(nr,"host","").isBlank() || str(nr,"username","").isBlank()
                || (queueMode.equals("fixed") && str(nr,"routingKey","").isBlank()))) throw new ApiException("启用 RabbitMQ 需填写主机、用户名；固定模式还需 routingKey");
        nd.put("enabled",bool(d,"enabled")); nd.put("minimumIntervalSeconds",number(d,"minimumIntervalSeconds",300,10,86400));
        for (String k : List.of("webhook","secret")) { nd.put(k,str(d,k,"")); text(nd,k,4096); }
        String url = str(nd,"webhook","");
        if (!url.isEmpty()) {
            try {
                java.net.URI u = java.net.URI.create(url);
                if (!"https".equals(u.getScheme()) || !"oapi.dingtalk.com".equals(u.getHost()) || u.getUserInfo()!=null || u.getFragment()!=null || (u.getPort()!=-1 && u.getPort()!=443) || !"/robot/send".equals(u.getPath()) || u.getQuery()==null || !u.getQuery().startsWith("access_token=") || u.getQuery().contains("&")) throw new IllegalArgumentException();
            } catch (Exception e) { throw new ApiException("钉钉Webhook需为官方 https://oapi.dingtalk.com/robot/send?access_token=... 地址"); }
        }
        if (bool(nd,"enabled") && url.isEmpty()) throw new ApiException("启用钉钉通知需填写Webhook");
        Object events = d.getOrDefault("events", List.of("quota","upload_failure","task_failure"));
        if (!(events instanceof List<?> ev) || ev.size()>4 || !Set.of("quota","cooldown","upload_failure","task_failure").containsAll(ev)) throw new ApiException("钉钉事件配置无效");
        nd.put("events", new ArrayList<>(new LinkedHashSet<>((List<?>) events)));
        Object limits = raw.getOrDefault("limits",old.getOrDefault("limits",List.of()));
        if (!(limits instanceof List<?> rows) || rows.size()>100) throw new ApiException("最多配置100个APP限流策略");
        List<Map<String,Object>> policies = new ArrayList<>(); Set<String> apps=new HashSet<>();
        for (Object row : (List<?>) limits) {
            Map<String,Object> p=object(row), np=new LinkedHashMap<>();
            String app = str(p,"targetApp","");
            if (!app.matches("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+") || app.length()>255 || !apps.add(app)) throw new ApiException("APP包名无效或重复");
            String zone=str(p,"timezone","Asia/Shanghai");
            try { ZoneId.of(zone); } catch (Exception e) { throw new ApiException("时区无效"); }
            np.put("targetApp",app); np.put("timezone",zone);
            np.put("requestLimit",number(p,"requestLimit",0,0,100000000)); np.put("restSeconds",number(p,"restSeconds",0,0,86400)); np.put("dailyLimit",number(p,"dailyLimit",0,0,100000000));
            if (((Number)np.get("requestLimit")).intValue()>0 && ((Number)np.get("restSeconds")).intValue()==0) throw new ApiException("启用请求间歇需填写休息秒数");
            policies.add(np);
        }
        c.put("rabbit",nr); c.put("ding",nd); c.put("limits",policies); return c;
    }
    static Map<String,Object> runtimePolicy(String targetApp) {
        for (Object p : (List<?>)snapshot().get("limits")) { Map<String,Object> m=object(p); if (Objects.equals(m.get("targetApp"),targetApp)) return m; }
        Map<String,Object> p=new LinkedHashMap<>(); p.put("targetApp",targetApp==null?"":targetApp); p.put("requestLimit",0); p.put("restSeconds",0); p.put("dailyLimit",0); p.put("timezone","Asia/Shanghai"); return p;
    }
}
