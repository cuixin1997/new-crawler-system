package com.crawler.executor;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Looper;
import android.net.Uri;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Objects;
import java.util.Locale;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Native application operations for Java callers and the task's Python facade. */
public final class AppCommands {
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+");
    private final Context context;
    private final BooleanSupplier active;
    private final Consumer<String> logger;
    private final String hookTarget;
    private final NativeCommandRunner runner;
    private final Supplier<NativeCommandRunner.Result> rootMode;
    public interface LaunchPreparation {
        boolean allowed();
        boolean ready();
        default boolean allowed(long deadlineNanos) { return allowed(); }
        default boolean ready(long deadlineNanos) { return ready(); }
    }
    private final LaunchPreparation launchPreparation;
    private final ThreadLocal<Boolean> preparingLaunch = new ThreadLocal<>();
    private final ThreadLocal<Long> preparationDeadline = new ThreadLocal<>();

    public AppCommands(Context context, BooleanSupplier active, Consumer<String> logger, String hookTarget) {
        this(context, active, logger, hookTarget, null, RootMode::current, null);
    }

    public AppCommands(Context context, BooleanSupplier active, Consumer<String> logger, String hookTarget,
                       LaunchPreparation launchPreparation) {
        this(context, active, logger, hookTarget, null, RootMode::current, launchPreparation);
    }

    AppCommands(Context context, BooleanSupplier active, Consumer<String> logger, String hookTarget,
                NativeCommandRunner runner) {
        this(context, active, logger, hookTarget, runner, RootMode::current);
    }

    AppCommands(Context context, BooleanSupplier active, Consumer<String> logger, String hookTarget,
                NativeCommandRunner runner, Supplier<NativeCommandRunner.Result> rootMode) {
        this(context, active, logger, hookTarget, runner, rootMode, null);
    }

    AppCommands(Context context, BooleanSupplier active, Consumer<String> logger, String hookTarget,
                NativeCommandRunner runner, Supplier<NativeCommandRunner.Result> rootMode, LaunchPreparation launchPreparation) {
        this.context = Objects.requireNonNull(context).getApplicationContext();
        this.active = Objects.requireNonNull(active);
        this.logger = Objects.requireNonNull(logger);
        this.hookTarget = hookTarget;
        this.runner = runner == null ? new NativeCommandRunner(context, this::commandActive) : runner;
        this.rootMode = Objects.requireNonNull(rootMode);
        this.launchPreparation = launchPreparation;
    }

    public String openApp(String pkg) { return openApp(pkg, 15); }

    public String openApp(String pkg, int timeoutSeconds) {
        validatePackage(pkg);
        boolean prepare = launchPreparation != null && pkg.equals(hookTarget);
        if (prepare) {
            if (timeoutSeconds < 1 || timeoutSeconds > 120) throw new IllegalArgumentException("等待时间必须为 1 到 120 秒");
            preparationDeadline.set(System.nanoTime() + timeoutSeconds * 1_000_000_000L);
            preparingLaunch.set(true);
        }
        try {
            long deadline = commandDeadline(timeoutSeconds);
            JSONObject out = open(pkg, deadline);
            if (prepare) out = confirmPreparation(pkg, out, deadline);
            return finish("openApp", pkg, out);
        } finally { if (prepare) { preparingLaunch.remove(); preparationDeadline.remove(); } }
    }

    public String openUrl(String pkg, String url) { return openUrl(pkg, url, 15); }

    /** Opens a link only in the selected package; foreground confirmation does not identify a business page. */
    public String openUrl(String pkg, String url, int timeoutSeconds) {
        validatePackage(pkg);
        validateUrl(url);
        long deadline = commandDeadline(timeoutSeconds);
        JSONObject out;
        if (installed(pkg) == null) {
            out = openResult(false, "NOT_INSTALLED", "应用未安装或当前不可见", pkg, false, false, null);
        } else {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(pkg);
            out = launch(pkg, intent, deadline);
        }
        put(out, "businessPageConfirmed", false);
        return finish("openUrl", pkg, out);
    }

    public String stopApp(String pkg) { return stopApp(pkg, 10); }

    public String stopApp(String pkg, int timeoutSeconds) {
        validatePackage(pkg);
        long deadline = commandDeadline(timeoutSeconds);
        return finish("stopApp", pkg, stop(pkg, deadline));
    }

    public String restartApp(String pkg) { return restartApp(pkg, 20); }

