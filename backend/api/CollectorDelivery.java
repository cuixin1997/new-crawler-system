package api;

import framework.ApiException;
import framework.Json;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class CollectorDelivery {
    private static final ThreadPoolExecutor NOTICES=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(64),r->{Thread t=new Thread(r,"collector-notices");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    private static final LinkedHashMap<String,Long> LAST=new LinkedHashMap<>();
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private static final ScheduledExecutorService TIMEOUTS=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"ding-deadlines");t.setDaemon(true);return t;});
    private CollectorDelivery() {}
    /** Frozen by CollectionStore before reserving a message. Contains no broker credentials. */
    static Map<String,Object> route(String sourceUrl) {
        return route(sourceUrl, "");
    }
    static Map<String,Object> route(String sourceUrl, String targetApp) {
        Map<String,Object> c=CollectorSettings.object(CollectorSettings.snapshot().get("rabbit"));
        if(!CollectorSettings.bool(c,"enabled"))throw new ApiException("RabbitMQ未配置或未启用，数据未标记为已上传");
        String endpoint=QueueNames.endpoint(sourceUrl);
        boolean auto="url".equals(c.get("queueMode"));
        String exchange=auto ? QueueNames.exchange(targetApp) : CollectorSettings.str(c,"exchange","");
        String key=auto ? QueueNames.fromEndpoint(endpoint,CollectorSettings.str(c,"queuePrefix","")) : CollectorSettings.str(c,"routingKey","");
        if(key.isBlank())throw new ApiException("RabbitMQ固定投递模式需要routingKey");
        Map<String,Object> route=new LinkedHashMap<>();
        route.put("mode",auto ? "url" : "fixed");route.put("queueName",auto || exchange.isEmpty()?key:"");
        route.put("exchange",exchange);route.put("routingKey",key);route.put("endpoint",endpoint);
        if(auto){route.put("topologyVersion",2);route.put("exchangeType","direct");}
        return route;
    }
    static Map<String,Object> publish(Map<String,Object> envelope) {
        Map<String,Object> c=CollectorSettings.object(CollectorSettings.snapshot().get("rabbit"));
        if(!CollectorSettings.bool(c,"enabled"))throw new ApiException("RabbitMQ未配置或未启用，数据未标记为已上传");
        String id=String.valueOf(envelope.get("messageId"));
        if(id.equals("null") || id.isEmpty() || id.getBytes(StandardCharsets.UTF_8).length>255)throw new ApiException("消息ID无效");
        if (!(envelope.get("deliveryRoute") instanceof Map<?,?>)) throw new ApiException(409,"投递记录缺少固定路由，请使用新recordKey重新提交");
        Map<String,Object> route=CollectorSettings.object(envelope.get("deliveryRoute"));
        String mode=CollectorSettings.str(route,"mode","");
        if (!Set.of("fixed","url").contains(mode)) throw new ApiException("投递路由模式无效");
        c.put("exchange",CollectorSettings.str(route,"exchange",""));
        c.put("routingKey",CollectorSettings.str(route,"routingKey",""));
        if (CollectorSettings.str(c,"routingKey","").isBlank()) throw new ApiException("RabbitMQ投递记录缺少routingKey");
        String queue=CollectorSettings.str(route,"queueName","");
        String exchange=CollectorSettings.str(route,"exchange","");
        if (mode.equals("url")) {
            if (!queue.matches("[A-Za-z0-9_]{1,255}") || !queue.equals(c.get("routingKey"))) throw new ApiException("自动队列路由无效");
            if (!exchange.isEmpty()) {
                if (!(route.get("topologyVersion") instanceof Number version) || version.intValue()!=2
                        || !"direct".equals(route.get("exchangeType")) || !exchange.matches("[A-Za-z0-9_]{1,255}")) throw new ApiException("APP交换机路由无效");
                c.put("declareExchange",exchange);
            } else if (route.containsKey("topologyVersion") || route.containsKey("exchangeType")) {
                throw new ApiException("APP交换机路由快照缺少交换机名称");
            }
            // A previous version froze URL queues on the default exchange. Replay that route as-is.
            c.put("declareQueue",queue);
        }
        try {RabbitPublisher.publish(c,id,Json.write(envelope).getBytes(StandardCharsets.UTF_8));}
        catch(Exception e){notifyEvent("upload_failure",Map.of("taskId",envelope.getOrDefault("taskId",0),"targetApp",envelope.getOrDefault("targetApp","")));throw new ApiException(503,"RabbitMQ投递未获确认，请用相同recordKey重试；"+safeRabbitError(e));}
        return Map.of("confirmed",true,"messageId",id,"queueName",queue,"exchangeName",exchange);
    }
    static String safeRabbitError(Exception e) {
        String s=e.getMessage();
        if(s!=null && (s.startsWith("RabbitMQ")||s.startsWith("AMQP")||s.startsWith("消息超过")))return s;
        if(e instanceof java.net.SocketTimeoutException)return "等待超时";
        if(e instanceof javax.net.ssl.SSLException)return "TLS连接失败";
        return "连接或协议失败";
    }
    static void checkRabbit() {
        Map<String,Object> c=CollectorSettings.object(CollectorSettings.snapshot().get("rabbit"));
        if(!CollectorSettings.bool(c,"enabled"))throw new ApiException("RabbitMQ未启用");
        try {RabbitPublisher.check(c);}catch(Exception e){throw new ApiException(503,safeRabbitError(e));}
    }
    static Map<String,Object> notifyEvent(String event,Map<String,Object> context) {
        Map<String,Object> c;
        try {c=CollectorSettings.object(CollectorSettings.snapshot().get("ding"));}catch(Exception e){return Map.of("queued",false,"reason","invalid_config");}
        if(!CollectorSettings.bool(c,"enabled") || !((List<?>)c.get("events")).contains(event))return Map.of("queued",false,"reason","disabled");
        // Only whitelist operational metadata; no captured content, token, URL or script error text.
        Map<String,Object> clean=new LinkedHashMap<>();
        for(String k:List.of("taskId","targetApp","account","used","limit","reason"))if(context.containsKey(k))clean.put(k,String.valueOf(context.get(k)).replaceAll("[\\p{Cntrl}]"," ").substring(0,Math.min(128,String.valueOf(context.get(k)).replaceAll("[\\p{Cntrl}]"," ").length())));
        String key=event+":"+clean.getOrDefault("targetApp","")+":"+clean.getOrDefault("account","");long now=System.currentTimeMillis();
        synchronized(LAST){if(now-LAST.getOrDefault(key,0L)<((Number)c.get("minimumIntervalSeconds")).longValue()*1000)return Map.of("queued",false,"reason","throttled");LAST.put(key,now);while(LAST.size()>2048)LAST.remove(LAST.keySet().iterator().next());}
        try {NOTICES.execute(()->{try{sendDing(c,"采集系统通知 · "+event+"\n"+Json.write(clean));}catch(Exception e){System.err.println("[Collector] 钉钉通知发送失败");}});return Map.of("queued",true);}catch(RejectedExecutionException ignored){return Map.of("queued",false,"reason","busy");}
    }
    static void testDing() {
        Map<String,Object> c=CollectorSettings.object(CollectorSettings.snapshot().get("ding"));
        if(!CollectorSettings.bool(c,"enabled"))throw new ApiException("钉钉通知未启用");
        try{sendDing(c,"采集系统测试通知：钉钉机器人配置有效。");}catch(Exception e){throw new ApiException(503,"钉钉测试通知未成功，请核对Webhook、加签、关键词或网络");}
    }
    private static void sendDing(Map<String,Object> c,String text)throws Exception {
        String url=CollectorSettings.str(c,"webhook",""),secret=CollectorSettings.str(c,"secret","");
        if(!secret.isEmpty()){
            String timestamp=String.valueOf(System.currentTimeMillis());Mac h=Mac.getInstance("HmacSHA256");h.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            String sign=Base64.getEncoder().encodeToString(h.doFinal((timestamp+"\n"+secret).getBytes(StandardCharsets.UTF_8)));
            url+="&timestamp="+timestamp+"&sign="+URLEncoder.encode(sign,StandardCharsets.UTF_8);
        }
        String body=Json.write(Map.of("msgtype","text","text",Map.of("content",text)));
        HttpRequest request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8)).header("Content-Type","application/json; charset=utf-8").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<java.io.InputStream> reply=HTTP.send(request,HttpResponse.BodyHandlers.ofInputStream());
        ScheduledFuture<?> close=TIMEOUTS.schedule(()->{try{reply.body().close();}catch(java.io.IOException ignored){}},8,TimeUnit.SECONDS);
        try(var stream=reply.body()){
            byte[] bytes=stream.readNBytes(16385);if(reply.statusCode()!=200 || bytes.length>16384)throw new java.io.IOException();
            Map<String,Object> result=CollectorSettings.object(Json.read(new String(bytes,StandardCharsets.UTF_8)));
            if(!(result.get("errcode") instanceof Number n) || n.intValue()!=0)throw new java.io.IOException();
        } finally {close.cancel(false);}
    }
}
