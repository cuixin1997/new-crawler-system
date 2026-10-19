package com.crawler.executor.hook;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Configuration/cold-cache and real loopback HTTP regressions; no Android/Xposed emulation. */
public final class HookRulesRegression {
    private static int checks;
    private static final String VERSION = "0123456789abcdef".repeat(4);

    public static void main(String[] args) throws Exception {
        matching();
        cache();
        filterBeforeBody();
        largeBodySnapshot();
        framing();
        retryOverSocket();
        hardDeadline();
        queueBounds();
        System.out.println("Hook rules/transport regression: " + checks + " checks passed");
    }

    private static JSONObject config(JSONArray entries) throws Exception {
        return new JSONObject().put("version", VERSION).put("rules", entries);
    }

    private static JSONObject rule(String host, String path, Object bytes) throws Exception {
        return new JSONObject().put("host", host).put("path", path).put("maxBodyBytes", bytes);
    }

    private static void matching() throws Exception {
        HookRules.Snapshot selected = HookRules.Snapshot.parse(config(new JSONArray()
                .put(rule("API.EXAMPLE.COM", "/v1/feed", 4096))
                .put(rule("", "/v1/public", 8192))));
        check(selected.limit("https://api.example.com/v1/feed?q=1") == 4096, "host case and query preserved");
        check(selected.limit("https://api.example.com.evil/v1/feed") == 0, "host is exact");
        check(selected.limit("https://api.example.com/v1/feed/more") == 0, "path is exact");
        check(selected.limit("https://api.example.com/V1/feed") == 0, "path is case sensitive");
        check(selected.limit("https://other.invalid/v1/public") == 8192, "empty host covers other hosts");
        check(selected.limit("invalid URL") == 0, "malformed URLs rejected");
        check(HookRules.Snapshot.parse(config(new JSONArray())).limit("https://api.example.com/v1/feed") == 0,
                "empty rules disable capture");
        check(HookRules.Snapshot.parse(new JSONObject().put("version", "legacy").put("rules", JSONObject.NULL))
                .limit("https://any.invalid/") == -1, "legacy preserves full-traffic mode");
        for (JSONObject invalid : List.of(
                config(new JSONArray().put(rule("https://api.example.com", "/v1/feed", 4096))),
                config(new JSONArray().put(rule("", "v1/feed", 4096))),
                config(new JSONArray().put(rule("", "/v1/feed?x=1", 4096))),
                config(new JSONArray().put(rule("", "/v1/bad path", 4096))),
                config(new JSONArray().put(rule("", "/v1/%invalid", 4096))),
                config(new JSONArray().put(rule("", "/v1/feed", 0))),
                config(new JSONArray().put(rule("", "/v1/feed", HookRules.MAX_BODY_BYTES + 1))),
                config(new JSONArray().put(rule("", "/v1/feed", 1.5))),
                config(new JSONArray().put(rule("", "/v1/feed", "4096"))),
                new JSONObject().put("version", "legacy").put("rules", new JSONArray()),
                new JSONObject().put("version", "wrong").put("rules", new JSONArray()))) {
            reject(() -> HookRules.Snapshot.parse(invalid), "invalid configuration rejected");
        }
        JSONArray tooMany = new JSONArray();
        for (int i = 0; i <= HookRules.MAX_RULES; i++) tooMany.put(rule("", "/" + i, 1));
        reject(() -> HookRules.Snapshot.parse(config(tooMany)), "rule count bounded");
        HookRules state = new HookRules();
        state.apply(config(new JSONArray().put(rule("", "/selected", 1234))));
        reject(() -> state.apply(config(new JSONArray().put(rule("", "/bad", -1)))), "invalid update rejected");
        check(state.current().limit("https://a.invalid/selected") == 1234, "invalid update preserves active snapshot");
        check(HookRules.MAX_BODY_BYTES == 20 * 1024 * 1024, "raw rule ceiling is exactly 20 MiB");
        check(HookRules.Snapshot.parse(config(new JSONArray().put(rule("", "/large", HookRules.MAX_BODY_BYTES))))
                .limit("https://a.invalid/large") == HookRules.MAX_BODY_BYTES, "exact 20 MiB rule accepted");
    }

