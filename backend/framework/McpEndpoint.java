package framework;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/** Bounded Streamable HTTP boundary; identities and business tools are separate components. */
public final class McpEndpoint {
    public static final String MODERN_VERSION = "2026-07-28";
    public static final List<String> VERSIONS = List.of(MODERN_VERSION,"2025-11-25","2025-06-18","2025-03-26");
    private static final Set<String> LEGACY = Set.of("2025-11-25","2025-06-18","2025-03-26");
    private static final String VERSION_META = "io.modelcontextprotocol/protocolVersion";
    private static final String CAPS_META = "io.modelcontextprotocol/clientCapabilities";
    private static final int MAX_BODY = 10 * 1024 * 1024;
    private static final int MAX_SESSIONS = 1024;
    private static final Semaphore REQUESTS = new Semaphore(8);
    private static final Map<String, LegacySession> SESSIONS = new LinkedHashMap<>();
    private static volatile McpRegistry registry;
    private McpEndpoint() { }
    static void init(ApiServer server) {
        registry = new McpRegistry(server);
        synchronized(SESSIONS) { SESSIONS.clear(); }
    }

    public static final class RpcException extends RuntimeException {
        public final int code;
        public final Map<String,Object> data;
        public final int httpStatus;
        public RpcException(int code,String message) { this(code,message,Map.of()); }
        public RpcException(int code,String message,Map<String,Object> data) {
            this(code,message,data,0);
        }
        public RpcException(int code,String message,Map<String,Object> data,int httpStatus) {
            super(message); this.code=code; this.data=data==null?Map.of():data; this.httpStatus=httpStatus;
        }
    }
    private static final class LegacySession {
        final String version;
        final long expiresAt = System.currentTimeMillis() + 3_600_000L;
        String owner;
        boolean initialized;
        LegacySession(String version,String owner) { this.version=version; this.owner=owner; }
    }

