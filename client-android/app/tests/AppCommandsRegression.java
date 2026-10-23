package com.crawler.executor;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import org.json.JSONObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exercises production command code, including cancellation inside the ROOT wait. */
public final class AppCommandsRegression {
    static final String TARGET = "com.example.target";
    static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static JSONObject json(String value) { return new JSONObject(value); }
    static final class Packages extends PackageManager {
        final Map<String, ApplicationInfo> apps = new HashMap<>();
        boolean launchable = true;
        ApplicationInfo add(String pkg, int uid, int flags) {
            ApplicationInfo info = new ApplicationInfo(); info.uid = uid; info.flags = flags; apps.put(pkg, info); return info;
        }
        public ApplicationInfo getApplicationInfo(String pkg, int flags) throws NameNotFoundException {
            if (!apps.containsKey(pkg)) throw new NameNotFoundException();
            return apps.get(pkg);
        }
        public PackageInfo getPackageInfo(String pkg, int flags) throws NameNotFoundException {
            getApplicationInfo(pkg, flags); return new PackageInfo();
        }
        public Intent getLaunchIntentForPackage(String pkg) {
            return launchable && apps.containsKey(pkg) ? new Intent(Intent.ACTION_MAIN).setPackage(pkg)
                .setComponent(new android.content.ComponentName(pkg, pkg + ".Launcher"))
                .addCategory(Intent.CATEGORY_LAUNCHER) : null;
        }
    }
    static final class AppContext extends Context {
        final File files;
        final Packages packages = new Packages();
        int starts;
        Intent lastIntent;
        AppContext(File files) { this.files = files; files.mkdirs(); }
        public File getFilesDir() { return files; }
        public PackageManager getPackageManager() { return packages; }
        public String getPackageName() { return "com.crawler.executor"; }
        public void startActivity(Intent intent) { starts++; lastIntent = intent; }
    }
    static final class StopRunner extends NativeCommandRunner {
        final AppContext context;
        int calls;
        StopRunner(AppContext context, AtomicBoolean active) { super(context, active::get); this.context = context; }
        @Override Result probeRoot(long deadline) { throw new AssertionError("launch must read cached ROOT mode, never probe"); }
        @Override Result forceStop(String pkg, int user, long deadline) {
            calls++; require(user == android.os.Process.myUid() / 100000, "wrong user");
            context.packages.apps.get(pkg).flags |= ApplicationInfo.FLAG_STOPPED;
            return new Result(true, "STOP_REQUESTED", "requested");
        }
    }
    static final class LaunchRunner extends NativeCommandRunner {
        final AppContext context;
        Result probeResult = new Result(true, "ROOT_AVAILABLE", "available");
        Result launchResult = new Result(true, "LAUNCH_REQUESTED", "requested");
        int probes, modeReads, starts, stops;
        long startDeadline, stopDeadline;
        boolean reveal = true;
        Runnable onMode, onStart, onStop;
        Intent lastIntent;
        LaunchRunner(AppContext context, AtomicBoolean active) { super(context, active::get); this.context = context; }
        @Override Result probeRoot(long deadline) {
            probes++;
            throw new AssertionError("launch must not perform a ROOT probe");
        }
        Result cachedRootMode() {
            modeReads++;
            if (onMode != null) onMode.run();
            return probeResult;
        }
        @Override Result startActivity(Intent intent, int user, long deadline) {
            starts++; lastIntent = intent; startDeadline = deadline;
            require(user == android.os.Process.myUid() / 100000, "root launch wrong Android user");
            if (onStart != null) onStart.run();
            AccessibilityBridge service = AccessibilityBridge.instance;
            if (launchResult.success && reveal && service != null) service.foreground = TARGET;
            return launchResult;
        }
        @Override Result forceStop(String pkg, int user, long deadline) {
            stops++; stopDeadline = deadline;
            if (onStop != null) onStop.run();
            context.packages.apps.get(pkg).flags |= ApplicationInfo.FLAG_STOPPED;
            return new Result(true, "STOP_REQUESTED", "requested");
        }
    }
    static final class WaitingProcess extends Process {
        final InputStream output;
        boolean destroyed;
        WaitingProcess(int outputBytes) { output = new ByteArrayInputStream(new byte[outputBytes]); }
        public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        public InputStream getInputStream() { return output; }
        public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        public int waitFor() { return 0; }
        public int exitValue() { if (!destroyed) throw new IllegalThreadStateException(); return 1; }
        public void destroy() { destroyed = true; }
    }
    static final class CompletedProcess extends Process {
        final InputStream output;
        final int exit;
        boolean destroyed;
        CompletedProcess(int exit, String output) {
            this.exit = exit;
            this.output = new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8));
        }
        public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        public InputStream getInputStream() { return output; }
        public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        public int waitFor() { return exit; }
        public int exitValue() { return exit; }
        public void destroy() { destroyed = true; }
    }

    public static void main(String[] args) throws Exception {
        AppContext context = new AppContext(new File(args[0]));
        context.packages.add(TARGET, 10123, 0);
        context.packages.add("com.crawler.executor", 10111, 0);
        context.packages.add("com.crawler.executor.hook", 10222, 0);
        context.packages.add("com.vendor.system", 10333, ApplicationInfo.FLAG_SYSTEM);
        context.packages.add("com.vendor.updated", 10334, ApplicationInfo.FLAG_UPDATED_SYSTEM_APP);
        context.packages.add("com.vendor.shared", 1000, 0);
        context.packages.add("com.vendor.otheruser", 110123, 0);
        AtomicBoolean active = new AtomicBoolean(true);
        StopRunner runner = new StopRunner(context, active);
        List<String> logs = new ArrayList<>();
        AppCommands commands = new AppCommands(context, active::get, logs::add, null, runner);
        require(commands.isInstalled(TARGET), "installed missing");
        require(!json(commands.appInfo("com.example.absent")).getBoolean("installed"), "missing is normal query");
        require(json(commands.appInfo(TARGET)).getLong("versionCode") == 4294967297L, "version truncated");
        try { commands.openApp("com.example;touch /tmp/bad"); throw new AssertionError("shell package accepted"); }
        catch (IllegalArgumentException expected) { }
        try { commands.openApp(TARGET, 121); throw new AssertionError("unbounded timeout accepted"); }
        catch (IllegalArgumentException expected) { }
        for (String pkg : Arrays.asList("com.crawler.executor", "com.crawler.executor.hook", "com.vendor.system",
                "com.vendor.updated", "com.vendor.shared", "com.vendor.otheruser")) {
            require("PROTECTED_APP".equals(json(commands.stopApp(pkg)).getString("code")), "protected stop allowed: " + pkg);
        }
        require(runner.calls == 0, "protected stop reached root");
        AccessibilityBridge.instance = null;
        JSONObject requested = json(commands.openApp(TARGET));
        require(requested.getBoolean("ok") && requested.getBoolean("requestAccepted")
                && !requested.getBoolean("foregroundConfirmed") && "REQUESTED".equals(requested.getString("code")), "unconfirmed launch overclaimed");
        String link = "xhsdiscover://item/abc123?from=script";
        JSONObject urlRequested = json(commands.openUrl(TARGET, link));
        require(urlRequested.getBoolean("requestAccepted") && !urlRequested.getBoolean("foregroundConfirmed")
                && !urlRequested.getBoolean("businessPageConfirmed"), "URL request overclaimed navigation");
        require(TARGET.equals(context.lastIntent.packageName) && link.equals(context.lastIntent.data.toString())
                && Intent.ACTION_VIEW.equals(context.lastIntent.action), "URL wasn't explicitly scoped to package");
        int startsBeforeInvalid = context.starts;
        for (String invalid : Arrays.asList("file:///sdcard/data", "content://secret/data", "intent://item/#Intent;end",
                "javascript:alert(1)", "data:text/html,hello", "tel:12345", "https://user:password@example.com/path",
                "myapp://user%40host/path", "https:///missing-host", "https://example.com/\nnext",
                "https://example.com/%0Anext", "relative/path", "https://example.com/%7fnext")) {
            try { commands.openUrl(TARGET, invalid); throw new AssertionError("unsafe URL accepted"); }
            catch (IllegalArgumentException expected) { require(!expected.getMessage().contains(invalid), "URL leaked in error"); }
        }
        require(context.starts == startsBeforeInvalid, "invalid URL reached activity launch");
        require("NOT_INSTALLED".equals(json(commands.openUrl("com.example.missing", "https://example.com/item")).getString("code")), "URL skipped package check");
        AccessibilityBridge service = new AccessibilityBridge();
        AccessibilityBridge.instance = service;
        JSONObject opened = json(commands.openApp(TARGET));
        require("OPENED".equals(opened.getString("code")) && opened.getBoolean("foregroundConfirmed"), "foreground not checked");
        JSONObject urlOpened = json(commands.openUrl(TARGET, "https://example.com/item/abc123"));
        require(urlOpened.getBoolean("foregroundConfirmed") && !urlOpened.getBoolean("businessPageConfirmed")
                && TARGET.equals(service.lastIntent.packageName), "URL confused foreground with business page");
        JSONObject stopped = json(commands.stopApp(TARGET));
        require(stopped.getBoolean("stoppedConfirmed") && "packageStoppedFlag".equals(stopped.getString("evidence")), "stop evidence missing");
        require(HookRegistry.INSTANCE.invalidations == 1, "stop retained dead process hook acknowledgement");
        require(json(commands.restartApp(TARGET)).getBoolean("ok"), "restart failed");
        require(runner.calls == 2, "restart didn't stop once");
        require(HookRegistry.INSTANCE.invalidations == 2, "restart retained dead process hook acknowledgement");
        context.packages.launchable = false;
        int stopsBefore = runner.calls;
        JSONObject cannotRestart = json(commands.restartApp(TARGET));
        require(!cannotRestart.getBoolean("ok") && "NO_LAUNCHER".equals(cannotRestart.getString("code")), "restart accepted missing launcher");
        require(runner.calls == stopsBefore, "restart stopped application before discovering missing launcher");
        context.packages.launchable = true;
        service.foreground = "com.example.other";
        service.reveal = false;
        JSONObject blocked = json(commands.openApp(TARGET, 1));
        require("FOREGROUND_TIMEOUT".equals(blocked.getString("code")) && !blocked.getBoolean("ok"), "silent background block claimed success");
        service.reveal = true;
        HookReceiver.INSTANCE.started = true;
        HookRegistry.INSTANCE.ready = true;
        AppCommands hooked = new AppCommands(context, active::get, logs::add, TARGET, runner);
        require(json(hooked.openApp(TARGET)).getBoolean("hookReady"), "hook readiness missing");
        HookRegistry.INSTANCE.ready = false;
        require("HOOK_NOT_READY".equals(json(hooked.openApp(TARGET, 1)).getString("code")), "hook bypassed");
        require("HOOK_NOT_READY".equals(json(hooked.openUrl(TARGET, link, 1)).getString("code")), "URL bypassed hook readiness");
        active.set(false);
        try { commands.stopApp(TARGET); throw new AssertionError("cached commands survived expiry"); }
        catch (CancellationException expected) { }
        active.set(true);
        android.os.Looper.main = true;
        try { commands.openApp(TARGET); throw new AssertionError("blocking on UI thread"); }
        catch (IllegalStateException expected) { }
        android.os.Looper.main = false;
        for (String line : logs) require(!line.contains("su ") && !line.contains("token")
                && !line.contains("://") && !line.contains("abc123"), "sensitive logging");
        rootLifecycle(context, active);
        rootFirstLaunch(context, active, logs);
        rootLaunchLifecycle(context, active);
        coldStartPreparation(context, active);
        shellGuards(context.files);
        System.out.println("AppCommands regression passed: cached ROOT mode without launch probes, intent URI/guards, launch evidence, hook gate, protected packages, current user, cancellation and shared deadlines");
    }

    static void coldStartPreparation(AppContext context, AtomicBoolean active) throws Exception {
        active.set(true);
        AtomicBoolean meterReady = new AtomicBoolean(false);
        AtomicBoolean hardDenied = new AtomicBoolean(false);
        LaunchRunner runner = new LaunchRunner(context, active);
        AccessibilityBridge.instance = new AccessibilityBridge();
        HookReceiver.INSTANCE.started = true;
        HookRegistry.INSTANCE.ready = false;
        AppCommands.LaunchPreparation preparation = new AppCommands.LaunchPreparation() {
            public boolean allowed() {
                if (hardDenied.get()) throw new IllegalStateException("known quota/loss restriction");
                return active.get();
            }
            public boolean ready() { allowed(); return meterReady.get(); }
        };
        AppCommands commands = new AppCommands(context, () -> {
            if (!meterReady.get()) throw new IllegalStateException("meter not ready for ordinary actions");
            return active.get();
        }, line -> {}, TARGET, runner, runner::cachedRootMode, preparation);
        Thread sync = new Thread(() -> {
            try {
                Thread.sleep(150); HookRegistry.INSTANCE.ready = true;
                Thread.sleep(200); meterReady.set(true);
            } catch (InterruptedException failure) { throw new RuntimeException(failure); }
        });
        sync.start();
        long started = System.nanoTime();
        require(json(commands.openApp(TARGET, 2)).getBoolean("ok"), "cold launch failed during transient meter sync");
        sync.join();
        require(System.nanoTime() - started >= 300_000_000L && runner.starts == 1, "cold launch returned before reliable meter or repeated dispatch");
        meterReady.set(false);
        int starts = runner.starts;
        try { commands.openUrl(TARGET, "xhsdiscover://item/abc"); throw new AssertionError("ordinary deeplink bypassed meter"); }
        catch (IllegalStateException expected) {}
        try { commands.openApp("com.example.other"); throw new AssertionError("other package used target preparation"); }
        catch (IllegalStateException expected) {}
        require(runner.starts == starts, "non-target action dispatched during unready meter");
        JSONObject timeout = json(commands.openApp(TARGET, 1));
        require(!timeout.getBoolean("ok") && "COUNTER_NOT_READY".equals(timeout.getString("code")), "meter never synchronized but launch claimed success");
        hardDenied.set(true); starts = runner.starts;
        try { commands.openApp(TARGET); throw new AssertionError("known restriction bypassed"); }
        catch (IllegalStateException expected) {}
        require(runner.starts == starts, "hard restriction reached launch");
        hardDenied.set(false);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Throwable> parallelFailure = new java.util.concurrent.atomic.AtomicReference<>();
        runner.onStart = entered::countDown;
        Thread preparingWorker = new Thread(() -> {
            try { require(json(commands.openApp(TARGET, 2)).getBoolean("ok"), "parallel preparation failed"); }
            catch (Throwable failure) { parallelFailure.set(failure); }
        });
        preparingWorker.start();
        require(entered.await(1, TimeUnit.SECONDS), "parallel preparation did not dispatch");
        try { commands.appInfo(TARGET); throw new AssertionError("launch preparation leaked to another thread"); }
        catch (IllegalStateException expected) {}
        meterReady.set(true); preparingWorker.join(2000);
        require(!preparingWorker.isAlive() && parallelFailure.get() == null, "parallel preparation never completed");
        runner.onStart = null; meterReady.set(false);
        Thread cancel = new Thread(() -> { try {Thread.sleep(150);active.set(false);} catch (InterruptedException ignored) {} });
        cancel.start();
        try { commands.openApp(TARGET, 2); throw new AssertionError("cold-start cancellation ignored"); }
        catch (CancellationException expected) {} finally {cancel.join();active.set(true);}
        try { commands.appInfo(TARGET); throw new AssertionError("preparation state leaked after cancellation"); }
        catch (IllegalStateException expected) {}
        meterReady.set(true);
        require(json(commands.appInfo(TARGET)).getBoolean("ok"), "normal action guard did not recover");
    }

    static void rootLifecycle(AppContext context, AtomicBoolean active) throws Exception {
        File guards = new File(context.files, "test-guards");
        WaitingProcess timeoutProcess = new WaitingProcess(1024 * 1024);
        String[] script = {null};
        NativeCommandRunner timeout = new NativeCommandRunner(guards, active::get, command -> { script[0] = command; return timeoutProcess; });
        long began = System.nanoTime();
        NativeCommandRunner.Result timed = timeout.forceStop(TARGET, 0, began + 500_000_000L);
        require("COMMAND_TIMEOUT".equals(timed.code) && timeoutProcess.destroyed, "ROOT timeout leaked process");
        require(System.nanoTime() - began < 2_000_000_000L, "ROOT wait blocked");
        require(guards.list().length == 0, "expired authorization guard retained");
        require(script[0].contains("am force-stop --user 0 '" + TARGET + "'") && script[0].contains("exit 12")
                && script[0].contains("exit 14"), "root command not guarded");
        WaitingProcess cancelledProcess = new WaitingProcess(0);
        NativeCommandRunner cancellation = new NativeCommandRunner(guards, active::get, command -> {
            File[] pending = guards.listFiles();
            require(pending != null && pending.length == 1 && pending[0].length() == 32, "guard missing before su");
            active.set(false);
            return cancelledProcess;
        });
        try { cancellation.forceStop(TARGET, 0, System.nanoTime() + 5_000_000_000L); throw new AssertionError("ROOT ignored cancellation"); }
        catch (CancellationException expected) { }
        finally { active.set(true); }
        require(cancelledProcess.destroyed && guards.list().length == 0, "cancellation didn't revoke late su grant");
        // The shell guard includes only a fixed command and safely quotes private storage paths.
        String quoted = NativeCommandRunner.stopScript(TARGET, 2, new File("/private/it's here/guard"), "a".repeat(32), 42);
        require(quoted.contains("'\\''") && quoted.contains("--user 2"), "guard path quoting failed");
        android.os.Build.VERSION.SDK_INT = 24;
        NativeCommandRunner legacy = new NativeCommandRunner(guards, active::get, command -> new WaitingProcess(0));
        require("COMMAND_TIMEOUT".equals(legacy.forceStop(TARGET, 0, System.nanoTime() + 20_000_000L).code), "API24 timeout path failed");
        android.os.Build.VERSION.SDK_INT = 35;
    }

    static void rootFirstLaunch(AppContext original, AtomicBoolean active, List<String> logs) throws Exception {
        AppContext context = new AppContext(new File(original.files, "root-launch-controller"));
        context.packages.add(TARGET, 10123, 0);
        AccessibilityBridge service = new AccessibilityBridge();
        AccessibilityBridge.instance = service;
        LaunchRunner root = new LaunchRunner(context, active);
        AppCommands commands = new AppCommands(context, active::get, logs::add, null, root, root::cachedRootMode);
        JSONObject opened = json(commands.openApp(TARGET, 4));
        require(opened.getBoolean("ok") && opened.getBoolean("foregroundConfirmed")
                && "ROOT".equals(opened.getString("launchMethod")), "available ROOT not preferred");
        require(!opened.has("rootFallbackReason") && root.starts == 1 && root.probes == 0 && root.modeReads >= 1
                && context.starts == 0 && service.starts == 0, "ROOT launch also sent an Intent");
        require(TARGET.equals(root.lastIntent.packageName) && root.lastIntent.component != null
                && root.lastIntent.categories.contains(Intent.CATEGORY_LAUNCHER)
                && (root.lastIntent.flags & Intent.FLAG_ACTIVITY_NEW_TASK) != 0
                && (root.lastIntent.flags & Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED) != 0,
                "ROOT path lost launcher component/category/package/flags");
        String link = "xhsdiscover://item/root-link?from=script";
        JSONObject url = json(commands.openUrl(TARGET, link, 4));
        require("ROOT".equals(url.getString("launchMethod")) && url.getBoolean("foregroundConfirmed")
                && !url.getBoolean("businessPageConfirmed") && link.equals(root.lastIntent.data.toString())
                && TARGET.equals(root.lastIntent.packageName) && Intent.ACTION_VIEW.equals(root.lastIntent.action),
                "ROOT URL launch lost data/scoping or overclaimed business navigation");
        commands.openApp(TARGET, 120);
        for (int i = 0; i < 3; i++) {
            require(json(commands.openApp(TARGET, 4)).getBoolean("ok"), "repeated cached-root open failed");
            require(json(commands.openUrl(TARGET, link, 4)).getBoolean("ok"), "repeated cached-root URL failed");
            require(json(commands.restartApp(TARGET, 4)).getBoolean("ok"), "repeated cached-root restart failed");
        }
        require(root.probes == 0 && root.modeReads >= 12 && root.stops == 3,
                "repeated open/open_url/restart performed another ROOT probe");

        AccessibilityBridge.instance = null;
        JSONObject unconfirmed = json(commands.openApp(TARGET, 4));
        require("ROOT".equals(unconfirmed.getString("launchMethod")) && "REQUESTED".equals(unconfirmed.getString("code"))
                && !unconfirmed.getBoolean("foregroundConfirmed"), "ROOT exit status claimed foreground without accessibility");
        AccessibilityBridge.instance = service;
        for (String reason : Arrays.asList("ROOT_NOT_CHECKED", "ROOT_DENIED", "ROOT_UNAVAILABLE", "ROOT_CHECK_TIMEOUT")) {
            LaunchRunner unavailable = new LaunchRunner(context, active);
            unavailable.probeResult = new NativeCommandRunner.Result(false, reason, "cached ROOT mode unavailable");
            int serviceStarts = service.starts;
            AppCommands fallback = new AppCommands(context, active::get, logs::add, null, unavailable, unavailable::cachedRootMode);
            JSONObject result = json(fallback.openApp(TARGET, 4));
            require(result.getBoolean("ok") && "INTENT".equals(result.getString("launchMethod"))
                    && reason.equals(result.getString("rootFallbackReason")), "cached non-root mode did not use Intent: " + reason);
            require(unavailable.probes == 0 && unavailable.modeReads >= 1 && unavailable.starts == 0 && service.starts == serviceStarts + 1,
                    "cached Intent path probed ROOT or launched twice");
            JSONObject fallbackUrl = json(fallback.openUrl(TARGET, link, 4));
            require("INTENT".equals(fallbackUrl.getString("launchMethod")) && reason.equals(fallbackUrl.getString("rootFallbackReason"))
                    && link.equals(service.lastIntent.data.toString()) && !fallbackUrl.getBoolean("businessPageConfirmed"),
                    "URL probe fallback lost URI or navigation semantics");
            require(unavailable.probes == 0 && unavailable.modeReads >= 2, "cached URL path performed a ROOT probe");
        }

        for (String failureCode : Arrays.asList("ROOT_DENIED", "ROOT_UNAVAILABLE", "LAUNCH_FAILED", "LAUNCH_UNCONFIRMED", "COMMAND_TIMEOUT")) {
            LaunchRunner failed = new LaunchRunner(context, active);
            failed.launchResult = new NativeCommandRunner.Result(false, failureCode, "ROOT launch did not complete");
            int serviceStarts = service.starts, contextStarts = context.starts;
            JSONObject result = json(new AppCommands(context, active::get, logs::add, null, failed, failed::cachedRootMode).openApp(TARGET, 4));
            require(!result.getBoolean("ok") && failureCode.equals(result.getString("code"))
                    && "ROOT".equals(result.getString("launchMethod")) && !result.has("rootFallbackReason"),
                    "ROOT start failure was hidden: " + failureCode);
            require(failed.starts == 1 && service.starts == serviceStarts && context.starts == contextStarts,
                    "ROOT start failure sent a duplicate Intent: " + failureCode);
        }

        LaunchRunner cancelledProbe = new LaunchRunner(context, active);
        cancelledProbe.probeResult = new NativeCommandRunner.Result(false, "ROOT_DENIED", "denied");
        cancelledProbe.onMode = () -> active.set(false);
        int startsBeforeCancellation = service.starts + context.starts;
        try {
            new AppCommands(context, active::get, logs::add, null, cancelledProbe, cancelledProbe::cachedRootMode).openApp(TARGET, 4);
            throw new AssertionError("cached mode read ignored cancellation");
        } catch (CancellationException expected) { } finally { active.set(true); }
        require(cancelledProbe.starts == 0 && service.starts + context.starts == startsBeforeCancellation,
                "cancelled probe launched an activity");
        LaunchRunner throwingProbe = new LaunchRunner(context, active);
        throwingProbe.onMode = () -> { throw new CancellationException("cancelled while reading cached mode"); };
        try {
            new AppCommands(context, active::get, logs::add, null, throwingProbe, throwingProbe::cachedRootMode).openApp(TARGET, 4);
            throw new AssertionError("cached mode cancellation exception fell back");
        } catch (CancellationException expected) { }
        require(throwingProbe.starts == 0 && service.starts + context.starts == startsBeforeCancellation,
                "cancelled probe exception launched an activity");
        LaunchRunner cancelledStart = new LaunchRunner(context, active);
        cancelledStart.onStart = () -> active.set(false);
        try {
            new AppCommands(context, active::get, logs::add, null, cancelledStart, cancelledStart::cachedRootMode).openApp(TARGET, 4);
            throw new AssertionError("ROOT start ignored task expiry");
        } catch (CancellationException expected) { } finally { active.set(true); }
        require(cancelledStart.starts == 1 && service.starts + context.starts == startsBeforeCancellation,
                "cancelled ROOT start fell back");

        LaunchRunner exhausted = new LaunchRunner(context, active);
        exhausted.probeResult = new NativeCommandRunner.Result(false, "ROOT_CHECK_TIMEOUT", "timed out");
        exhausted.onMode = () -> {
            try { Thread.sleep(1100); } catch (InterruptedException interrupted) { throw new RuntimeException(interrupted); }
        };
        JSONObject late = json(new AppCommands(context, active::get, logs::add, null, exhausted, exhausted::cachedRootMode).openApp(TARGET, 1));
        require("COMMAND_TIMEOUT".equals(late.getString("code")) && exhausted.starts == 0
                && service.starts + context.starts == startsBeforeCancellation, "expired command launched through fallback");
        LaunchRunner restart = new LaunchRunner(context, active);
        restart.onStop = () -> {
            try { Thread.sleep(80); } catch (InterruptedException interrupted) { throw new RuntimeException(interrupted); }
        };
        JSONObject restarted = json(new AppCommands(context, active::get, logs::add, null, restart, restart::cachedRootMode).restartApp(TARGET, 2));
        require(restarted.getBoolean("ok") && restarted.getBoolean("stoppedConfirmed")
                && "ROOT".equals(restarted.getString("launchMethod")) && restart.stops == 1 && restart.starts == 1,
                "restart did not use ROOT launch after stop");
        require(restart.stopDeadline == restart.startDeadline,
                "restart created a fresh launch deadline");
        require(restart.probes == 0 && restart.modeReads >= 1, "restart re-probed instead of reading cached ROOT mode");

        LaunchRunner invisible = new LaunchRunner(context, active);
        invisible.reveal = false;
        service.foreground = "com.example.other";
        JSONObject blocked = json(new AppCommands(context, active::get, logs::add, null, invisible, invisible::cachedRootMode).openApp(TARGET, 1));
        require("FOREGROUND_TIMEOUT".equals(blocked.getString("code")) && !blocked.getBoolean("foregroundConfirmed")
                && "ROOT".equals(blocked.getString("launchMethod")), "ROOT am status bypassed foreground confirmation");
        HookReceiver.INSTANCE.started = true;
        HookRegistry.INSTANCE.ready = true;
        LaunchRunner rootHook = new LaunchRunner(context, active);
        AppCommands hooked = new AppCommands(context, active::get, logs::add, TARGET, rootHook, rootHook::cachedRootMode);
        require(json(hooked.openApp(TARGET, 4)).getBoolean("hookReady"), "ROOT hook readiness missing");
        HookRegistry.INSTANCE.ready = false;
        JSONObject hookMissing = json(hooked.openUrl(TARGET, link, 1));
        require("HOOK_NOT_READY".equals(hookMissing.getString("code")) && !hookMissing.getBoolean("hookReady")
                && "ROOT".equals(hookMissing.getString("launchMethod")), "ROOT URL bypassed hook confirmation");
        AccessibilityBridge.instance = null;
        for (String line : logs) require(!line.contains("su ") && !line.contains("token")
                && !line.contains("://") && !line.contains("root-link"), "ROOT launch leaked command or URI in logs");
    }

    static void rootLaunchLifecycle(AppContext context, AtomicBoolean active) throws Exception {
        File guards = new File(context.files, "test-launch-guards");
        String[] captured = {null};
        NativeCommandRunner probe = new NativeCommandRunner(guards, active::get, command -> {
            captured[0] = command; return new CompletedProcess(0, "0\n");
        });
        NativeCommandRunner.Result available = probe.probeRoot(System.nanoTime() + 1_000_000_000L);
        require(available.success && "ROOT_AVAILABLE".equals(available.code), "ROOT identity probe rejected root");
        require(captured[0].contains("id -u") && !captured[0].contains("/system/bin/am")
                && !captured[0].contains(TARGET), "ROOT availability probe performed an application action");
        NativeCommandRunner denied = new NativeCommandRunner(guards, active::get, command -> new CompletedProcess(11, ""));
        require("ROOT_DENIED".equals(denied.probeRoot(System.nanoTime() + 1_000_000_000L).code), "ROOT denied probe code missing");
        NativeCommandRunner absent = new NativeCommandRunner(guards, active::get, command -> { throw new IOException("no su"); });
        require("ROOT_UNAVAILABLE".equals(absent.probeRoot(System.nanoTime() + 1_000_000_000L).code), "missing su didn't report unavailable");
        WaitingProcess waitingProbe = new WaitingProcess(10000);
        NativeCommandRunner probeTimeout = new NativeCommandRunner(guards, active::get, command -> waitingProbe);
        require("ROOT_CHECK_TIMEOUT".equals(probeTimeout.probeRoot(System.nanoTime() + 100_000_000L).code)
                && waitingProbe.destroyed, "ROOT probe timeout leaked process");
        require(!guards.exists() || guards.list().length == 0, "ROOT probe created an action guard");
        int[] expiredStarts = {0};
        NativeCommandRunner expired = new NativeCommandRunner(guards, active::get, command -> {
            expiredStarts[0]++; return new CompletedProcess(0, "Status: ok\n");
        });
        require("ROOT_CHECK_TIMEOUT".equals(expired.probeRoot(System.nanoTime() - 1).code)
                && expiredStarts[0] == 0, "expired probe started su");

        Intent intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("example://page/item?id=1"))
            .setPackage(TARGET).setComponent(new android.content.ComponentName(TARGET, TARGET + ".Main"))
            .addCategory("example.category.TEST").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        String[] statuses = {"Status: ok\n", "Starting: Intent\nStatus: ok\r\nActivity: target\n", "Status: timeout\n",
            "Status: okay\n", "Prefix Status: ok\n", "", "Error: Activity missing\nStatus: ok\n", "Exception while starting\nStatus: ok\n"};
        for (int i = 0; i < statuses.length; i++) {
            final String output = statuses[i];
            NativeCommandRunner starter = new NativeCommandRunner(guards, active::get, command -> {
                captured[0] = command; return new CompletedProcess(0, output);
            });
            NativeCommandRunner.Result result = starter.startActivity(intent, 0, System.nanoTime() + 1_000_000_000L);
            require(result.success == (i < 2), "am output was misclassified: " + output);
            require(guards.list().length == 0, "ROOT launch retained authorization guard");
        }
        require(intent.serializationFlag == Intent.URI_INTENT_SCHEME && captured[0].contains("am start --user 0 -W")
                && captured[0].contains("component=" + TARGET + "/" + TARGET + ".Main")
                && captured[0].contains("category=example.category.TEST") && captured[0].contains("example://page/item?id=1"),
                "root activity command lost serialized intent information");
        NativeCommandRunner nonzero = new NativeCommandRunner(guards, active::get, command -> new CompletedProcess(1, "Status: ok\n"));
        require(!nonzero.startActivity(intent, 0, System.nanoTime() + 1_000_000_000L).success, "nonzero am exit accepted");
        NativeCommandRunner noStatus = new NativeCommandRunner(guards, active::get, command -> new CompletedProcess(0, "Starting only\n"));
        require("LAUNCH_UNCONFIRMED".equals(noStatus.startActivity(intent, 0, System.nanoTime() + 1_000_000_000L).code), "missing Status was accepted");
        WaitingProcess waitingStart = new WaitingProcess(1024 * 1024);
        NativeCommandRunner launchTimeout = new NativeCommandRunner(guards, active::get, command -> waitingStart);
        require("COMMAND_TIMEOUT".equals(launchTimeout.startActivity(intent, 0, System.nanoTime() + 100_000_000L).code)
                && waitingStart.destroyed && guards.list().length == 0, "ROOT launch timeout retained process/guard");
        require("COMMAND_TIMEOUT".equals(expired.startActivity(intent, 0, System.nanoTime() - 1).code)
                && expiredStarts[0] == 0, "expired activity launch started su");
        WaitingProcess cancelled = new WaitingProcess(0);
        NativeCommandRunner cancelledStarter = new NativeCommandRunner(guards, active::get, command -> {
            File[] pending = guards.listFiles();
            require(pending != null && pending.length == 1 && pending[0].length() == 32, "launch guard not live before su");
            active.set(false); return cancelled;
        });
        try {
            cancelledStarter.startActivity(intent, 0, System.nanoTime() + 1_000_000_000L);
            throw new AssertionError("ROOT activity start ignored cancellation");
        } catch (CancellationException expected) { } finally { active.set(true); }
        require(cancelled.destroyed && guards.list().length == 0, "ROOT launch cancellation didn't revoke guard");
    }

    static void shellGuards(File files) throws Exception {
        File shell = new File("C:/Program Files/Git/bin/bash.exe");
        if (!shell.isFile()) shell = new File("/bin/sh");
        if (!shell.isFile()) throw new AssertionError("Need a local POSIX shell to verify guard execution");
        File guard = new File(files, "shell-authorization.guard");
        String token = "b".repeat(32);
        java.nio.file.Files.writeString(guard.toPath(), token, StandardCharsets.US_ASCII);
        String live = NativeCommandRunner.stopScript(TARGET, 0, guard, token, System.currentTimeMillis() / 1000 + 30);
        // The local shell substitutes only Android's root identity and am entry point.
        live = live.replace("$(id -u)", "0").replace("/system/bin/am", "echo PERFORMED")
                .replace(guard.getAbsolutePath(), guard.getAbsolutePath().replace('\\', '/'));
        require(runShell(shell, live, true) == 0, "valid authorization didn't execute");
        java.nio.file.Files.writeString(guard.toPath(), "", StandardCharsets.US_ASCII);
        require(runShell(shell, live, false) == 12, "late grant executed after token revocation");
        java.nio.file.Files.writeString(guard.toPath(), token, StandardCharsets.US_ASCII);
        String expired = NativeCommandRunner.stopScript(TARGET, 0, guard, token, 1)
                .replace("$(id -u)", "0").replace("/system/bin/am", "echo PERFORMED")
                .replace(guard.getAbsolutePath(), guard.getAbsolutePath().replace('\\', '/'));
        require(runShell(shell, expired, false) == 14, "expired authorization executed");
        require(guard.delete(), "guard cleanup failed");
        require(runShell(shell, live, false) == 12, "missing authorization executed");

        java.nio.file.Files.writeString(guard.toPath(), token, StandardCharsets.US_ASCII);
        Intent intent = new Intent(Intent.ACTION_VIEW,
                android.net.Uri.parse("example://host/o'hara?literal=$(printf INJECTED)&other=`printf BACKTICK`"))
            .setPackage(TARGET).setComponent(new android.content.ComponentName(TARGET, TARGET + ".Main"))
            .addCategory("example.category.TEST").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        String uri = intent.toUri(Intent.URI_INTENT_SCHEME);
        String start = NativeCommandRunner.startScript(intent, 2, guard, token, System.currentTimeMillis() / 1000 + 30);
        require(start.contains("'" + uri.replace("'", "'\\''") + "'") && start.contains("--user 2 -W")
                && start.contains("exit 12") && start.contains("exit 14"), "intent URI wasn't quoted and guarded as one argument");
        String prefix = "fake_am() { printf 'PERFORMED\\n'; printf '%s\\n' \"$@\"; }\n";
        String simulated = prefix + start.replace("$(id -u)", "0").replace("/system/bin/am", "fake_am")
                .replace(guard.getAbsolutePath(), guard.getAbsolutePath().replace('\\', '/'));
        ShellResult launched = runShellRaw(shell, simulated);
        require(launched.exit == 0 && launched.output.endsWith(uri + "\n")
                && launched.output.startsWith("PERFORMED\nstart\n--user\n2\n-W\n"),
                "POSIX shell expanded or split the serialized Intent URI: " + launched.output);
        java.nio.file.Files.writeString(guard.toPath(), "", StandardCharsets.US_ASCII);
        require(runShell(shell, simulated, false) == 12, "late root start executed after guard revocation");
        java.nio.file.Files.writeString(guard.toPath(), token, StandardCharsets.US_ASCII);
        String expiredStart = prefix + NativeCommandRunner.startScript(intent, 2, guard, token, 1)
                .replace("$(id -u)", "0").replace("/system/bin/am", "fake_am")
                .replace(guard.getAbsolutePath(), guard.getAbsolutePath().replace('\\', '/'));
        require(runShell(shell, expiredStart, false) == 14, "expired root start executed");
        require(guard.delete(), "start guard cleanup failed");
        require(runShell(shell, simulated, false) == 12, "missing root start guard executed");
    }

    static final class ShellResult {
        final int exit; final String output;
        ShellResult(int exit, String output) { this.exit = exit; this.output = output; }
    }

    static int runShell(File shell, String script, boolean expectExecution) throws Exception {
        ShellResult result = runShellRaw(shell, script);
        require(result.output.contains("PERFORMED") == expectExecution, "guard output contradicted execution: " + result.output);
        return result.exit;
    }

    static ShellResult runShellRaw(File shell, String script) throws Exception {
        Process child = new ProcessBuilder(shell.getAbsolutePath(), "-s").redirectErrorStream(true).start();
        try {
            try (OutputStream input = child.getOutputStream()) { input.write(script.getBytes(StandardCharsets.UTF_8)); }
            require(child.waitFor(5, TimeUnit.SECONDS), "guard shell blocked");
            String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new ShellResult(child.exitValue(), output);
        } finally { child.destroyForcibly(); }
    }
}