    public String restartApp(String pkg, int timeoutSeconds) {
        validatePackage(pkg);
        long deadline = commandDeadline(timeoutSeconds);
        if (installed(pkg) == null) return finish("restartApp", pkg,
                result(false, "NOT_INSTALLED", "应用未安装或当前不可见", pkg));
        if (context.getPackageManager().getLaunchIntentForPackage(pkg) == null) {
            return finish("restartApp", pkg,
                    result(false, "NO_LAUNCHER", "应用没有可见的桌面启动入口，未执行停止", pkg));
        }
        JSONObject stopped = stop(pkg, deadline);
        if (!stopped.optBoolean("ok") || !stopped.optBoolean("stoppedConfirmed")) {
            return finish("restartApp", pkg, stopped);
        }
        boolean prepare = launchPreparation != null && pkg.equals(hookTarget);
        if (prepare) { preparationDeadline.set(deadline); preparingLaunch.set(true); }
        try {
            checkActive();
            if (System.nanoTime() >= deadline) return finish("restartApp", pkg,
                    result(false, "COMMAND_TIMEOUT", "应用已停止，重启等待时间已用尽", pkg));
            JSONObject opened = open(pkg, deadline);
            if (prepare) opened = confirmPreparation(pkg, opened, deadline);
            put(opened, "stoppedConfirmed", true);
            put(opened, "stopEvidence", "packageStoppedFlag");
            return finish("restartApp", pkg, opened);
        } finally { if (prepare) { preparingLaunch.remove(); preparationDeadline.remove(); } }
    }

    private JSONObject confirmPreparation(String pkg, JSONObject out, long deadline) {
        if (!out.optBoolean("ok")) return out;
        boolean announced = false;
        while (true) {
            checkActive();
            if (launchPreparation.ready(deadline)) {
                // Recheck the complete action policy before releasing the caller to ordinary UI/deeplink actions.
                if (!active.getAsBoolean()) throw new CancellationException("任务已停止或超时，停止应用准备");
                if (announced) logger.accept("目标应用请求计数已可靠同步，结束启动准备");
                return out;
            }
            if (System.nanoTime() >= deadline) return openResult(false, "COUNTER_NOT_READY",
                "目标应用已启动，但请求计数未在等待时间内可靠同步", pkg,
                out.optBoolean("requestAccepted"), out.optBoolean("foregroundConfirmed"),
                out.isNull("hookReady") ? null : out.optBoolean("hookReady"));
            if (!announced) { logger.accept("目标应用已启动，等待请求计数可靠同步"); announced = true; }
            pause(deadline);
        }
    }

