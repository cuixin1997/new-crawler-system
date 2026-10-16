package com.crawler.executor.hook;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;

/** JVM lifecycle regression: no Android device, request, or Xposed injection is simulated. */
public final class HostIdentityRegression {
    private static int checks;

    public static void main(String[] args) throws Exception {
        HostIdentity.Resolver main = new HostIdentity.Resolver("com.xingin.xhs");
        HostIdentity host = main.onPackageLoaded(true, "com.xingin.xhs", "com.xingin.xhs");
        Object interceptor = MirrorInterceptor.create(HostIdentityRegression.class.getClassLoader(), host);
        Object handler = Proxy.getInvocationHandler(interceptor);
        Method selected = MirrorInterceptor.class.getDeclaredMethod(
                "isSelectedXhsJson", String.class, JSONObject.class);
        selected.setAccessible(true);
        JSONObject headers = new JSONObject().put("cOnTeNt-TyPe", "application/json; charset=utf-8");
        String search = "https://example.invalid/api/sns/v10/search/notes";

        check(Boolean.TRUE.equals(selected.invoke(handler, search, headers)), "initial XHS selection");
        HostIdentity shared = main.onPackageLoaded(false, "com.miui.contentcatcher", "com.miui.contentcatcher");
        check(host == shared, "shared package cannot replace host identity");
        check("com.xingin.xhs".equals(shared.envelope("req").getString("app")), "request keeps actual host");
        check("com.xingin.xhs".equals(shared.envelope("ping").getString("app")), "ping keeps actual host");
        check(Boolean.TRUE.equals(selected.invoke(handler, search, headers)), "shared package preserves XHS body rule");
        check(host == main.onPackageLoaded(true, "com.other", "com.other"), "resolved identity never changes");

        HostIdentity.Resolver beforeFirst = new HostIdentity.Resolver("custom-process-name");
        check(beforeFirst.onPackageLoaded(false, "com.shared", "com.shared") == null,
                "shared package cannot claim an unresolved host");
        HostIdentity custom = beforeFirst.onPackageLoaded(true, "com.xingin.xhs", "callback.alias");
        check("com.xingin.xhs".equals(custom.packageName), "first application info wins over callback alias");
        check("custom-process-name".equals(custom.processName), "custom process name retained separately");

        HostIdentity child = new HostIdentity.Resolver("com.xingin.xhs:push")
                .onPackageLoaded(true, "com.xingin.xhs", "com.xingin.xhs");
        check(child.isXhs() && "com.xingin.xhs".equals(child.packageName), "child process uses application package");
        HostIdentity.Resolver fixtureResolver = new HostIdentity.Resolver("com.crawler.hookfixture");
        HostIdentity fixture = fixtureResolver.onPackageLoaded(true, null, "com.crawler.hookfixture");
        check("com.crawler.hookfixture".equals(fixture.envelope("req").getString("app")),
                "missing application info falls back to first callback package");
        check(fixture == fixtureResolver.onPackageLoaded(false, "com.xingin.xhs", "com.xingin.xhs"),
                "independent fixture process identity remains stable");
        Object fixtureHandler = Proxy.getInvocationHandler(
                MirrorInterceptor.create(HostIdentityRegression.class.getClassLoader(), fixture));
        check(Boolean.FALSE.equals(selected.invoke(fixtureHandler, search, headers)),
                "XHS-specific body allowance never applies to fixture host");
        check(Boolean.FALSE.equals(selected.invoke(handler, search,
                new JSONObject().put("Content-Type", "text/html"))), "only JSON gets the selected body allowance");
        check(Boolean.FALSE.equals(selected.invoke(handler,
                "https://example.invalid/api/sns/v10/search/notes/other", headers)), "path selection stays exact");
        check(Modifier.isFinal(HostIdentity.class.getDeclaredField("packageName").getModifiers()),
                "host package is immutable");
        check(Modifier.isFinal(MirrorInterceptor.class.getDeclaredField("host").getModifiers()),
                "each interceptor captures immutable host identity");
        System.out.println("Host identity regression: " + checks + " checks passed");
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
}
