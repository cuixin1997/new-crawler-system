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
        public Intent getLaunchIntentForPackage(String pkg) { return launchable && apps.containsKey(pkg) ? new Intent() : null; }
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
        @Override Result forceStop(String pkg, int user, long deadline) {
            calls++; require(user == android.os.Process.myUid() / 100000, "wrong user");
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
        shellGuards(context.files);
        System.out.println("AppCommands regression passed: launch evidence, hook gate, protected packages, current user, cancellation, ROOT guards and deadlines");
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
    }

    static int runShell(File shell, String script, boolean expectExecution) throws Exception {
        Process child = new ProcessBuilder(shell.getAbsolutePath(), "-s").redirectErrorStream(true).start();
        try {
            try (OutputStream input = child.getOutputStream()) { input.write(script.getBytes(StandardCharsets.UTF_8)); }
            require(child.waitFor(5, TimeUnit.SECONDS), "guard shell blocked");
            String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            require(output.contains("PERFORMED") == expectExecution, "guard output contradicted execution: " + output);
            return child.exitValue();
        } finally { child.destroyForcibly(); }
    }
}