    /** Queries can run on any thread. All launch/stop/wait calls must run off the UI thread. */
    public String appInfo(String pkg) {
        validatePackage(pkg);
        checkActive();
        ApplicationInfo app = installed(pkg);
        JSONObject out = result(true, "OK", app == null ? "未安装或当前不可见" : "应用信息已读取", pkg);
        put(out, "installed", app != null);
        if (app != null) {
            try {
                PackageInfo info = context.getPackageManager().getPackageInfo(pkg, 0);
                put(out, "versionName", info.versionName == null ? "" : info.versionName);
                put(out, "versionCode", Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : (long) info.versionCode);
                put(out, "launchable", context.getPackageManager().getLaunchIntentForPackage(pkg) != null);
                put(out, "systemApp", (app.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
                put(out, "updatedSystemApp", (app.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0);
                put(out, "enabled", app.enabled);
                put(out, "stopped", (app.flags & ApplicationInfo.FLAG_STOPPED) != 0);
            } catch (PackageManager.NameNotFoundException gone) {
                JSONObject missing = result(true, "OK", "应用已卸载或当前不可见", pkg);
                put(missing, "installed", false);
                return missing.toString();
            }
        }
        checkActive();
        return out.toString();
    }

    public boolean isInstalled(String pkg) {
        validatePackage(pkg);
        checkActive();
        return installed(pkg) != null;
    }

    public String foregroundPackage() {
        checkActive();
        return foreground();
    }

    public boolean waitForeground(String pkg, int timeoutSeconds) {
        validatePackage(pkg);
        long deadline = commandDeadline(timeoutSeconds);
        return awaitForeground(pkg, deadline);
    }

    private JSONObject open(String pkg, long deadline) {
        checkActive();
        if (installed(pkg) == null) return openResult(false, "NOT_INSTALLED", "应用未安装或当前不可见", pkg, false, false, null);
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(pkg);
        if (intent == null) return openResult(false, "NO_LAUNCHER", "应用没有可见的桌面启动入口", pkg, false, false, null);
        return launch(pkg, intent, deadline);
    }

    private JSONObject launch(String pkg, Intent intent, long deadline) {
        checkActive();
        if (System.nanoTime() >= deadline) return openResult(false, "COMMAND_TIMEOUT", "启动应用等待时间已用尽", pkg, false, false, null);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        // The APP startup records the mode once; application commands only read that flag.
        NativeCommandRunner.Result root = rootMode.get();
        checkActive();
        String method = root.success ? "ROOT" : "INTENT";
        AccessibilityBridge service = AccessibilityBridge.Companion.instance();
        JSONObject out = null;
        if (System.nanoTime() >= deadline) {
            out = openResult(false, "COMMAND_TIMEOUT", "启动应用等待时间已用尽", pkg, false, false, null);
        } else if (root.success) {
            int user = android.os.Process.myUid() / 100000;
            NativeCommandRunner.Result command = runner.startActivity(intent, user, deadline);
            checkActive();
            // Once a ROOT launch may have been dispatched, never send a second Intent.
            if (!command.success) out = openResult(false, command.code, command.message, pkg, false, false, null);
        } else {
            checkActive();
            try {
                if (service != null) service.startActivity(intent);
                else context.startActivity(intent);
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException denied) {
                out = openResult(false, "LAUNCH_REJECTED", "系统拒绝启动应用，请检查启动入口或后台启动限制", pkg, false, false, null);
            }
        }
        if (out == null) out = confirmLaunch(pkg, service != null, deadline);
        put(out, "launchMethod", method);
        if (!root.success) put(out, "rootFallbackReason", root.code);
        return out;
    }

    private JSONObject confirmLaunch(String pkg, boolean accessibilityConnected, long deadline) {
        boolean confirmed = accessibilityConnected && awaitForeground(pkg, deadline);
        checkActive();
        Boolean hookReady = null;
        if (pkg.equals(hookTarget)) {
            hookReady = awaitHook(pkg, deadline);
            if (!hookReady) return openResult(false, "HOOK_NOT_READY", "启动请求已发出，目标应用尚未确认 HOOK 注入或初始化规则", pkg, true, confirmed, false);
        }
        if (accessibilityConnected && !confirmed) return openResult(false, "FOREGROUND_TIMEOUT", "启动请求已发出，但未在等待时间内确认目标应用进入前台", pkg, true, false, hookReady);
        return openResult(true, confirmed ? "OPENED" : "REQUESTED", confirmed ? "已确认应用进入前台" : "启动请求已发出；无障碍未连接，尚未确认前台状态", pkg, true, confirmed, hookReady);
    }

    private JSONObject stop(String pkg, long deadline) {
        checkActive();
        ApplicationInfo app = installed(pkg);
        if (app == null) return result(false, "NOT_INSTALLED", "应用未安装或当前不可见", pkg);
        int user = android.os.Process.myUid() / 100000;
        int appId = app.uid % 100000;
        if (pkg.equals(context.getPackageName()) || pkg.equals("com.crawler.executor.hook")
                || app.uid == android.os.Process.myUid() || app.uid / 100000 != user
                || appId < 10000 || (app.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) {
            return result(false, "PROTECTED_APP", "不能停止执行器、伴生模块、系统应用或其他用户的应用", pkg);
        }
        NativeCommandRunner.Result command = runner.forceStop(pkg, user, deadline);
        if (!command.success) return result(false, command.code, command.message, pkg);
        while (true) {
            checkActive();
            ApplicationInfo current = installed(pkg);
            if (current != null && (current.flags & ApplicationInfo.FLAG_STOPPED) != 0) {
                HookRegistry.INSTANCE.invalidateProcessState(pkg);
                JSONObject out = result(true, "STOPPED", "系统已标记应用为停止状态，应用数据保留", pkg);
                put(out, "stoppedConfirmed", true);
                put(out, "evidence", "packageStoppedFlag");
                return out;
            }
            if (System.nanoTime() >= deadline) {
                JSONObject out = result(false, "STOP_UNCONFIRMED", "停止请求已完成，但未确认系统停止标记", pkg);
                put(out, "stoppedConfirmed", false);
                return out;
            }
            pause(deadline);
        }
    }

    private boolean awaitForeground(String pkg, long deadline) {
        while (true) {
            checkActive();
            if (pkg.equals(foreground())) return true;
            if (AccessibilityBridge.Companion.instance() == null || System.nanoTime() >= deadline) return false;
            pause(deadline);
        }
    }

    private boolean awaitHook(String pkg, long deadline) {
        long hookDeadline = Math.min(deadline, System.nanoTime() + 15_000_000_000L);
        while (true) {
            checkActive();
            if (HookReceiver.INSTANCE.getStarted() && HookRegistry.INSTANCE.ready(pkg)) return true;
            if (System.nanoTime() >= hookDeadline) return false;
            pause(hookDeadline);
        }
    }

    private String foreground() {
        AccessibilityBridge service = AccessibilityBridge.Companion.instance();
        if (service == null) return "";
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return "";
        try {
            CharSequence pkg = root.getPackageName();
            return pkg == null ? "" : pkg.toString();
        } finally { root.recycle(); }
    }

    private ApplicationInfo installed(String pkg) {
        checkActive();
        try { return context.getPackageManager().getApplicationInfo(pkg, 0); }
        catch (PackageManager.NameNotFoundException missing) { return null; }
    }

    private long commandDeadline(int timeoutSeconds) {
        checkActive();
        if (timeoutSeconds < 1 || timeoutSeconds > 120) throw new IllegalArgumentException("等待时间必须为 1 到 120 秒");
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("应用控制命令必须在后台线程调用");
        return Boolean.TRUE.equals(preparingLaunch.get()) ? preparationDeadline.get() : System.nanoTime() + timeoutSeconds * 1_000_000_000L;
    }

    private boolean commandActive() {
        return Boolean.TRUE.equals(preparingLaunch.get()) ? launchPreparation.allowed(preparationDeadline.get()) : active.getAsBoolean();
    }

    private void checkActive() {
        if (!commandActive() || Thread.currentThread().isInterrupted()) throw new CancellationException("任务已停止或超时，不能继续执行应用命令");
    }

    private void pause(long deadline) {
        checkActive();
        try { Thread.sleep(Math.max(1L, Math.min(100L, (deadline - System.nanoTime()) / 1_000_000L))); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("应用命令已中断");
        }
    }

    static void validatePackage(String pkg) {
        if (pkg == null || pkg.length() > 200 || !PACKAGE.matcher(pkg).matches()) throw new IllegalArgumentException("无效的应用包名");
    }

    private static void validateUrl(String value) {
        if (value == null || value.isEmpty() || value.length() > 8192) throw new IllegalArgumentException("无效的应用链接");
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) throw new IllegalArgumentException("应用链接不能包含控制字符");
            if (value.charAt(i) == '%' && i + 2 < value.length()) {
                int high = Character.digit(value.charAt(i + 1), 16);
                int low = Character.digit(value.charAt(i + 2), 16);
                int decoded = high * 16 + low;
                if (high >= 0 && low >= 0 && (decoded <= 31 || decoded == 127)) {
                    throw new IllegalArgumentException("应用链接不能包含编码的控制字符");
                }
            }
        }
        try {
            URI parsed = new URI(value);
            String scheme = parsed.getScheme();
            if (scheme == null || !scheme.matches("[A-Za-z][A-Za-z0-9+.-]{0,63}")) throw new IllegalArgumentException("应用链接缺少有效协议");
            scheme = scheme.toLowerCase(Locale.ROOT);
            switch (scheme) {
                case "file": case "content": case "intent": case "javascript": case "data":
                case "blob": case "about": case "jar": case "android.resource": case "android-app":
                case "package": case "mailto": case "tel": case "sms": case "smsto": case "mms": case "mmsto":
                    throw new IllegalArgumentException("不支持此应用链接协议");
                default: break;
            }
            String authority = parsed.getAuthority();
            if (parsed.getRawUserInfo() != null || (authority != null && authority.indexOf('@') >= 0)) {
                throw new IllegalArgumentException("应用链接不能包含登录凭据");
            }
            if ((scheme.equals("http") || scheme.equals("https"))
                    && (parsed.getHost() == null || parsed.getHost().isEmpty())) throw new IllegalArgumentException("网页链接缺少有效主机名");
            if (parsed.getRawSchemeSpecificPart() == null || parsed.getRawSchemeSpecificPart().isEmpty()) {
                throw new IllegalArgumentException("应用链接缺少目标地址");
            }
        } catch (URISyntaxException invalid) {
            throw new IllegalArgumentException("应用链接格式无效");
        }
    }

    private String finish(String operation, String pkg, JSONObject out) {
        checkActive();
        logger.accept("应用命令 " + operation + " " + pkg + "：" + out.optString("code"));
        return out.toString();
    }

    private static JSONObject result(boolean ok, String code, String message, String pkg) {
        JSONObject out = new JSONObject();
        put(out, "ok", ok); put(out, "code", code); put(out, "message", message); put(out, "package", pkg);
        return out;
    }

    private static JSONObject openResult(boolean ok, String code, String message, String pkg,
                                         boolean requested, boolean foreground, Boolean hook) {
        JSONObject out = result(ok, code, message, pkg);
        put(out, "requestAccepted", requested); put(out, "foregroundConfirmed", foreground);
        put(out, "hookReady", hook == null ? JSONObject.NULL : hook);
        return out;
    }

    private static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); }
        catch (JSONException failure) { throw new IllegalStateException("原生命令结果编码失败", failure); }
    }
}
