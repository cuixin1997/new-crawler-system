package framework;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MCP（Model Context Protocol）端点：/mcp，Streamable HTTP 传输（POST 单 JSON 响应模式）。
 *
 * <p>把 /apis 接口清单动态映射为 MCP tools，其他同事在 MCP 客户端（ZCode/Claude Code 等）
 * 配置 url 即可让 AI 直接调用本系统全部接口，新增接口重启后自动出现。
 *
 * <p>登录态：每个 MCP 会话（Mcp-Session-Id）可绑定一个系统 token——AI 先调内置工具
 * pi_login(username, password)，之后本会话所有 tools/call 自动携带登录态；
 * 未登录也可直接调用公开接口。token 过期/被踢时会话绑定自动解除，重新 pi_login 即可。
 */
public final class McpEndpoint {

    private static ApiServer server;
    /** MCP 会话 id -&gt; 系统登录 token（仅内存，服务重启即失效） */
    private static final Map<String, String> SESSION_TOKENS = new ConcurrentHashMap<>();
    private static final int MAX_BODY = 10 * 1024 * 1024;
    private static final int MAX_UPLOAD_BODY = 128 * 1024 * 1024;

    private McpEndpoint() {
    }

    static void init(ApiServer s) {
        server = s;
    }

    static void handle(HttpExchange ex) throws IOException {
        try {
            String m = ex.getRequestMethod();
            if ("GET".equals(m)) {
                // 不提供 SSE 推流通道（协议允许）
                ex.getResponseHeaders().set("Allow", "POST, DELETE");
                ex.sendResponseHeaders(405, -1);
                return;
            }
            if ("DELETE".equals(m)) {
                String sid = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
                if (sid != null) SESSION_TOKENS.remove(sid);
                ex.sendResponseHeaders(204, -1);
                return;
            }
            if (!"POST".equals(m)) {
                ex.getResponseHeaders().set("Allow", "POST, DELETE");
                ex.sendResponseHeaders(405, -1);
                return;
            }

            byte[] body = ex.getRequestBody().readNBytes(MAX_UPLOAD_BODY + 1);
            if (body.length > MAX_UPLOAD_BODY) {
                reply(ex, null, -32600, "请求体超过 128MiB 上限", null);
                return;
            }
            Map<String, Object> req;
            try {
                Object o = Json.read(new String(body, StandardCharsets.UTF_8));
                if (!(o instanceof Map)) throw new IllegalArgumentException("顶层必须是 JSON 对象");
                req = asMap(o);
            } catch (Exception e) {
                reply(ex, null, -32700, "JSON 解析失败：" + e.getMessage(), null);
                return;
            }

            Object id = req.get("id");
            if (id == null) { // notification（如 notifications/initialized）：仅需确认，无响应体
                ex.sendResponseHeaders(202, -1);
                return;
            }
            String method = str(req.get("method"));
            Map<String, Object> params = asMap(req.get("params"));
            if (body.length > MAX_BODY && !("tools/call".equals(method) && "Task_uploadData".equals(str(params.get("name"))))) {
                reply(ex, id, -32600, "普通MCP请求体超过10MiB上限", null);
                return;
            }
            try {
                switch (method == null ? "" : method) {
                    case "initialize" -> reply(ex, id, 0, null, initialize(ex, params));
                    case "ping" -> reply(ex, id, 0, null, Map.of());
                    case "tools/list" -> {
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("tools", buildTools());
                        reply(ex, id, 0, null, out);
                    }
                    case "tools/call" -> reply(ex, id, 0, null, callTool(ex, params));
                    default -> reply(ex, id, -32601, "Method not found: " + method, null);
                }
            } catch (ApiException ae) {
                reply(ex, id, -32000, ae.getMessage(), null);
            }
        } catch (Exception e) {
            e.printStackTrace();
            try {
                reply(ex, null, -32603, "内部错误：" + e, null);
            } catch (IOException ignored) {
            }
        } finally {
            ex.close();
        }
    }

    // ---------------- 协议方法 ----------------

