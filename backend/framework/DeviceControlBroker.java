package framework;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** Independent device control channel. All state uses Auth -> Db ordering; no network waits in either lock. */
public final class DeviceControlBroker {
    public static final int MAX_RESULT_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ARTIFACT_BYTES = 2 * 1024 * 1024, MAX_PENDING = 200, MAX_CONNECTIONS = 128;
    private static final long RESULT_KEEP_MS = 5 * 60_000L, STATE_SILENCE_MS = 45_000L;
    private static final Set<String> WRITES = Set.of("ui_action","app_open","app_stop","app_restart","template_register","debug_acquire","debug_release");
    private static final Set<String> OPERATIONS = Set.of("snapshot","screenshot","ui_tree","ui_query","ui_action","app_state","app_open","app_stop","app_restart","ocr","find_image","hook_status","template_register","debug_acquire","debug_release");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<Long, Channel> channels = new HashMap<>();
    private static final Map<Long, Channel> devices = new HashMap<>();
    private static final Map<Long, Lease> leases = new HashMap<>();
    private static final Map<String, Operation> operations = new LinkedHashMap<>();
    private static final Map<String, String> activeKeys = new HashMap<>();
    private static WsServer transport;
    private static ScheduledExecutorService sweeper;
    private static ExecutorService output;
    static LongSupplier clock = System::currentTimeMillis;
    private DeviceControlBroker() { }

    private static final class Actor {
        String username, sessionToken, credentialId, principal;
    }
    private static final class Channel {
        long conn, deviceId, lastState;
        String name, username, token, epoch;
        Map<String,Object> capabilities, state;
    }
    private static final class Lease {
        String id, epoch;
        long deviceId, expires;
        Actor actor;
        boolean ready;
    }
    private static final class Operation {
        String id, operation, key, fingerprint, nonce, uploadToken, epoch, status = "accepted", error = "";
        long deviceId, created, expires, keepUntil;
        Actor actor;
        boolean sent;
        Map<String,Object> result;
        Map<String,Map<String,Object>> artifacts = new LinkedHashMap<>();
    }

