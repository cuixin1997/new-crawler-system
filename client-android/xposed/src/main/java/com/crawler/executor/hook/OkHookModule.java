package com.crawler.executor.hook;

import android.util.Log;
import android.os.Process;
import org.json.JSONObject;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 爬虫执行器 HOOK 伴生模块入口（libxposed API 102，LSPosed≥2.0 / Vector 兼容）。
 *
 * 作用域内每个 App 进程加载时：hook okhttp3.OkHttpClient$Builder.build()，
 * 在 build 前把 {@link MirrorInterceptor} 反射塞进 Builder 的拦截器列表——此后该 App
 * 按已缓存/同步的脚本规则镜像 OkHttp3/4 请求/响应到执行器回环通道（127.0.0.1:9517）。
 *
 * 目标 App 不用 OkHttp（或被混淆改名）时静默跳过：基于类名/字段名的 hook 对混淆
 * 目标天然失效，这是本方案的固有限制（README 已注明）。
 */
public class OkHookModule extends XposedModule {

    private static final String TAG = "CxHook";
    private static final AtomicBoolean SYNC_STARTED = new AtomicBoolean(false);

    private volatile HostIdentity.Resolver hostResolver;
    private final Set<Method> hookedMethods = new HashSet<>();
    private final HookRules rules = new HookRules();
    private volatile RequestCounter requestCounter;

    public OkHookModule() {
        // v102：框架自动 attachFramework，初始化放到 onModuleLoaded
    }

    @Override
    public synchronized void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        if (hostResolver == null && !param.isSystemServer()) {
            hostResolver = new HostIdentity.Resolver(param.getProcessName());
        }
        Log.i(TAG, "模块加载：" + param.getProcessName());
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        HostIdentity.Resolver resolver = hostResolver;
        if (resolver == null) return;
        android.content.pm.ApplicationInfo info = param.getApplicationInfo();
        final HostIdentity host = resolver.onPackageLoaded(param.isFirstPackage(),
                info == null ? null : info.packageName, param.getPackageName());
        if (host == null || host.packageName.equals("android")
                || host.packageName.startsWith("android.") || host.packageName.startsWith("com.android.")) {
            return;
        }
        if (info != null && host.packageName.equals(info.packageName) && info.dataDir != null) {
            rules.restore(info.dataDir, host.packageName);
            if (requestCounter == null) requestCounter = new RequestCounter(info.dataDir, host, rules);
        }
        try {
            Class<?> builder = param.getDefaultClassLoader().loadClass("okhttp3.OkHttpClient$Builder");
            Method build = builder.getDeclaredMethod("build");
            synchronized (hookedMethods) {
                // Shared packages can expose the same OkHttp class through the same loader.
                if (hookedMethods.contains(build)) return;
                hook(build).intercept(chain -> {
                    try {
                        Object b = chain.getThisObject();
                        Field f = findField(b.getClass(), "interceptors");
                        f.setAccessible(true);
                        @SuppressWarnings("unchecked")
                        List<Object> interceptors = (List<Object>) f.get(b);
                        boolean exists = false;
                        for (Object o : interceptors) {
                            if (o != null && Proxy.isProxyClass(o.getClass())
                                    && Proxy.getInvocationHandler(o) instanceof MirrorInterceptor) {
                                exists = true;
                                break;
                            }
                        }
                        if (!exists) interceptors.add(MirrorInterceptor.create(b.getClass().getClassLoader(), host, rules));
                        RequestCounter counter = requestCounter;
                        if (counter != null) {
                            Field network = findField(b.getClass(), "networkInterceptors");
                            network.setAccessible(true);
                            @SuppressWarnings("unchecked")
                            List<Object> networkInterceptors = (List<Object>) network.get(b);
                            boolean counted = false;
                            for (Object interceptor : networkInterceptors) if (RequestCounter.owns(interceptor)) counted = true;
                            if (!counted) networkInterceptors.add(0, counter.interceptor(b.getClass().getClassLoader()));
                        }
                    } catch (Throwable t) {
                        Log.d(TAG, "inject failed: " + t.getClass().getSimpleName());
                    }
                    return chain.proceed();
                });
                hookedMethods.add(build);
            }
            Log.i(TAG, "OkHttp3 镜像已挂载：" + host.packageName + " (" + host.processName + ")");
            log(4, TAG, "OkHttp3 镜像已挂载：" + host.packageName);
            startSync(host);
        } catch (Throwable t) {
            // 不用 OkHttp3（或已混淆）的 App：静默跳过
            Log.d(TAG, "skip callback=" + param.getPackageName() + ", host=" + host.packageName + ": " + t.getClass().getSimpleName());
        }
    }

    /** Mount confirmation and live configuration run independently of all target request/UI threads. */
    private void startSync(final HostIdentity host) {
        if (!SYNC_STARTED.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    JSONObject request = host.envelope("sync").put("process", host.processName)
                            .put("pid", Process.myPid()).put("mounted", true)
                            .put("ruleVersion", rules.current().version).put("dropped", MirrorInterceptor.dropped());
                    RequestCounter counter = requestCounter;
                    if (counter != null) { counter.flush(); counter.addStatus(request); }
                    byte[] response = HookTransport.post(request.toString().getBytes(StandardCharsets.UTF_8),
                            HookRules.MAX_CONFIG_BYTES);
                    JSONObject configuration = new JSONObject(new String(response, StandardCharsets.UTF_8));
                    rules.apply(configuration);
                    if (counter != null) counter.configure(configuration.optJSONObject("counter"));
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "CxHook-sync");
        t.setDaemon(true);
        t.start();
    }

    private static Field findField(Class<?> clazz, String name) throws NoSuchFieldException {
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name);
    }
}