    private static Map<String, Object> initialize(HttpExchange ex, Map<String, Object> params) {
        String sid = UUID.randomUUID().toString().replace("-", "");
        // 客户端重连（携带旧会话 id）时继承登录态，避免要求重新 pi_login
        String old = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
        if (old != null) {
            String t = SESSION_TOKENS.remove(old);
            if (t != null && AuthManager.session(t) != null) SESSION_TOKENS.put(sid, t);
        }
        ex.getResponseHeaders().set("Mcp-Session-Id", sid);

        String ver = str(params.get("protocolVersion"));
        if (ver.isEmpty()) ver = "2025-03-26";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocolVersion", ver);
        out.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        out.put("serverInfo", Map.of("name", "pi-crawler-api", "version", "1.0"));
        out.put("instructions", "本服务把爬虫系统后端的全部 HTTP 接口映射为工具："
                + "公开接口可直接调用；受控接口请先调用 pi_login(username, password) 登录，"
                + "登录态在本会话内自动保持；返回 ret!=200 时 msg 为错误说明。");
        return out;
    }

    private static List<Map<String, Object>> buildTools() {
        List<Map<String, Object>> tools = new ArrayList<>();
        // 内置登录工具（tool 名规范不含点，系统接口名里的点映射为下划线，故用 pi_ 前缀避免冲突）
        Map<String, Object> loginProps = new LinkedHashMap<>();
        loginProps.put("username", Map.of("type", "string", "description", "用户名"));
        loginProps.put("password", Map.of("type", "string", "description", "密码"));
        tools.add(tool("pi_login", "登录系统：受控接口（需登录/限权限组）调用前必须先登录；登录态绑定本 MCP 会话",
                Map.of("type", "object", "properties", loginProps,
                        "required", List.of("username", "password"))));
        tools.add(tool("pi_logout", "退出登录并解除本会话的登录态", Map.of("type", "object")));

        Map<String, Object> manifest = server.manifest();
        Object data = manifest.get("data");
        if (!(data instanceof List<?> classes)) return tools;
        for (Object c : classes) {
            Map<String, Object> cm = asMap(c);
            String classTitle = str(cm.get("title"));
            for (Object mo : asList(cm.get("methods"))) {
                Map<String, Object> mm = asMap(mo);
                String service = str(mm.get("service"));
                if (service.isEmpty()) continue;
                Map<String, Object> acc = asMap(mm.get("access"));
                StringBuilder desc = new StringBuilder("[").append(classTitle).append("] ")
                        .append(str(mm.get("title")));
                if (!str(mm.get("desc")).isEmpty()) desc.append(" — ").append(str(mm.get("desc")));
                String access = str(acc.get("access"));
                if ("login".equals(access)) desc.append("（需登录：先 pi_login）");
                else if ("groups".equals(access)) desc.append("（需登录且属于权限组：")
                        .append(asList(acc.get("allowGroups")).stream().map(String::valueOf)
                                .collect(java.util.stream.Collectors.joining("/"))).append("）");
                Map<String, Object> schema = buildSchema(asList(mm.get("params")));
                tools.add(tool(service.replace('.', '_'), desc.toString(), schema));
            }
        }
        return tools;
    }

    /** ApiParam 规则 -&gt; JSON Schema（object） */
    private static Map<String, Object> buildSchema(List<?> params) {
        Map<String, Object> props = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (Object p : params) {
            Map<String, Object> pm = asMap(p);
            String name = str(pm.get("name"));
            String type = str(pm.get("type"));
            Map<String, Object> prop = new LinkedHashMap<>();
            switch (type) {
                case "int", "long" -> prop.put("type", "integer");
                case "float", "double" -> prop.put("type", "number");
                case "bool", "boolean" -> prop.put("type", "boolean");
                case "array" -> {
                    prop.put("type", "array");
                    prop.put("items", Map.of("type", "string"));
                }
                case "enum" -> {
                    prop.put("type", "string");
                    prop.put("enum", asList(pm.get("range")));
                }
                default -> prop.put("type", "string");
            }
            String d = str(pm.get("desc"));
            if (!d.isEmpty()) prop.put("description", d);
            String def = str(pm.get("def"));
            if (!def.isEmpty()) prop.put("default", def);
            props.put(name, prop);
            if (Boolean.TRUE.equals(pm.get("require"))) required.add(name);
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        if (!required.isEmpty()) schema.put("required", required);
        return schema;
    }

    private static Map<String, Object> tool(String name, String description, Map<String, Object> inputSchema) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("name", name);
        t.put("description", description);
        t.put("inputSchema", inputSchema);
        return t;
    }

