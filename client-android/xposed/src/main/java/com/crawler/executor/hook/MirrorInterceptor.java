package com.crawler.executor.hook;

import android.util.Log;
import org.json.JSONObject;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OkHttp mirror backed by the target App's own Interceptor interface.
 * This class deliberately has no static okhttp3/okio references: Vector loads module
 * classes with a different ClassLoader from the target App's OkHttp classes.
 */
public final class MirrorInterceptor implements InvocationHandler {
    private static final int BODY_MAX = 64 * 1024;
    private static final AtomicBoolean ERROR_LOGGED = new AtomicBoolean(false);
    private static final ThreadPoolExecutor SENDER = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16), task -> {
                Thread worker = new Thread(task, "CxHook-send");
                worker.setDaemon(true);
                return worker;
            }, new ThreadPoolExecutor.DiscardPolicy());

    private final ClassLoader hostLoader;
    private final Method chainRequest;
    private final Method chainProceed;

    private MirrorInterceptor(ClassLoader hostLoader) throws ReflectiveOperationException {
        this.hostLoader = hostLoader;
        Class<?> chain = Class.forName("okhttp3.Interceptor$Chain", false, hostLoader);
        Class<?> request = Class.forName("okhttp3.Request", false, hostLoader);
        chainRequest = chain.getMethod("request");
        chainProceed = chain.getMethod("proceed", request);
    }

    static Object create(ClassLoader hostLoader) throws ReflectiveOperationException {
        Class<?> interceptor = Class.forName("okhttp3.Interceptor", false, hostLoader);
        return Proxy.newProxyInstance(hostLoader, new Class<?>[]{interceptor},
                new MirrorInterceptor(hostLoader));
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
            if (ERROR_LOGGED.compareAndSet(false, true)) Log.w("CxHook", "mirror failed", e);
        }
        return response;
    }

    private void mirror(Object request, Object response) throws Exception {
        JSONObject json = new JSONObject();
        json.put("type", "req");
        json.put("app", OkHookModule.hostPackage);
        json.put("ts", System.currentTimeMillis());

        Class<?> requestType = Class.forName("okhttp3.Request", false, hostLoader);
        JSONObject req = new JSONObject();
        req.put("method", requestType.getMethod("method").invoke(request));
        req.put("url", requestType.getMethod("url").invoke(request).toString());
        req.put("headers", headers(requestType.getMethod("headers").invoke(request)));
        req.put("body", readRequestBody(requestType.getMethod("body").invoke(request)));
        json.put("request", req);

        Class<?> responseType = Class.forName("okhttp3.Response", false, hostLoader);
        JSONObject resp = new JSONObject();
        resp.put("status", responseType.getMethod("code").invoke(response));
        resp.put("message", responseType.getMethod("message").invoke(response));
        resp.put("headers", headers(responseType.getMethod("headers").invoke(response)));
        Object body = responseType.getMethod("body").invoke(response);
        if (body == null) {
            resp.put("body", "");
        } else {
            Class<?> bodyType = Class.forName("okhttp3.ResponseBody", false, hostLoader);
            long length = (long) bodyType.getMethod("contentLength").invoke(body);
            if (length == 0) {
                resp.put("body", "");
            } else if (length > 0 && length <= BODY_MAX) {
                // Read only a known finite body; an unknown-length stream may never finish.
                Object snapshot = responseType.getMethod("peekBody", long.class).invoke(response, length);
                resp.put("body", bodyType.getMethod("string").invoke(snapshot));
            } else {
                resp.put("body", "[响应体长度未知或超过镜像上限]");
                resp.put("bodyOmitted", true);
            }
        }
        json.put("response", resp);
        enqueue(json);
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
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        SENDER.execute(() -> {
            try { post(bytes); }
            catch (Throwable ignored) { /* Receiver may be stopped. */ }
        });
    }

    static void post(byte[] body) throws Exception {
        // Raw loopback TCP avoids the target App's cleartext HTTP network policy.
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", 9517), 500);
            socket.setSoTimeout(1000);
            OutputStream output = socket.getOutputStream();
            String headers = "POST /hook HTTP/1.1\r\nHost: 127.0.0.1:9517\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
            output.write(body);
            output.flush();
            socket.getInputStream().read();
        }
    }
}
