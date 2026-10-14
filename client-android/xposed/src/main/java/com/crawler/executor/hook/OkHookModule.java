package com.crawler.executor.hook;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import io.github.libxposed.api.annotations.BeforeInvocation;
import io.github.libxposed.api.annotations.XposedHooker;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 爬虫执行器 HOOK 伴生模块入口（libxposed v100 API，LSPosed 兼容）。
 *
 * 作用域内每个 App 进程加载时：hook okhttp3.OkHttpClient$Builder.build()，
 * build 前把 {@link MirrorInterceptor} 反射塞进 Builder 的拦截器列表——此后该 App
 * 所有 OkHttp3/4 请求/响应都会被镜像 POST 到执行器回环通道（127.0.0.1:9517）。
 *
 * 目标 App 不用 OkHttp（或被混淆改名）时静默跳过：基于类名/字段名的 hook 对混淆
 * 目标天然失效，这是本方案的固有限制（文档已注明）。
 */
public class OkHookModule extends XposedModule {

    private static final String TAG = "CxHook";
    private static final AtomicBoolean PING_STARTED = new AtomicBoolean(false);

    /** 当前注入的宿主包名（镜像流量带上，供脚本区分来源） */
    static volatile String hostPackage = "";

    public OkHookModule(XposedInterface base, XposedModuleInterface.ModuleLoadedParam param) {
        super(base, param);
        hostPackage = param.getProcessName();
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        hostPackage = param.getPackageName();
        if (hostPackage.startsWith("android.") || hostPackage.startsWith("com.android.")) {
            return;
        }
        try {
            Class<?> builder = param.getClassLoader().loadClass("okhttp3.OkHttpClient$Builder");
            Method build = builder.getDeclaredMethod("build");
            hook(build, MirrorHooker.class);
            log("[CxHook] OkHttp3 镜像已挂载：" + hostPackage);
            startPing();
        } catch (Throwable t) {
            // 不用 OkHttp3（或已混淆）的 App：静默跳过
            Log.d(TAG, "skip " + hostPackage + ": " + t);
        }
    }

    /** 周期性向执行器报活：执行器状态页据此展示「最近活跃目标」 */
    private static void startPing() {
        if (!PING_STARTED.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    MirrorInterceptor.post(
                            ("{\"type\":\"ping\",\"app\":\"" + hostPackage + "\"}").getBytes(StandardCharsets.UTF_8));
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "CxHook-ping");
        t.setDaemon(true);
        t.start();
    }

    /** build() 前 hooker：把镜像拦截器注入 Builder（幂等，可多次 build） */
    @XposedHooker
    public static class MirrorHooker implements XposedInterface.Hooker {

        @BeforeInvocation
        public static MirrorHooker beforeInvocation(XposedInterface.BeforeHookCallback callback) {
            try {
                Object builder = callback.getThisObject();
                Field f = findField(builder.getClass(), "interceptors");
                f.setAccessible(true);
                @SuppressWarnings("unchecked")
                List<Object> interceptors = (List<Object>) f.get(builder);
                boolean exists = false;
                for (Object o : interceptors) {
                    if (o instanceof MirrorInterceptor) {
                        exists = true;
                        break;
                    }
                }
                if (!exists) interceptors.add(new MirrorInterceptor());
            } catch (Throwable t) {
                Log.d(TAG, "inject failed: " + t);
            }
            return null;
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
}