    public static void ensure() {
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_device_debug_receipt (receipt_key CHAR(64) PRIMARY KEY,"
                + " request_hash CHAR(64) NOT NULL, username VARCHAR(32) NOT NULL, actor_version CHAR(64) NOT NULL, device_id BIGINT NOT NULL,"
                + " operation_id CHAR(32) NOT NULL UNIQUE, record_json MEDIUMTEXT NOT NULL, created_at BIGINT NOT NULL)"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    public static void start(WsServer ws) {
        synchronized (AuthManager.class) {
            transport = ws;
            if (output == null || output.isShutdown()) output = new ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(256),r -> {Thread t=new Thread(r,"device-control-output");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
            if (sweeper != null) sweeper.shutdownNow();
            sweeper = Executors.newSingleThreadScheduledExecutor(r -> {Thread t=new Thread(r,"device-control-sweep");t.setDaemon(true);return t;});
            sweeper.scheduleWithFixedDelay(DeviceControlBroker::sweepSafely,2,2,TimeUnit.SECONDS);
        }
    }

    public static void stop() {
        synchronized (AuthManager.class) {
            if (sweeper != null) sweeper.shutdownNow();
            if (output != null) output.shutdownNow();
            sweeper=null;output=null;transport=null;
            channels.clear();devices.clear();leases.clear();operations.clear();activeKeys.clear();
        }
    }

    public static boolean authenticated(long conn) { synchronized(AuthManager.class) {return channels.containsKey(conn);} }
    public static void closed(long conn) { synchronized(AuthManager.class) {Channel c=channels.get(conn);if(c!=null)drop(c,"控制连接已断开");} }
    public static void deviceDisabled(long id) { synchronized(AuthManager.class) {Channel c=devices.get(id);if(c!=null){drop(c,"设备已停用");closeAsync(c.conn,"设备已停用");}} }

    /** Called inside TaskManager's atomic claim boundary, for HTTP and WS workers alike. */
    public static boolean blocksTask(String deviceName) {
        synchronized(AuthManager.class) {
            long now=clock.getAsLong();
            for(Lease lease:leases.values()) {Channel c=devices.get(lease.deviceId);if(c!=null&&c.name.equals(deviceName)&&lease.expires>now)return true;}
            for(Channel c:devices.values())if(c.name.equals(deviceName)&&(Boolean.TRUE.equals(c.state.get("debugLeaseActive"))||Boolean.TRUE.equals(c.state.get("deviceWriteRunning"))))return true;
            return false;
        }
    }

    public static boolean handle(long conn, Map<String,Object> message) {
        synchronized(AuthManager.class) { synchronized(Db.class) {
            Channel c=channels.get(conn);
            boolean hello="hello".equals(message.get("action"))&&"device_control".equals(message.get("channel"));
            if(c==null&&!hello)return false;
            try {
                if(hello) {
                    if(c!=null)throw new ApiException(409,"重复控制认证");
                    open(conn,message);
                } else {
                    requireChannel(c);
                    if(!c.epoch.equals(message.get("connectionEpoch")))throw new ApiException(409,"控制连接轮次已变化");
                    switch(str(message.get("action"))) {
                        case "control_state" -> {c.state=boundedObject(message.get("state"),16_384);c.capabilities=boundedObject(message.get("capabilities"),16_384);c.lastState=clock.getAsLong();}
                        case "control_result" -> accept(c,message,false);
                        default -> throw new ApiException(400,"未知控制消息");
                    }
                }
            } catch(ApiException error) {if(c!=null)drop(c,"控制消息被拒绝");closeAsync(conn,"控制消息被拒绝");}
            return true;
        } }
    }

    private static void open(long conn,Map<String,Object> m) {
        if(num(m.get("protocolVersion"))!=1)throw new ApiException(400,"控制协议版本不支持");
        String token=str(m.get("token")), username=AuthManager.usernameOf(token), name=str(m.get("name"));
        if(username==null||McpAccess.delegated()||name.isEmpty()||name.length()>64)throw new ApiException(401,"执行器登录失效");
        List<Map<String,Object>> rows=Db.query("SELECT id,name,username,enabled FROM crawler_device WHERE name = ?",name);
        if(rows.isEmpty()||!username.equals(rows.get(0).get("username"))||num(rows.get(0).get("enabled"))!=1)throw new ApiException(403,"设备未登记或不属于当前执行器");
        Channel c=new Channel();c.conn=conn;c.deviceId=num(rows.get(0).get("id"));c.username=username;c.name=name;c.token=token;c.epoch=random();c.lastState=clock.getAsLong();
        c.capabilities=boundedObject(m.get("capabilities"),16_384);c.state=boundedObject(m.get("state"),16_384);
        // Client must clear a prior epoch's local lease before hello, especially after backend restart.
        if(Boolean.TRUE.equals(c.state.get("debugLeaseActive"))||!str(c.state.get("leaseId")).isEmpty())throw new ApiException(409,"请先清理旧调试租约再重连");
        Channel old=devices.get(c.deviceId);
        if(old!=null){drop(old,"控制连接已被替换");closeAsync(old.conn,"控制连接已被替换");}
        if(channels.size()>=MAX_CONNECTIONS)throw new ApiException(429,"控制连接容量已满");
        channels.put(conn,c);devices.put(c.deviceId,c);
        sendAsync(c,Map.of("action","control_welcome","protocolVersion",1,"deviceId",c.deviceId,"connectionEpoch",c.epoch));
    }

    public static Map<String,Object> connectInfo(String username,String token,String device) {
        synchronized(AuthManager.class) { synchronized(Db.class) {
            requireSession(username,token);
            List<Map<String,Object>> rows=Db.query("SELECT id,username,enabled FROM crawler_device WHERE name = ?",device);
            if(rows.isEmpty()||!username.equals(rows.get(0).get("username"))||num(rows.get(0).get("enabled"))!=1)throw new ApiException(403,"只能连接自己已启用的登记设备");
            return Map.of("deviceId",rows.get(0).get("id"),"controlWsPort",TaskManager.engineFacts().get("wsPort"),"protocolVersion",1,"maxUploadBytes",MAX_RESULT_BYTES);
        } }
    }

    public static Map<String,Object> capabilities(String username,String token,long deviceId) {
        synchronized(AuthManager.class) { synchronized(Db.class) {
            Actor actor=actor(username,token);Map<String,Object> row=device(deviceId);Channel c=devices.get(deviceId);
            if(c!=null)try{requireChannel(c);}catch(ApiException bad){drop(c,"执行器认证失效");closeAsync(c.conn,"执行器认证失效");c=null;}
            Map<String,Object> out=new LinkedHashMap<>();out.put("deviceId",deviceId);out.put("deviceName",row.get("name"));out.put("enabled",num(row.get("enabled"))==1);out.put("controlConnected",c!=null);
            out.put("connectionEpoch",c==null?"":c.epoch);out.put("capabilities",c==null?Map.of():deep(c.capabilities));out.put("state",c==null?Map.of():deep(c.state));
            out.put("taskRunning",Db.cell("SELECT 1 FROM crawler_task WHERE device_name = ? AND status = 'running' LIMIT 1",row.get("name"))!=null);
            Lease lease=leases.get(deviceId);out.put("lease",lease!=null&&lease.expires>clock.getAsLong()?Map.of("owned",sameActor(actor,lease.actor),"leaseId",sameActor(actor,lease.actor)?lease.id:"","expiresAt",lease.expires,"ready",lease.ready):Map.of());
            return out;
        } }
    }

    public static Map<String,Object> command(String username,String token,long deviceId,String op,String argsJson,String leaseId,String key) {
        if(!OPERATIONS.contains(op))throw new ApiException(400,"未开放的设备操作");
        Map<String,Object> args=boundedObject(parse(argsJson==null?"{}":argsJson),op.equals("template_register")?48_000:32_768);
        validateArguments(op,args);
        synchronized(AuthManager.class) { synchronized(Db.class) {
            Actor actor=actor(username,token);Map<String,Object> row=device(deviceId);
            if(key==null||!key.matches("[A-Za-z0-9_.:-]{8,128}"))throw new ApiException(400,"idempotencyKey须为8至128位字母数字及_.:-");
            String receipt=hash(actor.principal+"\n"+deviceId+"\n"+key), fingerprint=hash(Json.write(Map.of("operation",op,"arguments",canonical(args),"leaseId",leaseId==null?"":leaseId)));
            String active=activeKeys.get(receipt);Operation previous=active==null?null:operations.get(active);
            if(previous!=null){if(!fingerprint.equals(previous.fingerprint))throw new ApiException(409,"idempotencyKey已用于不同参数");return previous.keepUntil<=clock.getAsLong()?durableRecord(previous):record(previous);}
            List<Map<String,Object>> old=Db.query("SELECT request_hash,record_json FROM crawler_device_debug_receipt WHERE receipt_key = ?",receipt);
            if(!old.isEmpty()){if(!fingerprint.equals(old.get(0).get("request_hash")))throw new ApiException(409,"idempotencyKey已用于不同参数");return boundedObject(parse(str(old.get(0).get("record_json"))),262_144);}
            Channel c=devices.get(deviceId);if(c==null)throw new ApiException(409,"设备控制通道未连接，请升级或启动执行器");requireChannel(c);
            if(num(row.get("enabled"))!=1)throw new ApiException(403,"设备已停用");
            if(operations.values().stream().filter(o->!terminal(o.status)).count()>=MAX_PENDING)throw new ApiException(429,"设备操作队列已满");
            long now=clock.getAsLong();Lease lease=leases.get(deviceId);
            if(lease!=null&&lease.expires<=now){leases.remove(deviceId);lease=null;}
            if(op.equals("debug_acquire")) {
                if(lease!=null)throw new ApiException(409,"设备已有调试占用");
                if(Boolean.TRUE.equals(c.state.get("taskRunning"))||Boolean.TRUE.equals(c.state.get("debugLeaseActive"))||Boolean.TRUE.equals(c.state.get("deviceWriteRunning"))||Db.cell("SELECT 1 FROM crawler_task WHERE device_name = ? AND status = 'running' LIMIT 1",row.get("name"))!=null)throw new ApiException(409,"当前任务仍在运行；暂停仅停止后续调度");
                lease=new Lease();lease.id=random();lease.epoch=c.epoch;lease.deviceId=deviceId;lease.actor=actor;lease.expires=now+num(args.getOrDefault("ttlSeconds",120))*1000;
                args=new LinkedHashMap<>(Map.of("leaseId",lease.id,"expiresAt",lease.expires));leaseId=lease.id;
            } else if(WRITES.contains(op)) {
                if(lease==null||!lease.ready||!lease.id.equals(leaseId)||!lease.epoch.equals(c.epoch)||!sameActor(actor,lease.actor))throw new ApiException(409,"操作需要当前账号有效调试租约");
                if(!op.equals("debug_release")&&Boolean.TRUE.equals(c.state.get("taskRunning")))throw new ApiException(409,"设备正在执行任务");
                if(op.equals("debug_release"))args=new LinkedHashMap<>(Map.of("leaseId",lease.id));
            }
            Operation operation=new Operation();operation.id=random();operation.operation=op;operation.deviceId=deviceId;operation.actor=actor;operation.epoch=c.epoch;operation.nonce=random();operation.uploadToken=random();operation.created=now;operation.expires=now+(op.equals("debug_acquire")?15_000:WRITES.contains(op)?30_000:45_000);operation.keepUntil=operation.expires+RESULT_KEEP_MS;operation.key=receipt;operation.fingerprint=fingerprint;
            // Durable uncertain receipt BEFORE sending. Restart never repeats an old write key.
            if(num(Db.cell("SELECT COUNT(*) FROM crawler_device_debug_receipt"))>=100_000)throw new ApiException(429,"操作收据容量已满，请管理员归档");
            Map<String,Object> uncertain=record(operation);uncertain.put("status","unknown");uncertain.put("error","服务重启或结果未确认；同一幂等键不会再次执行");
            Db.execute("INSERT INTO crawler_device_debug_receipt (receipt_key,request_hash,username,actor_version,device_id,operation_id,record_json,created_at) VALUES (?,?,?,?,?,?,?,?)",receipt,fingerprint,username,actor.principal,deviceId,operation.id,Json.write(uncertain),now);
            if(op.equals("debug_acquire"))leases.put(deviceId,lease);
            operations.put(operation.id,operation);activeKeys.put(receipt,operation.id);
            Map<String,Object> envelope=new LinkedHashMap<>();envelope.put("action","device_command");envelope.put("deviceId",deviceId);envelope.put("connectionEpoch",c.epoch);envelope.put("requestId",operation.id);envelope.put("nonce",operation.nonce);envelope.put("deadlineAt",operation.expires);envelope.put("operation",op);envelope.put("arguments",args);envelope.put("leaseId",leaseId==null?"":leaseId);envelope.put("uploadToken",operation.uploadToken);
            dispatch(c,operation,envelope);
            return record(operation);
        } }
    }

    public static Map<String,Object> operation(String username,String token,String id) {
        synchronized(AuthManager.class) { synchronized(Db.class) {
            Actor a=actor(username,token);Operation op=operations.get(id);
            if(op==null){List<Map<String,Object>> rows=Db.query("SELECT username,actor_version,device_id,record_json FROM crawler_device_debug_receipt WHERE operation_id = ?",id);if(rows.isEmpty()||(!username.equals(rows.get(0).get("username"))||!a.principal.equals(rows.get(0).get("actor_version"))))throw new ApiException(404,"操作不存在或已过期");device(num(rows.get(0).get("device_id")));return boundedObject(parse(str(rows.get(0).get("record_json"))),262_144);}
            requireOwner(a,op);return op.keepUntil<=clock.getAsLong()?durableRecord(op):record(op);
        } }
    }

    public static Map<String,Object> artifact(String username,String token,String id,String artifactId) {
        synchronized(AuthManager.class) { synchronized(Db.class) {
            Actor a=actor(username,token);Operation op=operations.get(id);if(op==null)throw new ApiException(404,"截图缓存已过期，请重新获取");requireOwner(a,op);
            Map<String,Object> value=op.artifacts.get(artifactId);if(value==null||op.keepUntil<=clock.getAsLong())throw new ApiException(404,"截图不存在或已过期");return new LinkedHashMap<>(value);
        } }
    }

    public static Map<String,Object> upload(String username,String token,String device,String requestId,String epoch,String nonce,String uploadToken,String json) {
        if(json==null||json.getBytes(StandardCharsets.UTF_8).length>MAX_RESULT_BYTES)throw new ApiException(413,"设备结果超过4MiB");
        Map<String,Object> payload=boundedObject(parse(json),MAX_RESULT_BYTES);
        synchronized(AuthManager.class) { synchronized(Db.class) {
            requireSession(username,token);Operation op=operations.get(requestId);if(op==null)throw new ApiException(404,"操作不存在或已过期");Channel c=devices.get(op.deviceId);
            if(c==null||!c.username.equals(username)||!c.name.equals(device)||!c.token.equals(token))throw new ApiException(403,"结果不属于当前执行器连接");requireChannel(c);
            if(!op.uploadToken.equals(uploadToken))throw new ApiException(403,"上传凭据无效");
            Map<String,Object> response=new LinkedHashMap<>(payload);response.put("requestId",requestId);response.put("connectionEpoch",epoch);response.put("nonce",nonce);response.put("deviceId",op.deviceId);
            accept(c,response,true);return Map.of("accepted",true,"operationId",requestId);
        } }
    }

    private static void accept(Channel c,Map<String,Object> message,boolean upload) {
        Operation op=operations.get(str(message.get("requestId")));
        if(op==null||op.deviceId!=c.deviceId||num(message.get("deviceId"))!=c.deviceId||!c.epoch.equals(message.get("connectionEpoch"))||!op.epoch.equals(c.epoch)||!op.nonce.equals(message.get("nonce")))throw new ApiException(403,"操作回执身份不匹配");
        if(terminal(op.status))return; // Exact duplicate final ACK has no effect.
        if(clock.getAsLong()>=op.expires){finish(op,op.sent?"unknown":"expired",null,"设备回执迟到，操作结果未确认");return;}
        if(!valid(op.actor)){finish(op,"unknown",null,"发起账号或凭据已失效");return;}
        if(!(message.get("ok") instanceof Boolean))throw new ApiException(400,"回执缺少ok");
        Map<String,Object> data=boundedObject(message.getOrDefault("data",Map.of()),MAX_RESULT_BYTES);
        if(Boolean.TRUE.equals(message.get("ok"))) {
            data=extractArtifacts(op,data);
            Lease lease=leases.get(op.deviceId);
            if(op.operation.equals("debug_acquire")) {
                if(lease==null||!lease.epoch.equals(op.epoch)||!lease.id.equals(str(data.get("leaseId")))||num(data.get("expiresAt"))!=lease.expires)throw new ApiException(409,"调试占用回执不匹配");
                lease.ready=true;c.state.put("debugLeaseActive",true);
            } else if(op.operation.equals("debug_release")){leases.remove(op.deviceId);c.state.put("debugLeaseActive",false);}
            finish(op,"succeeded",data,"");
        } else {
            if(op.operation.equals("debug_acquire"))leases.remove(op.deviceId);
            finish(op,"failed",null,safeError(message.get("error")));
        }
    }

    private static Map<String,Object> extractArtifacts(Operation op,Map<String,Object> input) {
        Map<String,Object> data=new LinkedHashMap<>(input);Object raw=data.remove("artifacts");
        if(raw!=null) {
            if(!(raw instanceof List<?> list)||list.size()>2)throw new ApiException(413,"截图数量超过上限");
            long total=operations.values().stream().mapToLong(o->o.artifacts.values().stream().mapToLong(a->str(a.get("data")).length()).sum()).sum();
            for(Object item:list){Map<String,Object> image=boundedObject(item,MAX_RESULT_BYTES);String id=str(image.get("artifactId")),mime=str(image.get("mimeType")),encoded=str(image.get("data"));
                if(!id.matches("[A-Za-z0-9_-]{1,64}")||!Set.of("image/png","image/jpeg").contains(mime)||encoded.length()>2_796_204)throw new ApiException(400,"无效截图");
                byte[] bytes;try{bytes=Base64.getDecoder().decode(encoded);}catch(IllegalArgumentException error){throw new ApiException(400,"截图编码错误");}
                if(bytes.length>MAX_ARTIFACT_BYTES||bytes.length<12||num(image.get("width"))<1||num(image.get("height"))<1||num(image.get("width"))>8192||num(image.get("height"))>8192)throw new ApiException(413,"截图大小或尺寸不符合限制");
                boolean magic=mime.equals("image/png")?bytes[0]==(byte)137&&bytes[1]==80&&bytes[2]==78&&bytes[3]==71:bytes[0]==(byte)255&&bytes[1]==(byte)216;
                if(!magic)throw new ApiException(400,"截图格式不匹配");
                total+=encoded.length();if(total>24*1024*1024)throw new ApiException(429,"截图缓存容量已满");
                op.artifacts.put(id,Map.of("mimeType",mime,"data",encoded,"width",image.get("width"),"height",image.get("height")));
            }
        }
        if(Json.write(data).getBytes(StandardCharsets.UTF_8).length>262_144)throw new ApiException(413,"设备元数据超过256KiB");
        return data;
    }

    private static void requireOwner(Actor actor,Operation op) {if(!sameActor(actor,op.actor))throw new ApiException(403,"只能读取自己发起的设备操作");device(op.deviceId);if(op.keepUntil<=clock.getAsLong())op.artifacts.clear();}
    private static Actor actor(String username,String token) {
        requireSession(username,token);AuthManager.User u=AuthManager.findUser(username);if(u==null||!AuthManager.ADMIN_GROUP.equals(u.group))throw new ApiException(403,"设备页面和控制仅管理员可用");
        Actor a=new Actor();a.username=username;a.credentialId=McpAccess.debugCredentialIdentity();a.sessionToken=a.credentialId.isEmpty()?token:"";a.principal=hash(username+"\n"+u.salt+"\n"+u.hash+"\n"+u.createdAt);return a;
    }
    private static boolean valid(Actor a) {AuthManager.User u=AuthManager.findUser(a.username);return u!=null&&AuthManager.ADMIN_GROUP.equals(u.group)&&a.principal.equals(hash(a.username+"\n"+u.salt+"\n"+u.hash+"\n"+u.createdAt))&&(a.credentialId.isEmpty()?a.username.equals(AuthManager.usernameOf(a.sessionToken)):McpAccess.debugCredentialValid(a.username,a.credentialId));}
    private static boolean sameActor(Actor a,Actor b){return a.principal.equals(b.principal)&&a.username.equals(b.username);}
    private static void requireSession(String username,String token){if(username==null||!username.equals(AuthManager.usernameOf(token)))throw new ApiException(401,"登录已失效");}
    private static Map<String,Object> device(long id){List<Map<String,Object>> rows=Db.query("SELECT id,name,username,enabled FROM crawler_device WHERE id = ?",id);if(rows.isEmpty())throw new ApiException(404,"设备不存在");if(num(rows.get(0).get("enabled"))!=1)throw new ApiException(403,"设备已停用");return rows.get(0);}
    private static void requireChannel(Channel c){if(!c.username.equals(AuthManager.usernameOf(c.token)))throw new ApiException(401,"执行器会话失效");Map<String,Object> d=device(c.deviceId);if(!c.username.equals(d.get("username"))||!c.name.equals(d.get("name"))||clock.getAsLong()-c.lastState>STATE_SILENCE_MS)throw new ApiException(409,"设备状态已过期或归属已变化");}
    private static void dispatch(Channel c,Operation op,Map<String,Object> message){submit(()->{synchronized(AuthManager.class){synchronized(Db.class){if(terminal(op.status)||devices.get(c.deviceId)!=c||clock.getAsLong()>=op.expires)return;try{requireChannel(c);if(!valid(op.actor))throw new ApiException(401,"发起凭据失效");if(WRITES.contains(op.operation)){Lease lease=leases.get(op.deviceId);if(lease==null||lease.expires<=clock.getAsLong()||!lease.epoch.equals(op.epoch))throw new ApiException(409,"调试租约已变化");}}catch(ApiException bad){finish(op,"failed",null,"执行前授权已失效");return;}op.sent=true;op.status="running";}}boolean sent=transport!=null&&transport.send(c.conn,Json.write(message));if(!sent)synchronized(AuthManager.class){finish(op,"unknown",null,"控制连接发送未确认");}});}
    private static void sendAsync(Channel c,Map<String,Object> message){submit(()->{WsServer ws=transport;if(ws!=null)ws.send(c.conn,Json.write(message));});}
    private static void closeAsync(long conn,String reason){submit(()->{WsServer ws=transport;if(ws!=null)ws.close(conn,reason);});}
    private static void submit(Runnable action){ExecutorService e=output;if(e!=null&&!e.isShutdown())try{e.execute(action);}catch(RejectedExecutionException ignored){}}
    private static void drop(Channel c,String reason){channels.remove(c.conn);devices.remove(c.deviceId,c);Lease lease=leases.get(c.deviceId);if(lease!=null&&lease.epoch.equals(c.epoch))leases.remove(c.deviceId);for(Operation op:operations.values())if(op.deviceId==c.deviceId&&op.epoch.equals(c.epoch)&&!terminal(op.status))finish(op,op.sent?"unknown":"failed",null,reason);}
    private static void finish(Operation op,String status,Map<String,Object> result,String error){if(terminal(op.status))return;op.status=status;op.result=result;op.error=error;op.keepUntil=clock.getAsLong()+RESULT_KEEP_MS;try{Db.execute("UPDATE crawler_device_debug_receipt SET record_json = ? WHERE receipt_key = ? AND request_hash = ?",Json.write(durableRecord(op)),op.key,op.fingerprint);}catch(RuntimeException failure){/* Initial durable unknown receipt remains safe; never repeat a command. */}}
    private static void sweepSafely(){try{sweep();}catch(RuntimeException ignored){/* Fail closed: no command can dispatch without fresh authorization. */}}
    static void sweep(){synchronized(AuthManager.class){synchronized(Db.class){long now=clock.getAsLong();for(Channel c:new ArrayList<>(channels.values())){try{requireChannel(c);}catch(ApiException bad){drop(c,"执行器认证或状态已失效");closeAsync(c.conn,"控制认证失效");continue;}sendAsync(c,Map.of("action","control_ping","connectionEpoch",c.epoch));}for(Lease lease:new ArrayList<>(leases.values()))if(lease.expires<=now||!valid(lease.actor)){leases.remove(lease.deviceId);Channel c=devices.get(lease.deviceId);if(c!=null)sendAsync(c,Map.of("action","control_revoke","connectionEpoch",c.epoch,"leaseId",lease.id));}for(Operation op:operations.values())if(!terminal(op.status)&&(now>=op.expires||!valid(op.actor)))finish(op,op.sent?"unknown":"expired",null,"操作超时或发起凭据失效；不会自动重试");Iterator<Operation> it=operations.values().iterator();while(it.hasNext()){Operation op=it.next();if(terminal(op.status)&&now>=op.keepUntil){activeKeys.remove(op.key);it.remove();}}}}}

    private static Map<String,Object> record(Operation o){Map<String,Object> r=new LinkedHashMap<>();r.put("operationId",o.id);r.put("deviceId",o.deviceId);r.put("operation",o.operation);r.put("status",o.status);r.put("createdAt",o.created);r.put("expiresAt",o.expires);if(terminal(o.status)){r.put("ok",o.status.equals("succeeded"));if(o.result!=null)r.put("result",deep(o.result));if(!o.error.isEmpty())r.put("error",o.error);}return r;}
    private static Map<String,Object> durableRecord(Operation o) {
        Map<String,Object> result=record(o); result.remove("result");
        if(result.containsKey("error"))result.put("error",o.status.equals("failed")?"设备操作失败，请重新获取现场":"操作结果未确认，不会重放");
        if(o.result!=null&&o.operation.equals("debug_acquire"))result.put("result",Map.of("leaseId",str(o.result.get("leaseId")),"expiresAt",num(o.result.get("expiresAt"))));
        result.put("resultExpired",true); return result;
    }
    private static Object deep(Object value){if(value instanceof Map<?,?> map){Map<String,Object> out=new LinkedHashMap<>();map.forEach((k,v)->out.put(String.valueOf(k),deep(v)));return out;}if(value instanceof List<?> list){List<Object> out=new ArrayList<>();for(Object v:list)out.add(deep(v));return out;}return value;}
    private static boolean terminal(String status){return Set.of("succeeded","failed","expired","unknown").contains(status);}
    @SuppressWarnings("unchecked") private static Map<String,Object> boundedObject(Object value,int limit){if(!(value instanceof Map<?,?> map))throw new ApiException(400,"参数必须为JSON对象");if(Json.write(value).getBytes(StandardCharsets.UTF_8).length>limit)throw new ApiException(413,"对象超过大小限制");return new LinkedHashMap<>((Map<String,Object>)map);}
    private static Object canonical(Object value){if(value instanceof Map<?,?> m){TreeMap<String,Object> out=new TreeMap<>();m.forEach((k,v)->out.put(String.valueOf(k),canonical(v)));return out;}if(value instanceof List<?> l)return l.stream().map(DeviceControlBroker::canonical).toList();return value;}
    private static Object parse(String json){try{return McpJson.read(json);}catch(RuntimeException invalid){throw new ApiException(400,"无效或过深的JSON对象");}}
    private static String safeError(Object value){String text=str(value);return text.length()>300?text.substring(0,300):text;}
    private static long num(Object value){return value instanceof Number n?n.longValue():0;}
    private static String str(Object value){return value==null?"":String.valueOf(value);}
    private static String random(){byte[] b=new byte[16];RANDOM.nextBytes(b);return HexFormat.of().formatHex(b);}
    private static String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception impossible){throw new IllegalStateException(impossible);}}

    private static void validateArguments(String op,Map<String,Object> a) {
        Set<String> allowed=switch(op){
            case "snapshot" -> Set.of("includeScreenshot","includeUiTree","maxEdge","maxNodes","maxDepth");
            case "screenshot" -> Set.of("maxEdge","crop");
            case "ui_tree" -> Set.of("maxNodes","maxDepth");
            case "ui_query" -> Set.of("selector","timeoutMs","maxNodes","maxDepth");
            case "ui_action" -> Set.of("action","selector","nodeId","snapshotId","x","y","x1","y1","x2","y2","duration","text","targetPackage");
            case "app_open" -> Set.of("packageName","url","timeoutMs");
            case "app_stop","app_restart" -> Set.of("packageName","timeoutMs");
            case "app_state","hook_status" -> Set.of("packageName");
            case "ocr" -> Set.of("snapshotId","region");
            case "find_image" -> Set.of("snapshotId","templateId","threshold","region");
            case "template_register" -> Set.of("templateId","mimeType","data");
            case "debug_acquire" -> Set.of("ttlSeconds");
            case "debug_release" -> Set.of();
            default -> Set.of();};
        for(String k:a.keySet())if(!allowed.contains(k))throw new ApiException(400,"不支持的操作参数："+k);
        for(String key:List.of("includeScreenshot","includeUiTree"))if(a.containsKey(key)&&!(a.get(key) instanceof Boolean))throw new ApiException(400,key+"须为布尔值");
        for(String key:List.of("nodeId","snapshotId","templateId"))if(a.containsKey(key)&&(!(a.get(key) instanceof String)||!str(a.get(key)).matches("[A-Za-z0-9_.:-]{1,128}")))throw new ApiException(400,key+"格式错误");
        if(a.containsKey("selector")){
            Map<String,Object> selector=boundedObject(a.get("selector"),8192);
            Set<String> strings=Set.of("text","text_contains","id","desc","desc_contains","class_name","packageName","textContains","descContains","className","resourceId","description","descriptionContains");
            Set<String> booleans=Set.of("editable","enabled","selected","clickable","visible");
            if(selector.isEmpty())throw new ApiException(400,"选择器不能为空");
            for(Map.Entry<String,Object> field:selector.entrySet())if(strings.contains(field.getKey())){if(!(field.getValue() instanceof String)||str(field.getValue()).length()>2000)throw new ApiException(400,"选择器文本格式错误");}else if(booleans.contains(field.getKey())){if(!(field.getValue() instanceof Boolean))throw new ApiException(400,"选择器布尔值格式错误");}else throw new ApiException(400,"未开放的选择器字段");
        }
        if(op.equals("ui_query")&&!a.containsKey("selector"))throw new ApiException(400,"缺少selector");
        for(String key:List.of("crop","region"))if(a.containsKey(key)){Map<String,Object> rectangle=boundedObject(a.get(key),256);if(!rectangle.keySet().equals(Set.of("left","top","right","bottom")))throw new ApiException(400,key+"矩形格式错误");for(String field:rectangle.keySet())range(rectangle,field,0,32768);if(num(rectangle.get("left"))>=num(rectangle.get("right"))||num(rectangle.get("top"))>=num(rectangle.get("bottom")))throw new ApiException(400,key+"矩形为空");}
        range(a,"ttlSeconds",15,300);range(a,"maxEdge",320,2000);range(a,"maxNodes",1,400);range(a,"maxDepth",1,25);range(a,"timeoutMs",0,10_000);range(a,"duration",1,5000);
        for(String k:List.of("x","y","x1","x2","y1","y2"))range(a,k,0,32768);
        if(a.containsKey("packageName")&&!str(a.get("packageName")).matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))throw new ApiException(400,"无效包名");
        if(Set.of("app_open","app_stop","app_restart").contains(op)&&!a.containsKey("packageName"))throw new ApiException(400,"缺少packageName");
        if(a.containsKey("targetPackage")&&(!(a.get("targetPackage") instanceof String)||!str(a.get("targetPackage")).matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")))throw new ApiException(400,"无效目标包名");
        if(a.containsKey("url")){if(!(a.get("url") instanceof String))throw new ApiException(400,"应用链接须为字符串");validateUrl((String)a.get("url"));}
        if(op.equals("ui_action")&&!Set.of("tap","click","long_press","swipe","set_text","back","home","scroll_up","scroll_down").contains(str(a.get("action"))))throw new ApiException(400,"未开放的UI操作");
        if(a.containsKey("text")&&(!(a.get("text") instanceof String)||str(a.get("text")).length()>4000))throw new ApiException(400,"输入文本超过限制");
        if(op.equals("template_register")){if(!Set.of("image/png","image/jpeg").contains(str(a.get("mimeType")))||!(a.get("data") instanceof String)||str(a.get("data")).length()>43_692)throw new ApiException(400,"模板须为32KiB以内PNG/JPEG");try{if(Base64.getDecoder().decode(str(a.get("data"))).length>32_768)throw new ApiException(413,"模板过大");}catch(IllegalArgumentException bad){throw new ApiException(400,"模板编码无效");}}
        if(a.containsKey("threshold")&&(!(a.get("threshold") instanceof Number)||((Number)a.get("threshold")).doubleValue()<0||((Number)a.get("threshold")).doubleValue()>1))throw new ApiException(400,"threshold须在0到1之间");
    }
    private static void validateUrl(String value) {
        if(value.isEmpty()||value.length()>8192)throw new ApiException(400,"应用链接长度无效");
        for(int i=0;i<value.length();i++){
            if(Character.isISOControl(value.charAt(i)))throw new ApiException(400,"应用链接不能包含控制字符");
            if(value.charAt(i)=='%'&&i+2<value.length()) {int high=Character.digit(value.charAt(i+1),16),low=Character.digit(value.charAt(i+2),16),decoded=high*16+low;if(high>=0&&low>=0&&(decoded<=31||decoded==127))throw new ApiException(400,"应用链接不能包含编码的控制字符");}
        }
        try{
            java.net.URI parsed=new java.net.URI(value);String scheme=parsed.getScheme();
            if(scheme==null||!scheme.matches("[A-Za-z][A-Za-z0-9+.-]{0,63}"))throw new ApiException(400,"应用链接缺少有效协议");
            scheme=scheme.toLowerCase(Locale.ROOT);
            if(Set.of("file","content","intent","javascript","data","blob","about","jar","android.resource","android-app","package","mailto","tel","sms","smsto","mms","mmsto").contains(scheme))throw new ApiException(400,"未开放的应用链接协议");
            String authority=parsed.getAuthority();if(parsed.getRawUserInfo()!=null||(authority!=null&&authority.indexOf('@')>=0))throw new ApiException(400,"应用链接不能包含登录凭据");
            if((scheme.equals("http")||scheme.equals("https"))&&(parsed.getHost()==null||parsed.getHost().isEmpty()))throw new ApiException(400,"网页链接缺少有效主机名");
            if(parsed.getRawSchemeSpecificPart()==null||parsed.getRawSchemeSpecificPart().isEmpty())throw new ApiException(400,"应用链接缺少目标地址");
        }catch(java.net.URISyntaxException invalid){throw new ApiException(400,"应用链接格式无效");}
    }
    private static void range(Map<String,Object> args,String key,long min,long max){if(!args.containsKey(key))return;Object value=args.get(key);if(!(value instanceof Number))throw new ApiException(400,key+"必须为整数");try{java.math.BigDecimal n=new java.math.BigDecimal(value.toString());if(n.stripTrailingZeros().scale()>0||n.compareTo(java.math.BigDecimal.valueOf(min))<0||n.compareTo(java.math.BigDecimal.valueOf(max))>0)throw new ApiException(400,key+"超出整数范围");}catch(NumberFormatException bad){throw new ApiException(400,key+"必须为有限整数");}}
}
