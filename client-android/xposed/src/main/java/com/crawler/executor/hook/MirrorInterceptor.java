package com.crawler.executor.hook;

import android.util.Log;
import android.os.Process;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * OkHttp mirror backed by the target App's own Interceptor interface.
 * This class deliberately has no static okhttp3/okio references: Vector loads module
 * classes with a different ClassLoader from the target App's OkHttp classes.
 */
public final class MirrorInterceptor implements InvocationHandler {
    private static final int BODY_MAX = 64 * 1024;
    private static final int XHS_JSON_BODY_MAX = 2 * 1024 * 1024;
    // The body is a JSON string in the envelope: a 20 MiB JSON document can
    // approach 40 MiB after escaping. Keep metadata headroom and bounded queues.
    private static final int ENVELOPE_MAX = HookTransport.MAX_PAYLOAD_BYTES;
    private static final long PENDING_BYTES_MAX = 96L * 1024 * 1024;
    private static final AtomicLong PENDING_BYTES = new AtomicLong();
    private static final AtomicLong DROPPED = new AtomicLong();
    private static final AtomicBoolean ERROR_LOGGED = new AtomicBoolean(false);
    private static final ThreadPoolExecutor SENDER = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(4), task -> {
                Thread worker = new Thread(task, "CxHook-send");
                worker.setDaemon(true);
                return worker;
            }, new ThreadPoolExecutor.AbortPolicy());

    private final ClassLoader hostLoader;
    private final HostIdentity host;
    private final HookRules rules;
    private final Method chainRequest;
    private final Method chainProceed;

    private MirrorInterceptor(ClassLoader hostLoader, HostIdentity host, HookRules rules) throws ReflectiveOperationException {
        this.hostLoader = hostLoader;
        this.host = host;
        this.rules = rules;
        Class<?> chain = Class.forName("okhttp3.Interceptor$Chain", false, hostLoader);
        Class<?> request = Class.forName("okhttp3.Request", false, hostLoader);
        chainRequest = chain.getMethod("request");
        chainProceed = chain.getMethod("proceed", request);
    }

    static Object create(ClassLoader hostLoader, HostIdentity host) throws ReflectiveOperationException {
        return create(hostLoader, host, new HookRules());
    }

    static Object create(ClassLoader hostLoader, HostIdentity host, HookRules rules) throws ReflectiveOperationException {
        Class<?> interceptor = Class.forName("okhttp3.Interceptor", false, hostLoader);
        return Proxy.newProxyInstance(hostLoader, new Class<?>[]{interceptor},
                new MirrorInterceptor(hostLoader, host, rules));
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            switch (method.getName()) {
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                case "toString": return "CxHookMirrorInterceptor";
                default: throw new UnsupportedOperationException(method.getName());
            }
        }
        if (!method.getName().equals("intercept") || args == null || args.length != 1) {
            throw new UnsupportedOperationException(method.getName());
        }
        Object chain = args[0];
        Object request;
        try {
            request = chainRequest.invoke(chain);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
        Object response;
        try {
            response = chainProceed.invoke(chain, request);
        } catch (InvocationTargetException e) {
            // Preserve OkHttp's original IOException/RuntimeException for the host App.
            throw e.getCause();
        }
        try {
            mirror(request, response);
        } catch (Throwable e) {
            DROPPED.incrementAndGet();
            // Exception messages can include request URLs or credentials.
            if (ERROR_LOGGED.compareAndSet(false, true)) {
                Log.w("CxHook", "mirror failed: " + e.getClass().getSimpleName());
            }
        }
        return response;
    }

    private void mirror(Object request, Object response) throws Exception {
        JSONObject json = snapshot(request, response);
        if (json != null) enqueue(json);
    }

    private JSONObject snapshot(Object request, Object response) throws Exception {
        Class<?> requestType = Class.forName("okhttp3.Request", false, hostLoader);
        Object url = requestType.getMethod("url").invoke(request);
        HookRules.Snapshot ruleSnapshot = rules.current();
        int ruleLimit = ruleSnapshot.limit(url.toString());
        // Reject before accessing any headers or bodies, including the request body.
        if (ruleLimit == 0) return null;
        JSONObject json = host.envelope("req");
        json.put("id", UUID.randomUUID().toString());
        json.put("process", host.processName);
        json.put("pid", Process.myPid());
        json.put("ruleVersion", ruleSnapshot.version);
        json.put("ts", System.currentTimeMillis());
        JSONObject req = new JSONObject();
        req.put("method", requestType.getMethod("method").invoke(request));
        req.put("url", url.toString());
        req.put("headers", headers(requestType.getMethod("headers").invoke(request)));
        req.put("body", readRequestBody(requestType.getMethod("body").invoke(request)));
        json.put("request", req);

        Class<?> responseType = Class.forName("okhttp3.Response", false, hostLoader);
        JSONObject resp = new JSONObject();
        resp.put("status", responseType.getMethod("code").invoke(response));
        resp.put("message", responseType.getMethod("message").invoke(response));
        JSONObject responseHeaders = headers(responseType.getMethod("headers").invoke(response));
        resp.put("headers", responseHeaders);
        Object body = responseType.getMethod("body").invoke(response);
        if (body == null) {
            resp.put("body", "");
        } else {
            Class<?> bodyType = Class.forName("okhttp3.ResponseBody", false, hostLoader);
            long length = (long) bodyType.getMethod("contentLength").invoke(body);
            boolean selectedJson = ruleLimit > 0 ? isJson(responseHeaders)
                    : isSelectedXhsJson(url.toString(), responseHeaders);
            int max = ruleLimit > 0 ? ruleLimit : (selectedJson ? XHS_JSON_BODY_MAX : BODY_MAX);
            if (length == 0) {
                resp.put("body", "");
            } else if (length > max) {
                omitBody(resp, "[响应体超过镜像上限]", "declared-size-limit");
            } else if (!selectedJson && length < 0) {
                omitBody(resp, "[响应体长度未知且未命中定向规则]", "unknown-length-unselected");
            } else {
                try {
                    // Unknown-length JSON needs one extra byte to distinguish a complete
                    // document from a truncated prefix. peekBody does not consume the body.
                    long peekLimit = length < 0 ? (long) max + 1 : length;
                    Object snapshot = responseType.getMethod("peekBody", long.class)
                            .invoke(response, peekLimit);
                    long captured = (long) bodyType.getMethod("contentLength").invoke(snapshot);
                    if (captured > max) {
                        omitBody(resp, "[响应体超过镜像上限]", "captured-size-limit");
                    } else if (captured < 0 || (length >= 0 && captured != length)) {
                        omitBody(resp, "[响应体读取不完整]", "peek-incomplete");
                    } else {
                        resp.put("body", bodyType.getMethod("string").invoke(snapshot));
                    }
                } catch (Exception ignored) {
                    // Keep metadata and return the original response to the host App.
                    omitBody(resp, "[响应体镜像读取失败]", "peek-error");
                }
            }
        }
        json.put("response", resp);
        return json;
    }

    private boolean isSelectedXhsJson(String url, JSONObject responseHeaders) {
        if (!host.isXhs()) return false;
        try {
            String path = new URI(url).getRawPath();
            if (!selectedXhsPath(path)) return false;
            return isJson(responseHeaders);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isJson(JSONObject responseHeaders) {
        String contentType = headerIgnoreCase(responseHeaders, "Content-Type");
        if (contentType == null) return false;
        String type = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return type.equals("application/json") || (type.startsWith("application/") && type.endsWith("+json"));
    }

    private static String headerIgnoreCase(JSONObject headers, String wanted) {
        for (Iterator<String> names = headers.keys(); names.hasNext();) {
            String name = names.next();
            if (name.equalsIgnoreCase(wanted)) return headers.optString(name, null);
        }
        return null;
    }

    private static boolean selectedXhsPath(String path) {
        switch (path) {
            case "/api/sns/v1/note/detailfeed":
            case "/api/sns/v4/note/user/posted":
            case "/api/sns/v3/user/info":
            case "/api/sns/v5/note/comment/list":
            case "/api/sns/v1/note/imagefeed":
            case "/api/sns/v10/search/notes":
                return true;
            default:
                return false;
        }
    }

    private static void omitBody(JSONObject response, String reason, String code) throws Exception {
        response.put("body", reason);
        response.put("bodyOmitted", true);
        response.put("bodyOmittedReason", code);
    }

    private String readRequestBody(Object body) {
        if (body == null) return "";
        try {
            String className = body.getClass().getName();
            if (!className.equals("okhttp3.RequestBody$Companion$toRequestBody$1")
                    && !className.equals("okhttp3.RequestBody$Companion$toRequestBody$2")
                    && !className.equals("okhttp3.FormBody")) {
                return "[请求体类型未确认可重复读取，已略过]";
            }
            Class<?> bodyType = Class.forName("okhttp3.RequestBody", false, hostLoader);
            // Missing methods (older OkHttp) or a custom body mean replay safety is unknown.
            if (!repeatable(bodyType, body)) return "[请求体不可确认可重复读取，已略过]";
            long length = (long) bodyType.getMethod("contentLength").invoke(body);
            if (length < 0 || length > BODY_MAX) return "[请求体长度未知或超过镜像上限]";
            if (className.equals("okhttp3.RequestBody$Companion$toRequestBody$1")) {
                Object byteString = field(body, "$this_toRequestBody");
                Class<?> byteStringType = Class.forName("okio.ByteString", false, hostLoader);
                long size = ((Number) byteStringType.getMethod("size").invoke(byteString)).longValue();
                if (size > BODY_MAX) return "[请求体超过镜像上限]";
                byte[] bytes = (byte[]) byteStringType.getMethod("toByteArray").invoke(byteString);
                return new String(bytes, StandardCharsets.UTF_8);
            }
            if (className.equals("okhttp3.RequestBody$Companion$toRequestBody$2")) {
                byte[] bytes = (byte[]) field(body, "$this_toRequestBody");
                int offset = ((Number) field(body, "$offset")).intValue();
                int count = ((Number) field(body, "$byteCount")).intValue();
                if (offset < 0 || count < 0 || count > BODY_MAX || offset > bytes.length - count) {
                    return "[请求体长度无效，已略过]";
                }
                return new String(bytes, offset, count, StandardCharsets.UTF_8);
            }
            if (className.equals("okhttp3.FormBody")) {
                // FormBody is final, in-memory and repeatable; its known length is already bounded.
                Class<?> bufferType = Class.forName("okio.Buffer", false, hostLoader);
                Class<?> sinkType = Class.forName("okio.BufferedSink", false, hostLoader);
                Object buffer = bufferType.getConstructor().newInstance();
                bodyType.getMethod("writeTo", sinkType).invoke(body, buffer);
                long actual = (long) bufferType.getMethod("size").invoke(buffer);
                if (actual > BODY_MAX) return "[请求体超过镜像上限]";
                return (String) bufferType.getMethod("readUtf8").invoke(buffer);
            }
            return "[请求体类型未确认可重复读取，已略过]";
        } catch (Throwable ignored) {
            return "[请求体无法安全读取]";
        }
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static boolean repeatable(Class<?> owner, Object target) {
        try {
            return !Boolean.TRUE.equals(owner.getMethod("isOneShot").invoke(target))
                    && !Boolean.TRUE.equals(owner.getMethod("isDuplex").invoke(target));
        } catch (Throwable ignored) {
            // Older OkHttp versions may not expose the safety flags.
            return false;
        }
    }

    private JSONObject headers(Object headers) throws Exception {
        Class<?> type = Class.forName("okhttp3.Headers", false, hostLoader);
        @SuppressWarnings("unchecked")
        Iterable<String> names = (Iterable<String>) type.getMethod("names").invoke(headers);
        JSONObject out = new JSONObject();
        Method get = type.getMethod("get", String.class);
        for (String name : names) out.put(name, get.invoke(headers, name));
        return out;
    }

    private static void enqueue(JSONObject json) {
        byte[] bytes = encodeEnvelope(json);
        if (bytes == null) { DROPPED.incrementAndGet(); return; }
        if (!reservePending(bytes.length)) { DROPPED.incrementAndGet(); return; }
        byte[] payload = bytes;
        try {
            SENDER.execute(() -> {
                try {
                    if (!HookTransport.retry(payload, MirrorInterceptor::post)) DROPPED.incrementAndGet();
                }
                finally { PENDING_BYTES.addAndGet(-payload.length); }
            });
        } catch (RejectedExecutionException ignored) {
            PENDING_BYTES.addAndGet(-payload.length);
            DROPPED.incrementAndGet();
        }
    }

    private static byte[] encodeEnvelope(JSONObject json) {
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > ENVELOPE_MAX) {
            JSONObject response = json.optJSONObject("response");
            if (response == null) return null;
            try {
                omitBody(response, "[镜像封包超过上限]", "envelope-size-limit");
                bytes = json.toString().getBytes(StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                return null;
            }
            if (bytes.length > ENVELOPE_MAX) return null;
        }
        return bytes;
    }

    static long dropped() { return DROPPED.get(); }

    private static boolean reservePending(int size) {
        while (true) {
            long current = PENDING_BYTES.get();
            if (current + size > PENDING_BYTES_MAX) return false;
            if (PENDING_BYTES.compareAndSet(current, current + size)) return true;
        }
    }

    static void post(byte[] body) throws Exception {
        HookTransport.post(body, 4096);
    }
}