    static void handle(HttpExchange ex) throws IOException {
        boolean acquired=false, modern=false;
        Object id=null;
        try {
            ex.getResponseHeaders().set("Cache-Control","no-store");
            ex.getResponseHeaders().set("X-Content-Type-Options","nosniff");
            ex.getResponseHeaders().set("Access-Control-Expose-Headers","Mcp-Session-Id, MCP-Protocol-Version, WWW-Authenticate");
            if (!originAllowed(ex)) { error(ex,403,null,-32000,"Origin is not allowed",Map.of()); return; }
            String verb=ex.getRequestMethod();
            if ("OPTIONS".equals(verb)) {
                ex.getResponseHeaders().set("Access-Control-Allow-Methods","POST, DELETE, OPTIONS");
                ex.getResponseHeaders().set("Access-Control-Allow-Headers","Content-Type, Authorization, Mcp-Session-Id, MCP-Protocol-Version, Mcp-Method, Mcp-Name");
                ex.getResponseHeaders().set("Access-Control-Max-Age","600");
                ex.sendResponseHeaders(204,-1); return;
            }
            if ("DELETE".equals(verb)) { deleteSession(ex); return; }
            if (!"POST".equals(verb)) {
                ex.getResponseHeaders().set("Allow","POST, DELETE, OPTIONS"); ex.sendResponseHeaders(405,-1); return;
            }
            if (!REQUESTS.tryAcquire()) {
                ex.getResponseHeaders().set("Retry-After","1");
                error(ex,429,null,-32000,"MCP capacity reached; retry later",Map.of()); return;
            }
            acquired=true;
            String type=header(ex,"Content-Type");
            if (type==null || !"application/json".equalsIgnoreCase(type.split(";",2)[0].trim())) {
                error(ex,415,null,-32600,"Content-Type must be application/json",Map.of()); return;
            }
            String accept=header(ex,"Accept");
            if (!accepts(accept,"application/json") || !accepts(accept,"text/event-stream")) {
                error(ex,406,null,-32600,"Accept must include application/json and text/event-stream",Map.of()); return;
            }
            String length=header(ex,"Content-Length");
            if (length!=null) {
                long count;
                try { count=Long.parseLong(length); if(count<0) throw new NumberFormatException(); }
                catch(NumberFormatException invalid) { throw new RpcException(-32600,"Invalid Content-Length"); }
                if(count>MAX_BODY) { error(ex,413,null,-32600,"MCP request exceeds 10 MiB",Map.of()); return; }
            }
            byte[] body=ex.getRequestBody().readNBytes(MAX_BODY+1);
            if(body.length>MAX_BODY) { error(ex,413,null,-32600,"MCP request exceeds 10 MiB",Map.of()); return; }
            Object parsed;
            try { parsed=McpJson.read(body); }
            catch(IllegalArgumentException invalid) { error(ex,400,null,-32700,"Invalid JSON",Map.of()); return; }
            if(!(parsed instanceof Map<?,?>)) throw new RpcException(-32600,"A single JSON-RPC object is required");
            Map<String,Object> request=map(parsed);
            if(request.containsKey("id") && validId(request.get("id"))) id=request.get("id");
            if(!"2.0".equals(request.get("jsonrpc")) || !(request.get("method") instanceof String method)
                    || method.isEmpty() || method.length()>128 || request.containsKey("result") || request.containsKey("error"))
                throw new RpcException(-32600,"Invalid JSON-RPC request");
            boolean notification=!request.containsKey("id");
            if(!notification && !validId(request.get("id"))) throw new RpcException(-32600,"Request id must be a string or an integer");
            if(request.containsKey("params") && !(request.get("params") instanceof Map<?,?>)) throw new RpcException(-32602,"params must be an object");
            Map<String,Object> params=request.containsKey("params")?map(request.get("params")):Map.of();
            if(params.containsKey("_meta") && !(params.get("_meta") instanceof Map<?,?>)) throw new RpcException(-32602,"_meta must be an object");
            Map<String,Object> meta=params.containsKey("_meta")?map(params.get("_meta")):Map.of();
            String version=header(ex,"MCP-Protocol-Version");
            if(version!=null && !VERSIONS.contains(version)) throw unsupported(version);
            modern=MODERN_VERSION.equals(version) || meta.containsKey(VERSION_META) || "server/discover".equals(method);
            if(modern) validateModern(ex,method,params,meta,version);
            if(notification) {
                if(modern || !method.startsWith("notifications/")) throw new RpcException(-32600,"Unsupported client notification");
                McpAccess.Auth auth=authenticate(ex,true);
                LegacySession session=legacySession(ex,version,auth);
                if("notifications/initialized".equals(method)) { synchronized(SESSIONS) { session.initialized=true; } }
                else if("notifications/cancelled".equals(method) && !validId(params.get("requestId"))) throw new RpcException(-32602,"Cancellation requires requestId");
                // Cancelling an HTTP invocation never cancels an already queued crawler task.
                ex.sendResponseHeaders(202,-1); return;
            }
            if("initialize".equals(method) && !modern) { success(ex,id,initialize(ex,params),false,method); return; }
            if("server/discover".equals(method) && modern) { success(ex,id,discover(),true,method); return; }
            if("ping".equals(method) && !modern) { success(ex,id,Map.of(),false,method); return; }
            McpAccess.Auth auth=authenticate(ex,true);
            if(!modern && !legacySession(ex,version,auth).initialized) throw new RpcException(-32600,"Send notifications/initialized before invoking MCP features");
            if(registry==null) throw new IllegalStateException("MCP registry unavailable");
            success(ex,id,registry.handle(method,params,auth),modern,method);
        } catch(RpcException invalid) {
            if(invalid.httpStatus==429) ex.getResponseHeaders().set("Retry-After","1");
            error(ex,invalid.httpStatus>0?invalid.httpStatus:modern && invalid.code==-32601?404:400,id,invalid.code,invalid.getMessage(),invalid.data);
        } catch(ApiException denied) {
            int status=denied.ret==401?401:denied.ret==403?403:400;
            if(status==401) ex.getResponseHeaders().set("WWW-Authenticate","Bearer realm=\"crawler-mcp\"");
            error(ex,status,id,-32000,status==401?"Account MCP communication token required or expired":"MCP access denied",Map.of());
        } catch(Exception failure) {
            System.err.println("[MCP] Request failed: "+failure.getClass().getSimpleName());
            error(ex,500,id,-32603,"Internal MCP error",Map.of());
        } finally {
            McpAccess.clearRequest();
            if(acquired) REQUESTS.release();
            ex.close();
        }
    }

