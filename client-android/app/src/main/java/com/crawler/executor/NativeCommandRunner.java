package com.crawler.executor;

import android.content.Context;
import android.content.Intent;
import android.os.Build;

import java.io.File;
import java.io.ByteArrayOutputStream;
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
        return guarded(null, pkg, user, deadlineNanos);
    }

    /** This probe is deliberately read-only: a late ROOT grant can never launch an app. */
    Result probeRoot(long deadlineNanos) {
        checkActive();
        Process process = null;
        try {
            if (System.nanoTime() >= deadlineNanos) return rootTimeout();
            process = factory.start("[ \"$(id -u)\" = '0' ] || exit 11\n");
            ProcessResult out = await(process, deadlineNanos);
            if (out == null) return rootTimeout();
            if (out.exit == 0) return new Result(true, "ROOT_AVAILABLE", "执行器已取得 ROOT");
            return new Result(false, "ROOT_DENIED", "执行器未取得 ROOT");
        } catch (IOException | SecurityException unavailable) {
            return new Result(false, "ROOT_UNAVAILABLE", "执行器无法调用 ROOT");
        } finally { close(process); }
    }

    Result startActivity(Intent intent, int user, long deadlineNanos) {
        if (intent == null) throw new IllegalArgumentException("启动入口不能为空");
        return guarded(intent, null, user, deadlineNanos);
    }

    private Result guarded(Intent intent, String pkg, int user, long deadlineNanos) {
        if (user < 0) throw new IllegalArgumentException("无效的 Android 用户");
        checkActive();
        if (System.nanoTime() >= deadlineNanos) return timeout();
        File guard = null;
        Process process = null;
        try {
            if (!guardDir.isDirectory() && !guardDir.mkdirs()) {
                return new Result(false, "COMMAND_STORAGE_FAILED", "无法创建原生命令状态目录");
            }
            guard = File.createTempFile(intent == null ? "stop-" : "launch-", ".guard", guardDir);
            String token = UUID.randomUUID().toString().replace("-", "");
            try (FileOutputStream output = new FileOutputStream(guard)) {
                output.write(token.getBytes(StandardCharsets.US_ASCII));
            }
            long remainingMillis = Math.max(0L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
            long expiresAt = (System.currentTimeMillis() + remainingMillis + 999L) / 1000L;
            checkActive();
            if (System.nanoTime() >= deadlineNanos) return timeout();
            process = factory.start(intent == null ? stopScript(pkg, user, guard, token, expiresAt)
                    : startScript(intent, user, guard, token, expiresAt));
            ProcessResult out = await(process, deadlineNanos);
            if (out == null || out.exit == 12 || out.exit == 14) return timeout();
            if (out.exit == 11) return new Result(false, "ROOT_DENIED", "未取得 ROOT，请在 ROOT 管理器允许执行器");
            if (intent != null) return launchResult(out);
            if (out.exit == 0) return new Result(true, "STOP_REQUESTED", "系统已接受停止应用请求");
            return new Result(false, "STOP_FAILED", "停止应用失败，请检查 ROOT 授权和系统限制");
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
            close(process);
        }
    }

    private static final class ProcessResult {
        final int exit;
        final String output;
        final boolean truncated;
        ProcessResult(int exit, String output, boolean truncated) {
            this.exit = exit; this.output = output; this.truncated = truncated;
        }
    }

    private ProcessResult await(Process process, long deadline) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        boolean truncated = false;
        while (true) {
            checkActive();
            if (System.nanoTime() >= deadline) return null;
            // Bound allocation and each drain pass so output cannot starve cancellation.
            for (int i = 0; i < 16 && process.getInputStream().available() > 0; i++) {
                int count = process.getInputStream().read(buffer, 0,
                        Math.min(buffer.length, process.getInputStream().available()));
                if (count <= 0) break;
                int keep = Math.min(count, 32768 - output.size());
                output.write(buffer, 0, keep);
                truncated |= keep < count;
            }
            try {
                int exit = process.exitValue();
                // A completed child may still have buffered pipe output (including Status).
                while (process.getInputStream().available() > 0) {
                    checkActive();
                    if (System.nanoTime() >= deadline) return null;
                    int count = process.getInputStream().read(buffer, 0,
                            Math.min(buffer.length, process.getInputStream().available()));
                    if (count <= 0) break;
                    int keep = Math.min(count, 32768 - output.size());
                    output.write(buffer, 0, keep);
                    truncated |= keep < count;
                }
                checkActive();
                return new ProcessResult(exit, new String(output.toByteArray(), StandardCharsets.UTF_8), truncated);
            } catch (IllegalThreadStateException running) {
                try { Thread.sleep(Math.max(1L, Math.min(25L, (deadline - System.nanoTime()) / 1_000_000L))); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("原生命令已中断");
                }
            }
        }
    }

    private static Result launchResult(ProcessResult out) {
        boolean accepted = false;
        boolean error = false;
        for (String line : out.output.split("\\r?\\n")) {
            String text = line.trim();
            if (text.startsWith("Status:")) {
                if (text.equals("Status: ok")) accepted = true;
                else error = true;
            }
            if (text.startsWith("Error") || text.startsWith("Exception")
                    || text.startsWith("SecurityException") || text.startsWith("Permission Denial")
                    || text.startsWith("java.lang.SecurityException")) error = true;
        }
        if (out.exit != 0 || error) return new Result(false, "LAUNCH_FAILED", "ROOT 启动命令失败，请检查启动入口和系统限制");
        if (out.truncated || !accepted) return new Result(false, "LAUNCH_UNCONFIRMED", "ROOT 启动命令未返回明确接受状态，未重复发送启动请求");
        return new Result(true, "LAUNCH_REQUESTED", "系统已接受 ROOT 启动请求");
    }

    private static void close(Process process) {
        if (process == null) return;
        process.destroy();
        if (Build.VERSION.SDK_INT >= 26 && process.isAlive()) process.destroyForcibly();
        try { process.getInputStream().close(); } catch (IOException ignored) { }
        try { process.getErrorStream().close(); } catch (IOException ignored) { }
        try { process.getOutputStream().close(); } catch (IOException ignored) { }
    }

    private void checkActive() {
        if (!active.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("任务已停止或超时，不能继续执行原生命令");
        }
    }

    private static Result timeout() {
        return new Result(false, "COMMAND_TIMEOUT", "应用命令超时；迟到的 ROOT 授权不会继续执行本次请求");
    }

    private static Result rootTimeout() {
        return new Result(false, "ROOT_CHECK_TIMEOUT", "ROOT 检查超时，使用普通启动方式");
    }

    static String stopScript(String pkg, int user, File guard, String token, long expiresAt) {
        AppCommands.validatePackage(pkg);
        return guardScript(user, guard, token, expiresAt)
                + "/system/bin/am force-stop --user " + user + " " + quote(pkg) + "\n";
    }

    static String startScript(Intent intent, int user, File guard, String token, long expiresAt) {
        // Android serializes component, categories, flags, package and data as one URI argument.
        // POSIX quoting prevents URL punctuation from becoming shell syntax.
        return guardScript(user, guard, token, expiresAt)
                + "/system/bin/am start --user " + user + " -W "
                + quote(intent.toUri(Intent.URI_INTENT_SCHEME)) + "\n";
    }

    private static String guardScript(int user, File guard, String token, long expiresAt) {
        if (user < 0 || !token.matches("[a-f0-9]{32}") || expiresAt <= 0) {
            throw new IllegalArgumentException("无效的内部命令参数");
        }
        return "[ \"$(id -u)\" = '0' ] || exit 11\n"
                + "[ \"$(cat " + quote(guard.getAbsolutePath()) + " 2>/dev/null)\" = '" + token + "' ] || exit 12\n"
                + "now=$(date +%s) || exit 13\n"
                + "case \"$now\" in ''|*[!0-9]*) exit 13 ;; esac\n"
                + "[ \"$now\" -lt " + expiresAt + " ] || exit 14\n"
                + "[ \"$(cat " + quote(guard.getAbsolutePath()) + " 2>/dev/null)\" = '" + token + "' ] || exit 12\n";
    }

    private static String quote(String value) { return "'" + value.replace("'", "'\\''") + "'"; }
}