    private static void cache() throws Exception {
        File data = Files.createTempDirectory("cx-hook-cache-").toFile();
        try {
            HookRules original = new HookRules();
            original.restore(data.getAbsolutePath(), "com.fixture");
            original.apply(config(new JSONArray().put(rule("", "/persisted", 2048)))
                    .put("request", "must never enter the cache"));
            File cache = new File(data, "files/crawler-hook/rules-v1.json");
            JSONObject saved = new JSONObject(Files.readString(cache.toPath()));
            check(saved.length() == 3 && !saved.has("request") && "com.fixture".equals(saved.getString("app")),
                    "cache stores only app/version/rules");
            HookRules restarted = new HookRules();
            restarted.restore(data.getAbsolutePath(), "com.fixture");
            check(restarted.current().limit("https://a.invalid/persisted") == 2048,
                    "new process restores rules without executor connection");
            HookRules wrongApp = new HookRules();
            wrongApp.restore(data.getAbsolutePath(), "com.other");
            check(wrongApp.current().rules == null, "another application's cache is rejected");
            restarted.apply(config(new JSONArray()));
            HookRules disabled = new HookRules();
            disabled.restore(data.getAbsolutePath(), "com.fixture");
            check(disabled.current().rules != null && disabled.current().rules.isEmpty(), "disabled state survives restart");
            disabled.apply(new JSONObject().put("version", "legacy").put("rules", JSONObject.NULL));
            HookRules legacy = new HookRules();
            legacy.restore(data.getAbsolutePath(), "com.fixture");
            check(legacy.current().rules == null, "legacy update replaces previous restrictive cache");
            Files.writeString(cache.toPath(), "{broken");
            HookRules corrupt = new HookRules();
            corrupt.restore(data.getAbsolutePath(), "com.fixture");
            check(corrupt.current().rules == null, "corrupt cache does not stop application startup");
            Files.write(cache.toPath(), new byte[HookRules.MAX_CONFIG_BYTES + 1]);
            HookRules oversized = new HookRules();
            oversized.restore(data.getAbsolutePath(), "com.fixture");
            check(oversized.current().rules == null, "oversized cache bounded before parsing");
            check(new File(data, "files/crawler-hook").list((dir, name) -> name.endsWith(".tmp")).length == 0,
                    "atomic replacement leaves no temporary cache");
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> paths = Files.walk(data.toPath())) {
                for (java.nio.file.Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void filterBeforeBody() throws Exception {
        HookRules state = new HookRules();
        state.apply(config(new JSONArray().put(rule("api.example.com", "/selected", 1024))));
        HostIdentity host = new HostIdentity.Resolver("com.fixture:worker")
                .onPackageLoaded(true, "com.fixture", "com.fixture");
        okhttp3.Interceptor mirror = (okhttp3.Interceptor) MirrorInterceptor.create(
                HookRulesRegression.class.getClassLoader(), host, state);
        okhttp3.Request request = new okhttp3.Request("https://api.example.com/not-selected");
        Object response = new Object();
        Object returned = mirror.intercept(new okhttp3.Interceptor.Chain() {
            public okhttp3.Request request() { return request; }
            public Object proceed(okhttp3.Request ignored) { return response; }
        });
        check(returned == response, "filter preserves target App response");
        check(request.headerReads == 0 && request.bodyReads == 0, "unmatched request accesses no headers or bodies");
        state.apply(config(new JSONArray()));
        mirror.intercept(new okhttp3.Interceptor.Chain() {
            public okhttp3.Request request() { return request; }
            public Object proceed(okhttp3.Request ignored) { return response; }
        });
        check(request.headerReads == 0 && request.bodyReads == 0, "disabled capture accesses no headers or bodies");
        state.apply(config(new JSONArray().put(rule("", "/not-selected", 1024))));
        returned = mirror.intercept(new okhttp3.Interceptor.Chain() {
            public okhttp3.Request request() { return request; }
            public Object proceed(okhttp3.Request ignored) { return response; }
        });
        check(request.headerReads == 1 && returned == response, "live update reaches mirror while mirror failures preserve response");
    }

    private static void framing() throws Exception {
        byte[] utf8 = "规则".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream framed = new ByteArrayOutputStream();
        framed.write(("HTTP/1.1 200 OK\r\nContent-Length: " + utf8.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        framed.write(utf8);
        check(Arrays.equals(HookTransport.response(new ByteArrayInputStream(framed.toByteArray()), 20), utf8),
                "HTTP Content-Length counts UTF-8 bytes");
        for (String invalid : List.of(
                "HTTP/1.1 500 Error\r\nContent-Length: 2\r\n\r\nok",
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 2\r\n\r\nok",
                "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nok",
                "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\nok",
                "HTTP/1.1 200 OK\r\n\r\nok",
                "HTTP/1.1 200 OK\r\nX-Long: " + "a".repeat(8192) + "\r\nContent-Length: 0\r\n\r\n")) {
            reject(() -> HookTransport.response(new ByteArrayInputStream(invalid.getBytes(StandardCharsets.US_ASCII)), 20),
                    "invalid/rejected/truncated HTTP is not delivery success");
        }
    }

    private static void largeBodySnapshot() throws Exception {
        int limit = HookRules.MAX_BODY_BYTES;
        String raw = "{\"x\":\"" + "\\\\".repeat((limit - 8) / 2) + "\"}";
        check(raw.getBytes(StandardCharsets.UTF_8).length == limit, "synthetic JSON is exactly 20 MiB");
        HookRules state = new HookRules();
        state.apply(config(new JSONArray().put(rule("", "/large", limit))));
        HostIdentity host = new HostIdentity.Resolver("com.fixture")
                .onPackageLoaded(true, "com.fixture", "com.fixture");
        Object handler = java.lang.reflect.Proxy.getInvocationHandler(MirrorInterceptor.create(
                HookRulesRegression.class.getClassLoader(), host, state));
        Method snapshot = MirrorInterceptor.class.getDeclaredMethod("snapshot", Object.class, Object.class);
        snapshot.setAccessible(true);
        Method encode = MirrorInterceptor.class.getDeclaredMethod("encodeEnvelope", JSONObject.class);
        encode.setAccessible(true);
        var request = new okhttp3.Request("https://api.example.com/large", new okhttp3.Headers(Map.of()));
        var known = new okhttp3.Response(new okhttp3.ResponseBody(raw, limit));
        JSONObject mirror = (JSONObject) snapshot.invoke(handler, request, known);
        check(raw.equals(mirror.getJSONObject("response").getString("body"))
                && !mirror.getJSONObject("response").optBoolean("bodyOmitted"), "known 20 MiB body captured without truncation");
        check(known.peekLimit == limit, "known body peeks declared bytes only");
        byte[] payload = (byte[]) encode.invoke(null, mirror);
        check(payload != null && payload.length > 39 * 1024 * 1024
                && payload.length < HookTransport.MAX_PAYLOAD_BYTES, "doubly escaped body fits mirror wire budget");
        check(raw.equals(new JSONObject(new String(payload, StandardCharsets.UTF_8))
                .getJSONObject("response").getString("body")), "large wire envelope round trips all body bytes");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread receiver = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    check(Arrays.equals(payload, readRequest(socket.getInputStream())), "40 MiB transport preserves payload bytes");
                    // Large-body parsing may exceed the small config/counter response timeout.
                    Thread.sleep(1200);
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".getBytes(StandardCharsets.US_ASCII));
                } catch (Throwable error) { failure.set(error); }
            }, "large-hook-fixture");
            receiver.setDaemon(true);
            receiver.start();
            check(Arrays.equals(HookTransport.post(payload, 20, server.getLocalPort()), new byte[]{'o','k'}),
                    "large delivery allows bounded acknowledgement processing time");
            receiver.join(5000);
            check(!receiver.isAlive() && failure.get() == null, "large local transport completes");
        }
        var unknown = new okhttp3.Response(new okhttp3.ResponseBody(raw, -1));
        JSONObject unknownResult = ((JSONObject) snapshot.invoke(handler, request, unknown)).getJSONObject("response");
        check(raw.equals(unknownResult.getString("body")) && unknown.peekLimit == (long) limit + 1,
                "unknown exact-limit JSON peeks one extra byte and keeps complete body");
        var declaredOver = new okhttp3.Response(new okhttp3.ResponseBody(raw, (long) limit + 1));
        JSONObject declaredResult = ((JSONObject) snapshot.invoke(handler, request, declaredOver)).getJSONObject("response");
        check(declaredResult.getBoolean("bodyOmitted") && "declared-size-limit".equals(declaredResult.getString("bodyOmittedReason"))
                && declaredOver.peekLimit == -1, "declared limit plus one is omitted before reading");
        var unknownOver = new okhttp3.Response(new okhttp3.ResponseBody(raw + " ", -1));
        JSONObject unknownOverResult = ((JSONObject) snapshot.invoke(handler, request, unknownOver)).getJSONObject("response");
        check(unknownOverResult.getBoolean("bodyOmitted")
                && "captured-size-limit".equals(unknownOverResult.getString("bodyOmittedReason")),
                "unknown limit plus one is explicitly omitted, never truncated");
        try {
            HookTransport.post(new byte[HookTransport.MAX_PAYLOAD_BYTES + 1], 20, 1);
            throw new AssertionError("oversized wire was accepted");
        } catch (IOException expected) {
            check("HTTP size limit".equals(expected.getMessage()), "transport rejects wire limit plus one before connecting");
        }
        var legacyHost = new HostIdentity.Resolver("com.fixture")
                .onPackageLoaded(true, "com.fixture", "com.fixture");
        Object legacy = java.lang.reflect.Proxy.getInvocationHandler(MirrorInterceptor.create(
                HookRulesRegression.class.getClassLoader(), legacyHost));
        var legacyResponse = new okhttp3.Response(new okhttp3.ResponseBody("{}", 64 * 1024 + 1));
        JSONObject legacyResult = ((JSONObject) snapshot.invoke(legacy, request, legacyResponse)).getJSONObject("response");
        check(legacyResult.getBoolean("bodyOmitted") && legacyResponse.peekLimit == -1,
                "ordinary legacy capture still rejects above 64 KiB");
        var xhsHost = new HostIdentity.Resolver("com.xingin.xhs")
                .onPackageLoaded(true, "com.xingin.xhs", "com.xingin.xhs");
        Object xhsLegacy = java.lang.reflect.Proxy.getInvocationHandler(MirrorInterceptor.create(
                HookRulesRegression.class.getClassLoader(), xhsHost));
        var xhsRequest = new okhttp3.Request("https://api.example.com/api/sns/v10/search/notes", new okhttp3.Headers(Map.of()));
        var xhsResponse = new okhttp3.Response(new okhttp3.ResponseBody("{}", 2 * 1024 * 1024 + 1));
        JSONObject xhsResult = ((JSONObject) snapshot.invoke(xhsLegacy, xhsRequest, xhsResponse)).getJSONObject("response");
        check(xhsResult.getBoolean("bodyOmitted") && xhsResponse.peekLimit == -1,
                "selected XHS legacy capture still rejects above 2 MiB");
    }

    private static void retryOverSocket() throws Exception {
        byte[] payload = new JSONObject().put("id", "stable-synthetic-id").put("type", "req")
                .toString().getBytes(StandardCharsets.UTF_8);
        List<String> deliveredIds = new ArrayList<>();
        AtomicReference<Throwable> serverError = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5000);
            Thread worker = new Thread(() -> {
                try {
                    for (int attempt = 0; attempt < 3; attempt++) {
                        try (Socket socket = server.accept()) {
                            byte[] request = readRequest(socket.getInputStream());
                            deliveredIds.add(new JSONObject(new String(request, StandardCharsets.UTF_8)).getString("id"));
                            // Includes an acknowledgement-lost case before the executor is ready.
                            if (attempt == 0) continue;
                            String status = attempt == 1 ? "503 Busy" : "200 OK";
                            socket.getOutputStream().write(("HTTP/1.1 " + status + "\r\nContent-Length: 2\r\n\r\nok")
                                    .getBytes(StandardCharsets.US_ASCII));
                        }
                    }
                } catch (Throwable error) { serverError.set(error); }
            }, "regression-hook-server");
            worker.start();
            boolean sent = HookTransport.retry(payload, bytes -> HookTransport.post(bytes, 20, server.getLocalPort()));
            worker.join(6000);
            check(sent && !worker.isAlive() && serverError.get() == null, "real socket retry survives receiver close and non-200 reply");
            check(deliveredIds.equals(List.of("stable-synthetic-id", "stable-synthetic-id", "stable-synthetic-id")),
                    "retry preserves the same message id for receiver deduplication");
        }
        AtomicInteger attempts = new AtomicInteger();
        check(!HookTransport.retry(payload, bytes -> { attempts.incrementAndGet(); throw new IOException("offline"); })
                && attempts.get() == 3, "permanent outage stops after three attempts");
    }

    private static byte[] readRequest(InputStream input) throws Exception {
        ByteArrayOutputStream headers = new ByteArrayOutputStream();
        String text;
        do {
            int value = input.read();
            if (value < 0 || headers.size() > 8192) throw new IOException("test request framing");
            headers.write(value);
            text = headers.toString(StandardCharsets.US_ASCII.name());
        } while (!text.endsWith("\r\n\r\n"));
        int length = -1;
        for (String line : text.split("\r\n")) {
            if (line.startsWith("Content-Length:")) length = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
        }
        if (length < 0) throw new IOException("test request length");
        return input.readNBytes(length);
    }

    private static void hardDeadline() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread worker = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    readRequest(socket.getInputStream());
                    for (int i = 0; i < 20; i++) {
                        socket.getOutputStream().write('H');
                        socket.getOutputStream().flush();
                        Thread.sleep(250);
                    }
                } catch (Exception expected) { }
            }, "regression-slow-http");
            worker.setDaemon(true);
            worker.start();
            long before = System.nanoTime();
            reject(() -> HookTransport.post(new byte[0], 20, server.getLocalPort()), "slow-drip HTTP bounded by hard deadline");
            long elapsed = (System.nanoTime() - before) / 1_000_000;
            check(elapsed < 3000, "response read cannot extend deadline by dribbling bytes");
            worker.join(2000);
        }
    }

    private static void queueBounds() throws Exception {
        Field pendingField = MirrorInterceptor.class.getDeclaredField("PENDING_BYTES");
        pendingField.setAccessible(true);
        AtomicLong pending = (AtomicLong) pendingField.get(null);
        Method reserve = MirrorInterceptor.class.getDeclaredMethod("reservePending", int.class);
        reserve.setAccessible(true);
        try {
            check(Boolean.TRUE.equals(reserve.invoke(null, 96 * 1024 * 1024)), "pending budget admits maximum bytes");
            check(Boolean.FALSE.equals(reserve.invoke(null, 1)), "pending budget rejects overflow");
        } finally { pending.set(0); }
        Method enqueue = MirrorInterceptor.class.getDeclaredMethod("enqueue", JSONObject.class);
        enqueue.setAccessible(true);
        long dropped = MirrorInterceptor.dropped();
        enqueue.invoke(null, new JSONObject().put("request", new JSONObject().put("body", "x".repeat(HookTransport.MAX_PAYLOAD_BYTES)))
                .put("response", new JSONObject()));
        check(MirrorInterceptor.dropped() == dropped + 1 && pending.get() == 0,
                "oversized envelopes count a drop and reserve no queued memory");
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static void reject(Checked action, String message) throws Exception {
        boolean rejected = false;
        try { action.run(); } catch (Exception expected) { rejected = true; }
        check(rejected, message);
    }
    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
}
