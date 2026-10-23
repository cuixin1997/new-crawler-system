package api;

import framework.ApiException;
import framework.McpJson;
import java.io.*;
import java.math.BigDecimal;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Semaphore;

/** Read-only management statistics. This client never fetches or acknowledges messages. */
final class RabbitManagement {
    static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    static final int MAX_QUEUES = 10000;
    private static final Semaphore REQUESTS = new Semaphore(2);
    private RabbitManagement() { }

    static Map<String,Object> queues(Map<String,Object> config) {
        String host = CollectorSettings.str(config,"host","");
        String username = CollectorSettings.str(config,"username","");
        if (host.isBlank() || username.isBlank()) throw new ApiException("请先保存RabbitMQ主机和账号");
        int port = CollectorSettings.number(config,"managementPort",15672,1,65535);
        int timeout = CollectorSettings.number(config,"timeoutSeconds",10,2,30) * 1000;
        boolean tls = CollectorSettings.bool(config,"managementTls");
        String vhost = CollectorSettings.str(config,"virtualHost","/");
        URI endpoint;
        try {
            // A host is deliberately not a user-supplied URL. Credentials may only reach this host.
            URI base = new URI(tls ? "https" : "http",null,host,port,"",null,null);
            if (base.getHost() == null || base.getRawUserInfo() != null || base.getPort() != port)
                throw new URISyntaxException("","host");
            endpoint = URI.create(base.toASCIIString() + "/api/queues/"
                    + URLEncoder.encode(vhost,StandardCharsets.UTF_8).replace("+","%20")
                    + "?disable_stats=false&enable_queue_totals=true");
        } catch (Exception e) { throw new ApiException("RabbitMQ主机格式无效，请填写主机名或IP"); }
        if (!REQUESTS.tryAcquire()) throw new ApiException(429,"队列查询繁忙，请稍后刷新");
        HttpURLConnection connection = null;
        try {
            long deadline = System.nanoTime() + timeout * 1_000_000L;
            connection = (HttpURLConnection)endpoint.toURL().openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(timeout);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept","application/json");
            connection.setRequestProperty("Accept-Encoding","identity");
            String credential = username + ":" + CollectorSettings.str(config,"password","");
            connection.setRequestProperty("Authorization","Basic " + Base64.getEncoder()
                    .encodeToString(credential.getBytes(StandardCharsets.UTF_8)));
            int status = connection.getResponseCode();
            if (status == 401 || status == 403) throw new ApiException(502,"RabbitMQ管理接口认证失败，请检查账号和管理权限");
            if (status >= 300 && status < 400) throw new ApiException(502,"RabbitMQ管理接口返回重定向，已拒绝转发认证信息");
            if (status != 200) throw new ApiException(502,"RabbitMQ管理接口请求失败（HTTP " + status + "）");
            long length = connection.getContentLengthLong();
            if (length > MAX_RESPONSE_BYTES) throw new ApiException(502,"RabbitMQ队列统计响应过大");
            byte[] body;
            try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                while (true) {
                    long remaining = (deadline - System.nanoTime()) / 1_000_000L;
                    if (remaining <= 0) throw new SocketTimeoutException();
                    connection.setReadTimeout((int)Math.max(1,remaining));
                    int n = input.read(buffer);
                    if (n < 0) break;
                    if (output.size() > MAX_RESPONSE_BYTES - n) throw new ApiException(502,"RabbitMQ队列统计响应过大");
                    output.write(buffer,0,n);
                }
                body = output.toByteArray();
            }
            // Reuse the existing strict JSON utility for UTF-8, nesting and node-count limits.
            Object parsed;
            try { parsed = McpJson.read(body); }
            catch (IllegalArgumentException e) { throw invalid(); }
            return statistics(parsed,vhost);
        } catch (ApiException e) { throw e; }
        catch (SocketTimeoutException e) { throw new ApiException(504,"RabbitMQ管理接口查询超时"); }
        catch (IllegalArgumentException e) { throw new ApiException(502,"RabbitMQ队列统计响应格式无效"); }
        catch (Exception e) { throw new ApiException(502,"无法读取RabbitMQ队列统计，请检查管理端口、TLS和网络"); }
        finally { if (connection != null) connection.disconnect(); REQUESTS.release(); }
    }

    static Map<String,Object> statistics(Object parsed,String vhost) {
        if (!(parsed instanceof List<?> rows) || rows.size() > MAX_QUEUES) throw invalid();
        List<Map<String,Object>> items = new ArrayList<>();
        Map<String,Long> totals = new LinkedHashMap<>();
        for (String key : List.of("messages","ready","unacknowledged","consumers","bytes")) totals.put(key,0L);
        Set<String> names = new HashSet<>();
        try {
            for (Object value : rows) {
                if (!(value instanceof Map<?,?> row)) throw invalid();
                String name = text(row,"name",255,true), actualVhost = text(row,"vhost",255,true);
                if (!vhost.equals(actualVhost) || !names.add(name)) throw invalid();
                long ready = count(row,"messages_ready"), unacked = count(row,"messages_unacknowledged");
                long messages = count(row,"messages");
                if (Math.addExact(ready,unacked) != messages) throw invalid();
                Map<String,Object> item = new LinkedHashMap<>();
                item.put("name",name); item.put("vhost",actualVhost);
                item.put("type",text(row,"type",64,false)); item.put("state",text(row,"state",64,false));
                item.put("messages",messages); item.put("ready",ready); item.put("unacknowledged",unacked);
                item.put("consumers",count(row,"consumers")); item.put("bytes",count(row,"message_bytes"));
                item.put("dataType",dataType(name));
                items.add(item);
                for (String key : totals.keySet()) totals.put(key,Math.addExact(totals.get(key),(Long)item.get(key)));
            }
        } catch (ArithmeticException e) { throw invalid(); }
        items.sort(Comparator.comparing(m -> String.valueOf(m.get("name"))));
        return Map.of("items",items,"totals",totals,"checkedAt",System.currentTimeMillis()/1000);
    }

    private static long count(Map<?,?> row,String key) {
        Object value = row.get(key);
        if (!(value instanceof Number)) throw invalid();
        try {
            long result = new BigDecimal(value.toString()).longValueExact();
            if (result < 0) throw invalid();
            return result;
        } catch (NumberFormatException | ArithmeticException e) { throw invalid(); }
    }
    private static String text(Map<?,?> row,String key,int max,boolean required) {
        Object value = row.get(key);
        if (!required && value == null) return "";
        if (!(value instanceof String s) || s.length() > max || (required && s.isEmpty())
                || s.chars().anyMatch(x -> x < 32 || x == 127)) throw invalid();
        return s;
    }
    private static String dataType(String name) {
        if (name.endsWith("_search_notes")) return "搜索列表";
        if (name.endsWith("_note_imagefeed") || name.endsWith("_note_detailfeed")) return "笔记详情";
        if (name.contains("_note_comment_")) return "评论列表";
        if (name.endsWith("_user_info")) return "用户资料";
        if (name.endsWith("_note_user_posted")) return "用户作品";
        return "通用数据";
    }
    private static ApiException invalid() { return new ApiException(502,"RabbitMQ队列统计响应格式无效或计数不可用"); }
}
