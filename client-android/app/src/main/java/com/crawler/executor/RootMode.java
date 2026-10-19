package com.crawler.executor;

import android.content.Context;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/** One startup decision per app process. This is deliberately not persisted as a permission fact. */
final class RootMode {
    private static final AtomicBoolean STARTED = new AtomicBoolean();
    private static final AtomicBoolean LOGGED = new AtomicBoolean();
    private static final CountDownLatch READY = new CountDownLatch(1);
    private static final Object LOCK = new Object();
    private static volatile NativeCommandRunner.Result state = new NativeCommandRunner.Result(
            false, "ROOT_NOT_CHECKED", "应用启动 ROOT 状态尚未检查");

    private RootMode() { }

    static void start(Context context) {
        if (!STARTED.compareAndSet(false, true)) return;
        if (state.success) {
            READY.countDown();
            logOnce();
            return;
        }
        Context app = context.getApplicationContext();
        Thread worker = new Thread(() -> {
            NativeCommandRunner.Result result;
            try {
                result = new NativeCommandRunner(app, () -> true)
                        .probeRoot(System.nanoTime() + 20_000_000_000L);
            } catch (RuntimeException failure) {
                result = new NativeCommandRunner.Result(false, "ROOT_CHECK_FAILED", "ROOT 检查失败，使用普通启动模式");
            }
            synchronized (LOCK) {
                // An actual successful ROOT operation is stronger than a late failed probe.
                if (!state.success) state = result;
            }
            READY.countDown();
            logOnce();
        }, "startup-root-mode");
        worker.setDaemon(true);
        try { worker.start(); }
        catch (RuntimeException failure) {
            synchronized (LOCK) {
                if (!state.success) state = new NativeCommandRunner.Result(
                        false, "ROOT_CHECK_FAILED", "ROOT 检查无法启动，使用普通启动模式");
            }
            READY.countDown();
            logOnce();
        }
    }

    static void awaitReady(Context context) throws InterruptedException {
        start(context);
        READY.await();
    }

    static NativeCommandRunner.Result current() { return state; }

    static void rootGranted() {
        synchronized (LOCK) {
            state = new NativeCommandRunner.Result(true, "ROOT_AVAILABLE", "应用已取得 ROOT，使用 ROOT 启动模式");
        }
        READY.countDown();
        logOnce();
    }

    private static void logOnce() {
        if (LOGGED.compareAndSet(false, true)) {
            ExecutorState.INSTANCE.log("应用启动模式：" + (state.success ? "ROOT" : "普通"));
        }
    }
}
