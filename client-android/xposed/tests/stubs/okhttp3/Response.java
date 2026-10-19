package okhttp3;

import java.util.Map;

/** Reflection fixture for production non-consuming peekBody decisions. */
public final class Response {
    private final ResponseBody body;
    public long peekLimit = -1;
    public Response(ResponseBody body) { this.body = body; }
    public int code() { return 200; }
    public String message() { return "OK"; }
    public Headers headers() { return new Headers(Map.of("Content-Type", "application/json")); }
    public ResponseBody body() { return body; }
    public ResponseBody peekBody(long limit) {
        peekLimit = limit;
        int captured = (int) Math.min(limit, body.content.length());
        return new ResponseBody(body.content.substring(0, captured), captured);
    }
}
