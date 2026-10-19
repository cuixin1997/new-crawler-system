package com.crawler.executor;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Internal fixed commands only. This class is deliberately not a script shell API. */
class NativeCommandRunner {
    interface ProcessFactory { Process start(String command) throws IOException; }

    static final class Result {
        final boolean success;
        final String code;
        final String message;
        Result(boolean success, String code, String message) {
            this.success = success;
            this.code = code;
            this.message = message;
        }
    }

    private final File guardDir;
    private final BooleanSupplier active;
    private final ProcessFactory factory;

    NativeCommandRunner(Context context, BooleanSupplier active) {
        this(new File(context.getFilesDir(), "native-command-guards"), active,
                command -> new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start());
    }

    NativeCommandRunner(File guardDir, BooleanSupplier active, ProcessFactory factory) {
        this.guardDir = guardDir;
        this.active = active;
        this.factory = factory;
    }

    Result forceStop(String pkg, int user, long deadlineNanos) {
        AppCommands.validatePackage(pkg);
        if (user < 0) throw new IllegalArgumentException("无效的 Android 用户");
        checkActive();
        if (System.nanoTime() >= deadlineNanos) return timeout();
        File guard = null;
        Process process = null;
        try {
            if (!guardDir.isDirectory() && !guardDir.mkdirs()) {
                return new Result(false, "COMMAND_STORAGE_FAILED", "无法创建原生命令状态目录");
            }
            guard = File.createTempFile("stop-", ".guard", guardDir);
            String token = UUID.randomUUID().toString().replace("-", "");
            try (FileOutputStream output = new FileOutputStream(guard)) {
                output.write(token.getBytes(StandardCharsets.US_ASCII));
            }
            long remainingMillis = Math.max(0L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
            long expiresAt = (System.currentTimeMillis() + remainingMillis + 999L) / 1000L;
            checkActive();
            if (System.nanoTime() >= deadlineNanos) return timeout();
            process = factory.start(stopScript(pkg, user, guard, token, expiresAt));
            byte[] discard = new byte[1024];
            while (true) {
                checkActive();
                if (System.nanoTime() >= deadlineNanos) return timeout();
                // Drain available output without a reader thread or unbounded allocation.
                // Limit each pass so a noisy process cannot starve cancellation checks.
                for (int i = 0; i < 16 && process.getInputStream().available() > 0; i++) {
                    int available = Math.min(discard.length, process.getInputStream().available());
                    if (available > 0) process.getInputStream().read(discard, 0, available);
                }
                try {
                    int exit = process.exitValue();
                    if (exit == 0) return new Result(true, "STOP_REQUESTED", "系统已接受停止应用请求");
                    if (exit == 11) return new Result(false, "ROOT_DENIED", "未取得 ROOT，请在 ROOT 管理器允许执行器");
                    if (exit == 12 || exit == 14) return timeout();
                    return new Result(false, "STOP_FAILED", "停止应用失败，请检查 ROOT 授权和系统限制");
                } catch (IllegalThreadStateException runningException) {
                    Thread.sleep(50L);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("原生命令已中断");
        } catch (IOException | SecurityException failure) {
            return new Result(false, "ROOT_UNAVAILABLE", "无法调用 ROOT，请检查 ROOT 环境和执行器授权");
        } finally {
            // Revoke before killing su: a late grant must not execute an abandoned command.
            if (guard != null && guard.exists()) {
                // Truncation revokes the token even if deletion unexpectedly fails.
                try (FileOutputStream ignored = new FileOutputStream(guard)) { }
                catch (IOException ignored) { }
                guard.delete();
            }
            if (process != null) {
                process.destroy();
                if (Build.VERSION.SDK_INT >= 26 && process.isAlive()) process.destroyForcibly();
                try { process.getInputStream().close(); } catch (IOException ignored) { }
                try { process.getErrorStream().close(); } catch (IOException ignored) { }
                try { process.getOutputStream().close(); } catch (IOException ignored) { }
            }
        }
    }

    private void checkActive() {
        if (!active.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("任务已停止或超时，不能继续执行原生命令");
        }
    }

    private static Result timeout() {
        return new Result(false, "COMMAND_TIMEOUT", "停止应用超时；迟到的 ROOT 授权不会继续执行本次请求");
    }

    static String stopScript(String pkg, int user, File guard, String token, long expiresAt) {
        AppCommands.validatePackage(pkg);
        if (user < 0 || !token.matches("[a-f0-9]{32}") || expiresAt <= 0) {
            throw new IllegalArgumentException("无效的内部命令参数");
        }
        return "[ \"$(id -u)\" = '0' ] || exit 11\n"
                + "[ \"$(cat " + quote(guard.getAbsolutePath()) + " 2>/dev/null)\" = '" + token + "' ] || exit 12\n"
                + "now=$(date +%s) || exit 13\n"
                + "case \"$now\" in ''|*[!0-9]*) exit 13 ;; esac\n"
                + "[ \"$now\" -lt " + expiresAt + " ] || exit 14\n"
                + "[ \"$(cat " + quote(guard.getAbsolutePath()) + " 2>/dev/null)\" = '" + token + "' ] || exit 12\n"
                + "/system/bin/am force-stop --user " + user + " " + quote(pkg) + "\n";
    }

    private static String quote(String value) { return "'" + value.replace("'", "'\\''") + "'"; }
}
