package com.crawler.executor.hook;

import okhttp3.Interceptor;
import okhttp3.Request;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real production rule matching and counter interceptor; no Android/device or network traffic. */
public final class RequestCounterScopeRegression {
    private static int checks;
    private static final String BINDING = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
    private static void scope(HookRules rules, String host, String path) throws Exception {
        JSONArray entries = new JSONArray();
        if (path != null) entries.put(new JSONObject().put("host", host).put("path", path).put("maxBodyBytes", 1024));
        rules.apply(new JSONObject().put("version", (path == null ? "e" : "a").repeat(64)).put("rules", entries));
    }
    private static JSONObject status(RequestCounter counter) throws Exception {
        JSONObject value = new JSONObject(); counter.addStatus(value); return value;
    }
    private static final class Chain implements Interceptor.Chain {
        private final Request value;
        private final int before = HookTransport.payloads.size();
        private final boolean counted;
        private final boolean fail;
        int calls;
        Chain(Request value, boolean counted, boolean fail) { this.value=value; this.counted=counted; this.fail=fail; }
        public Request request() { return value; }
        public Object proceed(Request actual) throws Exception {
            calls++;
            check(actual == value, "request identity changed");
            check(HookTransport.payloads.size() == before + (counted ? 1 : 0), "scope count/order changed");
            if (fail) throw new java.io.IOException("original host failure");
            return "original response";
        }
    }
    private static void exchange(Interceptor interceptor, Object url, boolean counted) throws Exception {
        Chain chain = new Chain(new Request(url), counted, false);
        check("original response".equals(interceptor.intercept(chain)) && chain.calls == 1, "host response or dispatch changed");
    }
    public static void main(String[] args) throws Exception {
        HookTransport.accept = true;
        HookTransport.payloads.clear();
        HostIdentity host = new HostIdentity.Resolver("com.example.target")
                .onPackageLoaded(true, "com.example.target", "com.example.target");
        HookRules rules = new HookRules();
        RequestCounter counter = new RequestCounter(args[0], host, rules);
        counter.configure(new JSONObject().put("enabled", true).put("binding", BINDING));
        Interceptor interceptor = (Interceptor)counter.interceptor(RequestCounterScopeRegression.class.getClassLoader());

        exchange(interceptor, "https://api.example.test/selected", false);
        check(!status(counter).getBoolean("counterReady"), "legacy all-traffic mirror pretended to be declared counter scope");
        check(!status(counter).getBoolean("counterScopeReady"), "legacy scope proof was ready");
        scope(rules, "", null);
        exchange(interceptor, "https://api.example.test/selected", false);
        check(!status(counter).getBoolean("counterReady"), "empty scope pretended to be ready");
        check(!status(counter).getBoolean("counterScopeReady"), "empty scope proof was ready");

        scope(rules, "api.example.test", "/selected");
        check(status(counter).getBoolean("counterReady"), "valid shared rules not observed without recreating counter");
        check("hook-rules-v1".equals(status(counter).getString("counterMode")), "scope-aware protocol mode missing");
        check(status(counter).getBoolean("counterScopeReady"), "declared live scope proof missing");
        RequestCounter uninjected = new RequestCounter(args[0]+"-uninjected", host, rules);
        JSONObject scopeOnly = status(uninjected);
        check(scopeOnly.getBoolean("counterScopeReady") && !scopeOnly.getBoolean("counterReady"),
                "scope proof incorrectly depended on injection, enabled or binding");
        exchange(interceptor, "https://api.example.test/selected", true);
        exchange(interceptor, "https://API.EXAMPLE.TEST/selected?cursor=2", true);
        exchange(interceptor, "https://api.example.test/heartbeat", false);
        exchange(interceptor, "https://cdn.example.test/image.jpg", false);
        exchange(interceptor, "https://other.example.test/selected", false);
        exchange(interceptor, "https://api.example.test/selected/child", false);
        exchange(interceptor, "https://api.example.test/SELECTED", false);
        exchange(interceptor, "not a URL", false);
        JSONObject clean = status(counter);
        check(clean.getLong("counterPending") == 0 && clean.getLong("counterDropped") == 0,
                "out-of-scope traffic created queued count or loss");
        JSONObject event = new JSONObject(HookTransport.payloads.get(0));
        check(!event.has("request") && !event.has("url") && event.getString("binding").equals(BINDING),
                "scope selection leaked URL or changed binding");

        scope(rules, "", "/new");
        exchange(interceptor, "https://api.example.test/selected", false);
        exchange(interceptor, "https://another.example.test/new?x=1", true);
        Chain failure = new Chain(new Request("https://another.example.test/new"), true, true);
        try { interceptor.intercept(failure); throw new AssertionError("original exception swallowed"); }
        catch (java.io.IOException expected) { check(failure.calls == 1, "failed host dispatch duplicated"); }
        Chain outsideFailure = new Chain(new Request("https://another.example.test/heartbeat"), false, true);
        try { interceptor.intercept(outsideFailure); throw new AssertionError("outside exception swallowed"); }
        catch (java.io.IOException expected) { check(outsideFailure.calls == 1, "outside failed dispatch duplicated"); }
        scope(rules, "", null);
        exchange(interceptor, "https://another.example.test/new", false);
        check(!status(counter).getBoolean("counterReady"), "hot empty scope remained ready");
        check(!status(counter).getBoolean("counterScopeReady"), "hot empty scope proof remained ready");
        rules.apply(new JSONObject().put("version", "legacy").put("rules", JSONObject.NULL));
        exchange(interceptor, "https://another.example.test/new", false);
        check(!status(counter).getBoolean("counterReady"), "hot legacy scope remained ready");
        check(!status(counter).getBoolean("counterScopeReady"), "hot legacy scope proof remained ready");
        scope(rules, "", "/new");

        Request broken = new Request("https://another.example.test/new"); broken.unreadable = true;
        Chain unreadable = new Chain(broken, false, false);
        check("original response".equals(interceptor.intercept(unreadable)), "URL reflection failure changed original dispatch");
        JSONObject unknown = status(counter);
        check(unknown.getLong("counterPending") == 0 && unknown.getLong("counterDropped") == 0,
                "unreadable URL invented a selected-request loss");
        check(!unknown.getBoolean("counterReady"), "unreadable request still reported reliable scope inspection");
        check(!unknown.getBoolean("counterScopeReady"), "unreadable request kept scope proof ready");
        exchange(interceptor, "https://another.example.test/new", true);
        check(!status(counter).getBoolean("counterReady"), "a later request erased prior unknown scope inspection");
        check(!status(counter).getBoolean("counterScopeReady"), "later request erased failed scope proof");

        RequestCounter nullUrlCounter = new RequestCounter(args[0]+"-null", host, rules);
        nullUrlCounter.configure(new JSONObject().put("enabled", true).put("binding", BINDING));
        Interceptor nullUrlInterceptor = (Interceptor)nullUrlCounter.interceptor(RequestCounterScopeRegression.class.getClassLoader());
        exchange(nullUrlInterceptor, null, false);
        JSONObject nullState = status(nullUrlCounter);
        check(!nullState.getBoolean("counterReady") && nullState.getLong("counterDropped") == 0,
                "null URL scope was reported ready or counted as a loss");
        check(!nullState.getBoolean("counterScopeReady"), "null URL kept scope proof ready");

        RequestCounter failedStore = new RequestCounter(args[0]+"-failed-store", host, rules);
        failedStore.configure(new JSONObject().put("enabled", true).put("binding", BINDING));
        Interceptor failedStoreInterceptor = (Interceptor)failedStore.interceptor(RequestCounterScopeRegression.class.getClassLoader());
        java.lang.reflect.Field database = RequestCounter.class.getDeclaredField("db");
        database.setAccessible(true); database.set(failedStore, null);
        JSONObject failedStoreState = status(failedStore);
        check(!failedStoreState.getBoolean("counterScopeReady") && !failedStoreState.getBoolean("counterReady"),
                "unavailable store was masked by valid scope rules");
        exchange(failedStoreInterceptor, "https://another.example.test/new", false);
        System.out.println("PASS: " + checks + " selected host/path, live rule updates, no-scope readiness, outside traffic/loss isolation and reflection-failure checks");
    }
}