    private static Map<String,Object> initialize(HttpExchange ex,Map<String,Object> params) {
        if(!(params.get("protocolVersion") instanceof String version) || !LEGACY.contains(version)) throw unsupported(params.get("protocolVersion"));
        String headerVersion=header(ex,"MCP-Protocol-Version");
        if(headerVersion!=null && !version.equals(headerVersion)) throw new RpcException(-32600,"initialize protocol version does not match the request header");
        if(!(params.get("capabilities") instanceof Map<?,?>) || !(params.get("clientInfo") instanceof Map<?,?> info)
                || !(info.get("name") instanceof String name) || name.isBlank() || !(info.get("version") instanceof String))
            throw new RpcException(-32602,"initialize requires capabilities and clientInfo.name/version");
        McpAccess.Auth auth=authenticate(ex,false);
        String sid=UUID.randomUUID().toString().replace("-","");
        synchronized(SESSIONS) {
            cleanSessions();
            if(SESSIONS.size()>=MAX_SESSIONS) throw new RpcException(-32000,"MCP session capacity reached; retry later",Map.of(),429);
            SESSIONS.put(sid,new LegacySession(version,owner(auth)));
        }
        ex.getResponseHeaders().set("Mcp-Session-Id",sid);
        return Map.of("protocolVersion",version,"capabilities",capabilities(),"serverInfo",serverInfo(),"instructions",instructions());
    }
    private static Map<String,Object> discover() {
        return Map.of("supportedVersions",VERSIONS,"capabilities",capabilities(),"instructions",instructions(),"ttlMs",3_600_000,"cacheScope","public");
    }
    private static Map<String,Object> capabilities() {
        return Map.of("tools",Map.of("listChanged",false),"resources",Map.of("listChanged",false,"subscribe",false),"prompts",Map.of("listChanged",false));
    }
    private static Map<String,Object> serverInfo() { return Map.of("name","pi-crawler-api","version","2.0.0"); }
    private static String instructions() {
        return "使用账号的 MCP 通讯 Token 作为 Bearer 凭据；工具目录继承账号当前权限。先查询任务和业务，再按授权修改。"
                +"任务运行返回入队结果，不表示采集完成；暂停保留当前执行轮次。脚本先保存草稿，发布需要独立权限及版本检查。";
    }
    private static void validateModern(HttpExchange ex,String method,Map<String,Object> params,Map<String,Object> meta,String headerVersion) {
        if(!(meta.get(VERSION_META) instanceof String version) || headerVersion==null || !headerVersion.equals(version))
            throw new RpcException(-32020,"MCP-Protocol-Version must match per-request protocolVersion");
        if(!MODERN_VERSION.equals(version)) throw unsupported(version);
        if(!(meta.get(CAPS_META) instanceof Map<?,?>)) throw new RpcException(-32602,"Modern requests require clientCapabilities metadata");
        if(meta.containsKey("io.modelcontextprotocol/clientInfo")) {
            Object provided=meta.get("io.modelcontextprotocol/clientInfo");
            if(!(provided instanceof Map<?,?> info) || !(info.get("name") instanceof String) || !(info.get("version") instanceof String))
                throw new RpcException(-32602,"clientInfo requires a name and version");
        }
        if(!method.equals(header(ex,"Mcp-Method"))) throw new RpcException(-32020,"Mcp-Method must match the request method");
        String source=switch(method) { case "tools/call","prompts/get"->"name"; case "resources/read"->"uri"; default->null; };
        if(source!=null && (!(params.get(source) instanceof String value) || !value.equals(decodedHeader(header(ex,"Mcp-Name")))))
            throw new RpcException(-32020,"Mcp-Name must match the request name or uri");
    }
    private static RpcException unsupported(Object requested) {
        return new RpcException(-32022,"Unsupported protocol version",Map.of("supported",VERSIONS,"requested",requested instanceof String?requested:""));
    }
    private static McpAccess.Auth authenticate(HttpExchange ex,boolean required) {
        String authorization=header(ex,"Authorization");
        if(authorization==null) { if(required) throw new ApiException(401,"MCP credential required"); return null; }
        if(authorization.length()<8 || !authorization.regionMatches(true,0,"Bearer ",0,7)) throw new ApiException(401,"MCP Bearer credential required");
        String bearer=authorization.substring(7).trim();
        if(bearer.isEmpty() || bearer.length()>512 || bearer.chars().anyMatch(Character::isWhitespace)) throw new ApiException(401,"Invalid MCP credential");
        return McpAccess.authenticate(bearer);
    }
    private static LegacySession legacySession(HttpExchange ex,String version,McpAccess.Auth auth) {
        String sid=header(ex,"Mcp-Session-Id");
        synchronized(SESSIONS) {
            cleanSessions();
            LegacySession session=sid==null?null:SESSIONS.get(sid);
            if(session==null) throw new RpcException(-32000,"MCP session missing or expired; initialize again",Map.of(),404);
            if(version!=null && !session.version.equals(version)) throw unsupported(version);
            if(version==null && !"2025-03-26".equals(session.version)) throw new RpcException(-32600,"MCP-Protocol-Version header is required");
            String principal=owner(auth);
            if(session.owner!=null && !session.owner.equals(principal)) throw new ApiException(403,"MCP session belongs to another credential");
            if(session.owner==null) session.owner=principal;
            return session;
        }
    }
    private static void deleteSession(HttpExchange ex) throws IOException {
        String version=header(ex,"MCP-Protocol-Version");
        if(MODERN_VERSION.equals(version)) { ex.getResponseHeaders().set("Allow","POST, OPTIONS"); ex.sendResponseHeaders(405,-1); return; }
        McpAccess.Auth auth=authenticate(ex,true);
        legacySession(ex,version,auth);
        synchronized(SESSIONS) { SESSIONS.remove(header(ex,"Mcp-Session-Id")); }
        ex.sendResponseHeaders(204,-1);
    }
    private static String owner(McpAccess.Auth auth) { return auth==null?null:auth.username()+"\n"+auth.clientId(); }
    private static void cleanSessions() { long now=System.currentTimeMillis(); SESSIONS.values().removeIf(s->s.expiresAt<=now); }

