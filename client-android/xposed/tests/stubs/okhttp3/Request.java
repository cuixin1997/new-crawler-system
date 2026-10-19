package okhttp3;

public final class Request {
    public int headerReads;
    public int bodyReads;
    private final String address;

    public Request(String address) { this.address = address; }
    public String url() { return address; }
    public String method() { return "GET"; }
    public Object headers() {
        headerReads++;
        throw new IllegalStateException("synthetic header access");
    }
    public Object body() { bodyReads++; return null; }
}
