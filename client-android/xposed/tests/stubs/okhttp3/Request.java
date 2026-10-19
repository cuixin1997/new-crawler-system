package okhttp3;

public final class Request {
    public int headerReads;
    public int bodyReads;
    private final String address;
    private final Headers testHeaders;

    public Request(String address) { this(address, null); }
    public Request(String address, Headers headers) { this.address = address; this.testHeaders = headers; }
    public String url() { return address; }
    public String method() { return "GET"; }
    public Object headers() {
        headerReads++;
        if (testHeaders != null) return testHeaders;
        throw new IllegalStateException("synthetic header access");
    }
    public Object body() { bodyReads++; return null; }
}