    private static boolean originAllowed(HttpExchange ex) {
        String origin;
        try { origin=header(ex,"Origin"); } catch(RpcException invalid) { return false; }
        if(origin==null) return true;
        try {
            URI uri=URI.create(origin); String host=uri.getHost();
            if(!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || host==null || uri.getUserInfo()!=null
                    || uri.getRawQuery()!=null || uri.getRawFragment()!=null || !uri.getRawPath().isEmpty()) return false;
            host=normalizeHost(host);
            String local=ex.getLocalAddress()==null || ex.getLocalAddress().getAddress()==null?"":normalizeHost(ex.getLocalAddress().getAddress().getHostAddress());
            boolean allowed=Set.of("localhost","127.0.0.1","::1","0:0:0:0:0:0:0:1").contains(host) || !local.isEmpty() && local.equals(host);
            for(String configured:System.getProperty("crawler.mcp.allowedOrigins","").split(",")) if(!configured.isBlank() && configured.trim().equals(origin)) allowed=true;
            if(!allowed) return false;
            ex.getResponseHeaders().set("Access-Control-Allow-Origin",origin); ex.getResponseHeaders().set("Vary","Origin"); return true;
        } catch(IllegalArgumentException invalid) { return false; }
    }
    private static String normalizeHost(String host) { return host.toLowerCase(Locale.ROOT).replace("[","").replace("]",""); }
    private static String header(HttpExchange ex,String name) {
        List<String> values=ex.getRequestHeaders().get(name);
        if(values==null || values.isEmpty()) return null;
        if(values.size()!=1) throw new RpcException(-32600,"Duplicate request header");
        return values.get(0);
    }
    private static String decodedHeader(String value) {
        if(value==null) return null;
        if(value.startsWith("=?base64?") && value.endsWith("?=")) {
            try { return McpJson.utf8(Base64.getDecoder().decode(value.substring(9,value.length()-2))); }
            catch(IllegalArgumentException invalid) { throw new RpcException(-32020,"Invalid Mcp-Name header encoding"); }
        }
        for(int i=0;i<value.length();i++) if(value.charAt(i)<32 || value.charAt(i)>126) throw new RpcException(-32020,"Invalid Mcp-Name header characters");
        return value;
    }
    private static boolean accepts(String value,String required) {
        if(value==null) return false;
        for(String part:value.split(",")) {
            String[] parameters=part.trim().split(";");
            if(!required.equalsIgnoreCase(parameters[0].trim())) continue;
            boolean enabled=true;
            for(int i=1;i<parameters.length;i++) if(parameters[i].trim().toLowerCase(Locale.ROOT).startsWith("q=")) {
                try { double q=Double.parseDouble(parameters[i].trim().substring(2)); if(!Double.isFinite(q)||q<=0||q>1) enabled=false; }
                catch(NumberFormatException invalid) { enabled=false; }
            }
            if(enabled) return true;
        }
        return false;
    }
    private static boolean validId(Object id) {
        return id instanceof String s && s.length()<=256 || id instanceof Long || id instanceof Integer || id instanceof BigInteger
                || id instanceof BigDecimal decimal && decimal.scale()<=0;
    }
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object value) { return (Map<String,Object>)value; }
    private static void success(HttpExchange ex,Object id,Map<String,Object> value,boolean modern,String method) throws IOException {
        Map<String,Object> result=new LinkedHashMap<>(value);
        if(modern) {
            result.put("resultType","complete");
            Map<String,Object> meta=result.get("_meta") instanceof Map<?,?> old?new LinkedHashMap<>(map(old)):new LinkedHashMap<>();
            meta.put("io.modelcontextprotocol/serverInfo",serverInfo()); result.put("_meta",meta);
            if(Set.of("tools/list","resources/list","resources/templates/list","resources/read","prompts/list").contains(method)) {
                result.putIfAbsent("ttlMs",30_000); result.put("cacheScope","private");
            }
        } else { result.remove("resultType"); result.remove("ttlMs"); result.remove("cacheScope"); }
        Map<String,Object> response=new LinkedHashMap<>(); response.put("jsonrpc","2.0"); response.put("id",id); response.put("result",result); send(ex,200,response);
    }
    private static void error(HttpExchange ex,int status,Object id,int code,String message,Map<String,Object> data) throws IOException {
        Map<String,Object> detail=new LinkedHashMap<>(); detail.put("code",code); detail.put("message",message); if(data!=null&&!data.isEmpty()) detail.put("data",data);
        Map<String,Object> response=new LinkedHashMap<>(); response.put("jsonrpc","2.0");
        // Modern error schema omits an unknown id; legacy JSON-RPC retains its null-id form.
        if(id!=null || !MODERN_VERSION.equals(ex.getRequestHeaders().getFirst("MCP-Protocol-Version"))) response.put("id",id);
        response.put("error",detail); send(ex,status,response);
    }
    private static void send(HttpExchange ex,int status,Map<String,Object> response) throws IOException {
        byte[] bytes=Json.write(response).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type","application/json; charset=utf-8"); ex.sendResponseHeaders(status,bytes.length);
        try(OutputStream output=ex.getResponseBody()) { output.write(bytes); }
    }
}
