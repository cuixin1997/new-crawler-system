package framework;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

/**
 * π 风格接口服务器（零依赖，只用 JDK 自带 HttpServer）。
 * <ul>
 *   <li>路由：http://host:port/?s=类名.方法名 ，也支持 /api/类名/方法名，不传默认 Site.Index</li>
 *   <li>参数：接口类 getRules() 声明规则，框架自动做类型转换与校验</li>
 *   <li>文档：/docs 自动生成全部接口文档（含在线调试）与执行器 WS 协议；/apis 输出接口清单 JSON，/wsproto 输出 WS 协议数据</li>
 *   <li>返回：统一 {"ret":200, "data":..., "msg":""}</li>
 * </ul>
 */
public class ApiServer {

    // Script.DraftSave 最多接收 4MiB 文件内容；JSON 转义及表单百分号编码会放大请求体。
    // 20MiB 覆盖正常文件快照的编码开销，同时保留请求体硬上限。
    private static final int MAX_REQUEST_BODY_BYTES = 20 * 1024 * 1024;
    // Task.UploadData accepts 20MiB UTF-8 JSON, whose form percent encoding can
    // require three bytes per byte. Only an explicit URL route gets this budget.
    private static final int MAX_UPLOAD_BODY_BYTES = 64 * 1024 * 1024;

    private final int port;
    private HttpServer server;
    private ExecutorService workers;
    private volatile boolean ready;
    /** 接口类名 -> 类（TreeMap 保证文档顺序稳定） */
    private final Map<String, Class<? extends Api>> apiClasses = new TreeMap<>();

    public ApiServer(int port) {
        this.port = port;
    }