    private static Map<String, Object> callTool(HttpExchange ex, Map<String, Object> params) {
        String name = str(params.get("name"));
        Map<String, Object> args = asMap(params.get("arguments"));
        String sid = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
        String text;
        boolean isError;
        if (name.isEmpty()) {
            return result("缺少工具名", true);
        }
        if ("pi_login".equals(name)) {
            if (sid == null) return result("MCP 客户端未携带会话 id，无法保持登录态（请重新 initialize）", true);
            try {
                AuthManager.Session s = AuthManager.login(str(args.get("username")), str(args.get("password")));
                SESSION_TOKENS.put(sid, s.token);
                AuthManager.User u = AuthManager.findUser(s.username);
                return result("登录成功：用户 " + s.username + "，权限组 " + (u == null ? "?" : u.group)
                        + "。本会话后续调用将自动携带登录态（有效期至 " + s.expireAt + "）", false);
            } catch (ApiException ae) {
                return result(ae.getMessage(), true);
            }
        }
        if ("pi_logout".equals(name)) {
            if (sid != null) {
                String t = SESSION_TOKENS.remove(sid);
                if (t != null) AuthManager.logout(t);
            }
            return result("已退出登录", false);
        }
        // 业务接口：tool 名（点已转下划线）-> service
        String service = resolveService(name);
        if (service == null) {
            return result("未知接口：" + name + "（请以 tools/list 返回的工具为准）", true);
        }
        Map<String, String> raw = flatten(args);
        String piToken = sid == null ? null : SESSION_TOKENS.get(sid);
        ApiResult r = server.invoke(service, raw, piToken);
        if (r.ret == 401 && sid != null) SESSION_TOKENS.remove(sid); // 登录态失效，解除绑定
        return result(r.toJson(), r.ret != 200);
    }

    /** 在当前接口清单里把 tool 名（. 已转 _）解析回 类.方法 */
    private static String resolveService(String toolName) {
        Object data = server.manifest().get("data");
        if (!(data instanceof List<?> classes)) return null;
        for (Object c : classes) {
            for (Object mo : asList(asMap(c).get("methods"))) {
                String service = str(asMap(mo).get("service"));
                if (!service.isEmpty() && service.replace('.', '_').equals(toolName)) return service;
            }
        }
        return null;
    }

    /** MCP arguments -&gt; 接口查询参数（数组拼逗号，布尔转 1/0） */
    private static Map<String, String> flatten(Map<String, Object> args) {
        Map<String, String> raw = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : args.entrySet()) {
            Object v = e.getValue();
            if (v == null) continue;
            String s;
            if (v instanceof List<?> l) s = String.join(",", l.stream().map(String::valueOf).toList());
            else if (v instanceof Boolean b) s = b ? "1" : "0";
            else s = String.valueOf(v);
            raw.put(e.getKey(), s);
        }
        raw.remove("token"); // token 由会话绑定提供，不作为业务参数
        return raw;
    }

    private static Map<String, Object> result(String text, boolean isError) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", List.of(Map.of("type", "text", "text", text)));
        out.put("isError", isError);
        return out;
    }

    // ---------------- JSON-RPC 响应 ----------------

    private static void reply(HttpExchange ex, Object id, int code, String msg, Object result) throws IOException {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        if (id != null) resp.put("id", id);
        else resp.put("id", null);
        if (code != 0) resp.put("error", Map.of("code", code, "message", msg == null ? "error" : msg));
        else resp.put("result", result == null ? Map.of() : result);
        byte[] b = Json.write(resp).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    // ---------------- 辅助 ----------------

    private static Map<String, Object> asMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> mm = (Map<String, Object>) m;
            return mm;
        }
        return new LinkedHashMap<>();
    }

    private static List<?> asList(Object o) {
        if (o instanceof List<?> l) return l;
        if (o instanceof Object[] a) return List.of(a); // manifest 内存结构里 range 是 String[]
        return List.of();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
