package com.crawler.executor.hook;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Bounded raw loopback HTTP: avoids the target App's cleartext HTTP network policy. */
final class HookTransport {
    static final int MAX_PAYLOAD_BYTES = 48 * 1024 * 1024;
    private static final int MAX_HEADERS = 8192;
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "CxHook-deadline");
        thread.setDaemon(true);
        return thread;
    });
    static { DEADLINES.setRemoveOnCancelPolicy(true); }

    static byte[] post(byte[] body, int maxResponse) throws IOException {
        return post(body, maxResponse, 9517);
    }

    // The port overload lets regression tests use an ephemeral local server.
    static byte[] post(byte[] body, int maxResponse, int port) throws IOException {
        return post(body, maxResponse, port, body.length > 1024 * 1024 ? 20_000 : 1800);
    }

    static byte[] postCounter(byte[] body) throws IOException {
        return post(body, 4096, 9517, 350);
    }

    private static byte[] post(byte[] body, int maxResponse, int port, int timeoutMillis) throws IOException {
        if (body.length > MAX_PAYLOAD_BYTES || maxResponse < 0 || maxResponse > HookRules.MAX_CONFIG_BYTES) {
            throw new IOException("HTTP size limit");
        }
        try (Socket socket = new Socket()) {
            // Also closes blocked writes and slow-drip reads; SO_TIMEOUT alone cannot bound them.
            java.util.concurrent.ScheduledFuture<?> deadline = DEADLINES.schedule(() -> {
                try { socket.close(); } catch (IOException ignored) { }
            }, timeoutMillis, TimeUnit.MILLISECONDS);
            try {
                socket.connect(new InetSocketAddress("127.0.0.1", port), Math.min(500, timeoutMillis));
                socket.setSoTimeout(timeoutMillis > 1800 ? timeoutMillis : Math.min(1000, timeoutMillis));
                OutputStream output = socket.getOutputStream();
                String headers = "POST /hook HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n"
                        + "Content-Type: application/json; charset=utf-8\r\n"
                        + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
                output.write(headers.getBytes(StandardCharsets.US_ASCII));
                output.write(body);
                output.flush();
                return response(socket.getInputStream(), maxResponse);
            } finally {
                deadline.cancel(false);
            }
        }
    }

    static byte[] response(InputStream input, int maxResponse) throws IOException {
        ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
        int matched = 0;
        byte[] terminator = {13, 10, 13, 10};
        while (matched != 4) {
            int value = input.read();
            if (value < 0) throw new EOFException("truncated HTTP header");
            if (headerBytes.size() == MAX_HEADERS) throw new IOException("HTTP header limit");
            headerBytes.write(value);
            matched = value == terminator[matched] ? matched + 1 : (value == 13 ? 1 : 0);
        }
        String[] lines = headerBytes.toString(StandardCharsets.US_ASCII.name()).split("\r\n");
        if (!lines[0].matches("HTTP/1\\.[01] 200(?: .*)?")) throw new IOException("HTTP delivery rejected");
        int length = -1;
        for (int i = 1; i < lines.length; i++) {
            int separator = lines[i].indexOf(':');
            if (separator < 1) throw new IOException("invalid HTTP header");
            String name = lines[i].substring(0, separator).trim();
            String value = lines[i].substring(separator + 1).trim();
            if (name.equalsIgnoreCase("Transfer-Encoding")) throw new IOException("unsupported HTTP framing");
            if (name.equalsIgnoreCase("Content-Length")) {
                if (length >= 0 || !value.matches("[0-9]{1,9}")) throw new IOException("invalid HTTP length");
                length = Integer.parseInt(value);
            }
        }
        if (length < 0 || length > maxResponse) throw new IOException("HTTP response limit");
        byte[] response = new byte[length];
        int received = 0;
        while (received < length) {
            int count = input.read(response, received, length - received);
            if (count < 0) throw new EOFException("truncated HTTP body");
            received += count;
        }
        return response;
    }

    @FunctionalInterface
    interface Delivery { void send(byte[] bytes) throws Exception; }

    /** Three attempts with a shared payload/id; each network attempt has a hard bounded deadline. */
    static boolean retry(byte[] bytes, Delivery delivery) {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (Thread.currentThread().isInterrupted()) return false;
            try {
                delivery.send(bytes);
                return true;
            } catch (Exception ignored) {
                if (attempt == 2) return false;
                try { Thread.sleep(attempt == 0 ? 250 : 600); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }
}
