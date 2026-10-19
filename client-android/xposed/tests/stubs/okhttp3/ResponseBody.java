package okhttp3;

/** ASCII-only body fixture with independently declared content length. */
public final class ResponseBody {
    final String content;
    private final long declaredLength;
    public ResponseBody(String content, long declaredLength) {
        this.content = content;
        this.declaredLength = declaredLength;
    }
    public long contentLength() { return declaredLength; }
    public String string() { return content; }
}
