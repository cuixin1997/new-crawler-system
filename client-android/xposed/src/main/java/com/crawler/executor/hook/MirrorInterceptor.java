package com.crawler.executor.hook;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

/**
 * OkHttp 镜像拦截器：在 Builder.build() 之前由 hook 注入到目标 App 的拦截器列表。
 * 每个请求/响应被复制一份（body 用 Buffer 复制，不消费原流）POST 给执行器。
 */
public class MirrorInterceptor implements Interceptor {

    /** 请求/响应体镜像上限（字节） */
    private static final int BODY_MAX = 512 * 1024;

    @Override
    public Response intercept(Chain chain) throws java.io.IOException {
        Request request = chain.request();
        Response response = chain.proceed(request);
        try {
            mirror(request, response);
        } catch (Throwable ignored) {
            // 镜像失败绝不影响宿主 App 的原请求
        }
        return response;
    }

    private static void mirror(Request request, Response response) throws Exception {
        JSONObject json = new JSONObject();
        json.put("type", "req");
        json.put("app", OkHookModule.hostPackage);
        json.put("ts", System.currentTimeMillis());

        JSONObject req = new JSONObject();
        req.put("method", request.method());
        req.put("url", request.url().toString());
        req.put("headers", headers(request.headers()));
        req.put("body", readRequestBody(request));
        json.put("request", req);

        JSONObject resp = new JSONObject();
        resp.put("status", response.code());
        resp.put("message", response.message());
        resp.put("headers", headers(response.headers()));
        ResponseBody body = response.body();
        if (body != null) {
            // peekBody 复制流，不破坏原响应
            String text = response.peekBody(BODY_MAX).string();
            resp.put("body", text);
        }
        json.put("response", resp);

        post(json.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String readRequestBody(Request request) throws Exception {
        okhttp3.RequestBody body = request.body();
        if (body == null) return "";
        Buffer buffer = new Buffer();
        body.writeTo(buffer);
        long size = buffer.size();
        String text = size > BODY_MAX
                ? buffer.readUtf8(BODY_MAX)
                : buffer.readUtf8();
        if (size > BODY_MAX) text += "...(截断,共" + size + "B)";
        return text;
    }

    private static JSONObject headers(okhttp3.Headers headers) throws Exception {
        JSONObject out = new JSONObject();
        for (Iterator<String> it = headers.names().iterator(); it.hasNext(); ) {
            String name = it.next();
            out.put(name, headers.get(name));
        }
        return out;
    }

    static void post(byte[] body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:9517/hook").openConnection();
        try {
            conn.setConnectTimeout(1000);
            conn.setReadTimeout(2000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.length);
            conn.setRequestProperty("Content-Type", "application/json");
            OutputStream os = conn.getOutputStream();
            os.write(body);
            os.close();
            conn.getInputStream().close();
        } finally {
            conn.disconnect();
        }
    }
}
