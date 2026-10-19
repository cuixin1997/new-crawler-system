package okhttp3;

import java.util.Map;

/** Minimal reflection fixture; never performs a network request. */
public final class Headers {
    private final Map<String, String> values;
    public Headers(Map<String, String> values) { this.values = values; }
    public Iterable<String> names() { return values.keySet(); }
    public String get(String name) { return values.get(name); }
}