    /** Reserve HTTP before database writes; until start completes, only return 503. */
    public synchronized void bind() throws IOException {
        if (server != null) return;
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", ex -> {
            if (!ready) {
                try { send(ex, 503, "application/json; charset=utf-8", ApiResult.fail(503, "服务正在启动").toJson()); }
                finally { ex.close(); }
            } else handle(ex);
        });
        workers = Executors.newFixedThreadPool(32);
        server.setExecutor(workers);
        // JDK HttpServer.stop does not release an unstarted bound listener.
        server.start();
    }

    public synchronized void start() throws IOException {
        bind();
        discoverApis();
        McpEndpoint.init(this);

        ready = true;

        System.out.println("=======================================================");
        System.out.println("  π 风格接口服务已启动（零依赖，只需 JDK）");
        System.out.println("  接口文档 : http://localhost:" + port + "/docs");
        System.out.println("  接口首页 : http://localhost:" + port + "/?s=Site.Index");
        System.out.println("  已发现接口类 : " + String.join(", ", apiClasses.keySet()));
        System.out.println("  按 Ctrl+C 停止服务");
        System.out.println("=======================================================");
    }

    public synchronized void stop() {
        ready = false;
        if (server != null) { server.stop(0); server = null; }
        if (workers != null) { workers.shutdownNow(); workers = null; }
    }

    /** 扫描源码 api 目录自动发现接口类：新增/删除接口类后重启即生效，无需改动框架 */
    @SuppressWarnings("unchecked")
    private void discoverApis() {
        File[] files = new File("api").listFiles((d, name) -> name.endsWith(".java"));
        if (files == null || files.length == 0) {
            System.out.println("[警告] 未在 api/ 目录发现接口类");
            return;
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File f : files) {
            String cn = f.getName().substring(0, f.getName().length() - 5);
            if (!cn.matches("[A-Za-z_][A-Za-z0-9_]*")) continue; // 仅加载合法 Java 标识符命名的类
            try {
                Class<?> c = Class.forName("api." + cn);
                if (Api.class.isAssignableFrom(c) && !Modifier.isAbstract(c.getModifiers())) {
                    apiClasses.put(cn, (Class<? extends Api>) c);
                }
            } catch (ClassNotFoundException e) {
                System.out.println("[警告] 无法加载 api." + cn + "，请先编译（运行 run.bat）");
            }
        }
    }

    // ---------------- 请求处理 ----------------

    private void handle(HttpExchange ex) throws IOException {
        try {
            // MCP owns its Origin/CORS policy, including preflight requests.
            if ("/mcp".equals(ex.getRequestURI().getPath())) {
                McpEndpoint.handle(ex);
                return;
            }
            if ("OPTIONS".equals(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
                ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, token, Authorization, Mcp-Session-Id, MCP-Protocol-Version");
                ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
                ex.sendResponseHeaders(204, -1);
                return;
            }
            String path = ex.getRequestURI().getPath();
            if ("/docs".equals(path) || "/docs/".equals(path)) {
                send(ex, 200, "text/html; charset=utf-8", DocsPage.html());
                return;
            }
            // 旧内置管理页已删除（由前端 /ui/ 管理后台取代）：/admin 跳转过去，保留旧入口
            if ("/admin".equals(path) || "/admin/".equals(path)) {
                ex.getResponseHeaders().set("Location", "/ui/");
                ex.sendResponseHeaders(302, -1);
                return;
            }
            // 前端静态资源（frontend 构建产物）：/ui/ 或 /ui/index.html
            if ("/ui".equals(path)) {
                ex.getResponseHeaders().set("Location", "/ui/");
                ex.sendResponseHeaders(302, -1);
                return;
            }
            if ("/ui/".equals(path) || path.startsWith("/ui/")) {
                serveUi(ex, path);
                return;
            }
            if ("/favicon.ico".equals(path)) {
                ex.sendResponseHeaders(204, -1);
                return;
            }
            if ("/apis".equals(path)) {
                send(ex, 200, "application/json; charset=utf-8", Json.write(manifest()));
                return;
            }
            // 执行器 WS 协议文档数据（/docs 页「执行器 WS 协议」分组渲染）
            if ("/wsproto".equals(path)) {
                send(ex, 200, "application/json; charset=utf-8", ApiResult.ok(WsProtocol.doc()).toJson());
                return;
            }

            // 解析参数：查询串 + POST 表单（x-www-form-urlencoded）合并
            Map<String, String> raw = new LinkedHashMap<>();
            String q = ex.getRequestURI().getRawQuery();
            if (q != null) parsePairs(q, raw);
            if (raw.keySet().stream().anyMatch(key -> key.toLowerCase(java.util.Locale.ROOT).matches(".*(password|secret|webhook|uploadtoken).*"))) {
                send(ex, 200, "application/json; charset=utf-8", ApiResult.fail(400, "敏感参数必须通过POST请求体提交，不能放在URL中").toJson());
                return;
            }
            int bodyLength = 0;
            if ("POST".equals(ex.getRequestMethod()) || "PUT".equals(ex.getRequestMethod())) {
                // 无论 Content-Type 都消费请求体，避免 keep-alive 连接被残留数据污染。
                String anticipatedService = requestedService(raw, path);
                int bodyLimit = isUploadService(anticipatedService) ? MAX_UPLOAD_BODY_BYTES
                        : anticipatedService != null && anticipatedService.toLowerCase(java.util.Locale.ROOT).startsWith("devicedebug.") ? 6 * 1024 * 1024 : MAX_REQUEST_BODY_BYTES;
                byte[] body = ex.getRequestBody().readNBytes(bodyLimit + 1);
                bodyLength = body.length;
                if (body.length > bodyLimit) {
                    send(ex, 200, "application/json; charset=utf-8",
                            ApiResult.fail(400, "请求体超过 " + (bodyLimit / 1024 / 1024) + "MiB 上限").toJson());
                    return;
                }
                String ct = ex.getRequestHeaders().getFirst("Content-Type");
                if (ct != null && ct.toLowerCase().contains("application/x-www-form-urlencoded")) {
                    parsePairs(new String(body, StandardCharsets.UTF_8), raw);
                }
            }

            // 确定服务名：?s= 或 ?service= 或 /api/类/方法
            String service = requestedService(raw, path);
            raw.remove("s"); raw.remove("service");
            if (service == null || service.isEmpty()) service = defaultService();
            service = service.trim();
            if (service.toLowerCase(java.util.Locale.ROOT).startsWith("mcp.")) {
                ex.getResponseHeaders().set("Cache-Control", "no-store");
                if (("Mcp.Create".equalsIgnoreCase(service) || "Mcp.Revoke".equalsIgnoreCase(service))
                        && !"POST".equals(ex.getRequestMethod())) {
                    send(ex, 200, "application/json; charset=utf-8", ApiResult.fail(400, "MCP凭据变更必须使用POST").toJson());
                    return;
                }
            }
            if (service.toLowerCase(java.util.Locale.ROOT).startsWith("devicedebug.")) {
                ex.getResponseHeaders().set("Cache-Control", "no-store");
                String debugAction=service.substring(service.lastIndexOf('.')+1).toLowerCase(java.util.Locale.ROOT);
                if (java.util.Set.of("command","acquire","release","upload").contains(debugAction)
                        && !"POST".equals(ex.getRequestMethod())) {
                    send(ex, 200, "application/json; charset=utf-8", ApiResult.fail(400, "设备调试命令和上传必须使用POST").toJson());
                    return;
                }
                if (bodyLength > 6 * 1024 * 1024) {
                    send(ex, 200, "application/json; charset=utf-8", ApiResult.fail(413, "设备调试请求体超过6MiB").toJson());
                    return;
                }
            }
            // Form fields may override the URL route. A large upload envelope
            // must never grant the larger body allowance to another endpoint.
            if (bodyLength > MAX_REQUEST_BODY_BYTES && !isUploadService(service)) {
                send(ex, 200, "application/json; charset=utf-8", ApiResult.fail(400, "请求体超过 20MiB 上限").toJson());
                return;
            }

            // 提取登录 token（框架专用参数，不注入业务接口）：Header token / Authorization Bearer / 参数 token
            String token = ex.getRequestHeaders().getFirst("token");
            if (token == null || token.isEmpty()) {
                String bearer = ex.getRequestHeaders().getFirst("Authorization");
                if (bearer != null && bearer.toLowerCase().startsWith("bearer ")) token = bearer.substring(7).trim();
            }
            if (token == null || token.isEmpty()) token = raw.remove("token");
            else raw.remove("token");
            if (token != null && token.isEmpty()) token = null;

            send(ex, 200, "application/json; charset=utf-8", invoke(service, raw, token).toJson());
        } catch (Exception e) {
            e.printStackTrace();
            try {
                send(ex, 200, "application/json; charset=utf-8",
                        ApiResult.fail(500, "服务器内部错误：" + e).toJson());
            } catch (IOException ignored) {
            }
        } finally {
            ex.close();
        }
    }

    private static boolean isUploadService(String service) {
        return service != null && "Task.UploadData".equalsIgnoreCase(service.trim());
    }

    private static String requestedService(Map<String, String> raw, String path) {
        String service = raw.get("s");
        if (service == null || service.isEmpty()) service = raw.get("service");
        if ((service == null || service.isEmpty()) && path.startsWith("/api/")) {
            String[] seg = path.split("/");
            if (seg.length >= 4) service = seg[2] + "." + seg[3];
        }
        return service;
    }

    // ---------------- 前端静态托管（frontend/dist） ----------------

    private static final java.nio.file.Path UI_ROOT = java.nio.file.Path.of("..", "frontend", "dist");

    /** 托管 /ui/* 为 frontend 构建产物（HashRouter 无需 SPA fallback，直接精准文件匹配） */
    private void serveUi(HttpExchange ex, String path) throws IOException {
        if (!Files.exists(UI_ROOT) || !Files.isDirectory(UI_ROOT)) {
            send(ex, 200, "text/html; charset=utf-8",
                    "<h3>前端尚未构建</h3><p>请在 frontend/ 目录执行：<code>npm install && npm run build</code>，"
                            + "构建产物会出现在 frontend/dist 并由本服务托管；开发模式可直接 <code>npm run dev</code>（端口 5173）。</p>");
            return;
        }
        String rel = path.substring("/ui/".length());
        if (rel.isEmpty()) rel = "index.html";
        java.nio.file.Path f = UI_ROOT.resolve(rel).normalize();
        // 防路径穿越：解析后必须仍在 dist 内
        if (!f.startsWith(UI_ROOT.normalize()) || !Files.isRegularFile(f)) {
            f = UI_ROOT.resolve("index.html"); // 兜底首页（未知子路径）
        }
        String name = f.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase();
        String ct = switch (ext) {
            case "html", "htm" -> "text/html; charset=utf-8";
            case "js", "mjs" -> "text/javascript; charset=utf-8";
            case "css" -> "text/css; charset=utf-8";
            case "json", "map" -> "application/json; charset=utf-8";
            case "svg" -> "image/svg+xml";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "ico" -> "image/x-icon";
            case "woff" -> "font/woff";
            case "woff2" -> "font/woff2";
            case "txt" -> "text/plain; charset=utf-8";
            default -> "application/octet-stream";
        };
        byte[] b = Files.readAllBytes(f);
        ex.getResponseHeaders().set("Content-Type", ct);
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    private String defaultService() {
        if (apiClasses.containsKey("Site")) return "Site.Index";
        return apiClasses.keySet().stream().findFirst().map(c -> c + ".Index").orElse("Site.Index");
    }

    /** 调用一个接口服务：定位类与方法 -> 登录鉴权 -> 校验参数 -> 反射执行 -> 统一返回（McpEndpoint 复用） */
    ApiResult invoke(String service, Map<String, String> raw, String token) {
        int dot = service.lastIndexOf('.');
        if (dot <= 0 || dot == service.length() - 1) {
            return ApiResult.fail(400, "非法的服务名：" + service + "，格式应为 类名.方法名");
        }
        String className = service.substring(0, dot);
        String methodName = service.substring(dot + 1);

        Class<? extends Api> clazz = findClass(className);
        if (clazz == null) {
            return ApiResult.fail(404, "接口类不存在：" + className + "（可用：" + String.join(" / ", apiClasses.keySet()) + "）");
        }
        Method m = findMethod(clazz, methodName);
        if (m == null) {
            return ApiResult.fail(404, "接口方法不存在：" + service);
        }

        // 登录与权限拦截：放行返回 null（未配置规则的接口默认公开）
        ApiResult denied = AuthManager.check(service, token);
        if (denied != null) return denied;

        Api inst;
        try {
            inst = clazz.getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            return ApiResult.fail(500, "接口类实例化失败（需要 public 类和无参构造）：" + clazz.getName());
        }
        inst.token = token;
        inst.session = AuthManager.session(token);

        // 按规则校验并注入参数
        List<ApiParam> rules = inst.getRules().get(methodName.toLowerCase());
        if (rules == null) rules = List.of();
        for (ApiParam r : rules) {
            String err = resolveParam(inst, r, raw.get(r.name));
            if (err != null) return ApiResult.fail(400, err);
        }

        try {
            Object data = m.invoke(inst);
            return data instanceof ApiResult ar ? ar : ApiResult.ok(data);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof ApiException ae) {
                return ApiResult.fail(ae.ret, cause.getMessage());
            }
            cause.printStackTrace();
            return ApiResult.fail(500, "接口执行出错：" + cause);
        } catch (Exception e) {
            e.printStackTrace();
            return ApiResult.fail(500, "接口调用失败：" + e);
        }
    }

    /** 校验并转换单个参数：出错返回错误提示，成功写入 inst.params 返回 null */
    private String resolveParam(Api inst, ApiParam r, String raw) {
        String v = raw;
        if (v == null || v.isEmpty()) {
            if (r.def != null) {
                v = r.def;
            } else if (r.require) {
                return "参数 " + r.name + " 必填";
            } else {
                return null; // 可选且未传：不注入
            }
        }
        try {
            switch (r.type) {
                case "int", "long" -> {
                    // int 用 Integer.parseInt：超出 int 范围会报错，而不是强转截断成错误值
                    long n = "int".equals(r.type)
                            ? (long) Integer.parseInt(v.trim())
                            : Long.parseLong(v.trim());
                    if (r.min != Integer.MIN_VALUE && n < r.min) return "参数 " + r.name + " 不能小于 " + r.min;
                    if (r.max != Integer.MAX_VALUE && n > r.max) return "参数 " + r.name + " 不能大于 " + r.max;
                    inst.params.put(r.name, "int".equals(r.type) ? (Object) (int) n : (Object) n);
                }
                case "float", "double" -> {
                    double d = Double.parseDouble(v.trim());
                    if (r.min != Integer.MIN_VALUE && d < r.min) return "参数 " + r.name + " 不能小于 " + r.min;
                    if (r.max != Integer.MAX_VALUE && d > r.max) return "参数 " + r.name + " 不能大于 " + r.max;
                    inst.params.put(r.name, d);
                }
                case "bool", "boolean" -> {
                    String s = v.trim().toLowerCase();
                    if (List.of("1", "true", "yes", "on").contains(s)) inst.params.put(r.name, Boolean.TRUE);
                    else if (List.of("0", "false", "no", "off").contains(s)) inst.params.put(r.name, Boolean.FALSE);
                    else return "参数 " + r.name + " 需为布尔值（1/0/true/false）";
                }
                case "enum" -> {
                    if (r.range.length > 0 && !Arrays.asList(r.range).contains(v)) {
                        return "参数 " + r.name + " 只能为：" + String.join(" / ", r.range);
                    }
                    inst.params.put(r.name, v);
                }
                case "array" -> inst.params.put(r.name, new ArrayList<>(Arrays.asList(v.split(","))));
                default -> { // string
                    int len = v.length();
                    if (r.min != Integer.MIN_VALUE && len < r.min) return "参数 " + r.name + " 长度不能小于 " + r.min;
                    if (r.max != Integer.MAX_VALUE && len > r.max) return "参数 " + r.name + " 长度不能大于 " + r.max;
                    inst.params.put(r.name, v);
                }
            }
        } catch (NumberFormatException e) {
            return "参数 " + r.name + " 需为" + ("float".equals(r.type) || "double".equals(r.type) ? "小数" : "整数")
                    + "（或超出范围），收到：" + v;
        }
        return null;
    }

    private Class<? extends Api> findClass(String name) {
        for (Map.Entry<String, Class<? extends Api>> e : apiClasses.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
        }
        return null;
    }

    private Method findMethod(Class<? extends Api> clazz, String name) {
        for (Method m : interfaceMethods(clazz)) {
            if (m.getName().equalsIgnoreCase(name)) return m;
        }
        return null;
    }

    /** 一个接口类的全部对外方法：本类声明的 public 非 static 方法（getRules 除外） */
    private List<Method> interfaceMethods(Class<? extends Api> clazz) {
        List<Method> list = new ArrayList<>();
        for (Method m : clazz.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (!Modifier.isPublic(mod) || Modifier.isStatic(mod) || m.isSynthetic() || m.isBridge()) continue;
            if ("getRules".equals(m.getName())) continue;
            if (m.getParameterCount() != 0) continue; // 带形参的方法无法用 URL 参数调用，不对外暴露
            list.add(m);
        }
        list.sort(Comparator.comparing(Method::getName));
        return list;
    }

    // ---------------- 文档清单（/docs 页的数据来源） ----------------

    Map<String, Object> manifest() {
        List<Object> classes = new ArrayList<>();
        for (Map.Entry<String, Class<? extends Api>> e : apiClasses.entrySet()) {
            Class<? extends Api> clazz = e.getValue();
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("class", e.getKey());
            Title ct = clazz.getAnnotation(Title.class);
            cm.put("title", ct != null ? ct.value() : e.getKey());
            Desc cd = clazz.getAnnotation(Desc.class);
            cm.put("desc", cd != null ? cd.value() : "");

            List<Object> methods = new ArrayList<>();
            for (Method m : interfaceMethods(clazz)) {
                Map<String, Object> mm = new LinkedHashMap<>();
                mm.put("service", e.getKey() + "." + m.getName());
                mm.put("name", m.getName());
                Title t = m.getAnnotation(Title.class);
                mm.put("title", t != null ? t.value() : m.getName());
                Desc d = m.getAnnotation(Desc.class);
                mm.put("desc", d != null ? d.value() : "");
                ReturnNote rn = m.getAnnotation(ReturnNote.class);
                mm.put("returnNote", rn != null ? rn.value() : "");
                // 生效权限（公开/需登录/限组），供 /docs 徽标与 /admin 授权页展示
                mm.put("access", AuthManager.effective(e.getKey() + "." + m.getName()));

                List<Object> ps = new ArrayList<>();
                try {
                    Api inst = clazz.getDeclaredConstructor().newInstance();
                    List<ApiParam> rules = inst.getRules().get(m.getName().toLowerCase());
                    if (rules != null) {
                        for (ApiParam r : rules) {
                            Map<String, Object> pm = new LinkedHashMap<>();
                            pm.put("name", r.name);
                            pm.put("type", r.type);
                            pm.put("require", r.require);
                            pm.put("def", r.def == null ? "" : r.def);
                            pm.put("min", r.min == Integer.MIN_VALUE ? null : r.min);
                            pm.put("max", r.max == Integer.MAX_VALUE ? null : r.max);
                            pm.put("range", r.range);
                            pm.put("desc", r.desc);
                            ps.add(pm);
                        }
                    }
                } catch (Exception ignored) {
                }
                mm.put("params", ps);
                methods.add(mm);
            }
            cm.put("methods", methods);
            classes.add(cm);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ret", 200);
        out.put("data", classes);
        out.put("msg", "");
        return out;
    }

    // ---------------- 工具 ----------------

    private void parsePairs(String qs, Map<String, String> out) {
        for (String pair : qs.split("&")) {
            if (pair.isEmpty()) continue;
            int i = pair.indexOf('=');
            String k = i < 0 ? pair : pair.substring(0, i);
            String v = i < 0 ? "" : pair.substring(i + 1);
            try {
                k = URLDecoder.decode(k, StandardCharsets.UTF_8);
                v = URLDecoder.decode(v, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
            }
            if (!k.isEmpty()) out.put(k, v);
        }
    }

    private void send(HttpExchange ex, int status, String contentType, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }
}
