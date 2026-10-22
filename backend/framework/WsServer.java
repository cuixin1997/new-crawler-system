package framework;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 极简 WebSocket 服务端（RFC 6455 子集，零依赖，风格对齐 MySql.java 的手写协议）。
 *
 * 背景：JDK 自带 HttpServer 不支持 WebSocket 升级，故用裸 ServerSocket 在独立端口实现。
 * 刻意只做最小协议面：文本帧（含分片聚合）+ Ping/Pong/Close 控制帧，二进制帧拒绝，
 * 不协商任何扩展（客户端提出的 permessage-deflate 不回应答即不会启用），单条消息上限 64KB。
 *
 * 连接保活：服务端每 15 秒巡检，空闲超 30 秒发一次协议级 Ping（浏览器/python/JDK 客户端都会
 * 自动回 Pong），超 75 秒无任何入站帧判定死链强制断开。
 *
 * 用法：
 * <pre>
 * WsServer ws = new WsServer();
 * ws.start(8081, new WsServer.Handler() {
 *     public void onOpen(long connId, String ip) { }
 *     public void onMessage(long connId, String text) { }
 *     public void onClose(long connId) { }
 * });
 * ws.send(connId, jsonText);  // 发送文本帧，连接已断返回 false
 * ws.close(connId, "原因");    // 主动断开
 * ws.stop();                  // 停机（关掉监听端口与全部连接）
 * </pre>
 * 回调均在连接 IO 线程触发，onMessage 内做耗时事（如写库）是允许的，但不要无限阻塞。
 */
public final class WsServer {

    /** 连接回调：connId 为本进程内唯一连接号 */
    public interface Handler {
        void onOpen(long connId, String ip);

        void onMessage(long connId, String text);

        void onClose(long connId);
    }

    /** RFC 6455 握手固定串；SHA-1 也是握手规范强制的摘要算法（仅用于 Sec-WebSocket-Accept，非安全用途） */
    private static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    /** 单条消息（含分片聚合后）上限 */
    private static final int MAX_MESSAGE = 64 * 1024;
    /** 空闲超过该时长发 Ping 探活 */
    private static final long IDLE_PING_MS = 30_000;
    /** 空闲超过该时长判定死链，强制断开 */
    private static final long IDLE_DROP_MS = 75_000;
    /** 保活巡检周期（秒） */
    private static final int IDLE_SWEEP_SEC = 15;
    private static final long WRITE_TIMEOUT_MS = 5_000;
    private static final long CLOSE_TIMEOUT_MS = 100;
    /** Only closes sockets; never runs application callbacks under the deadline thread. */
    private static final ScheduledThreadPoolExecutor WRITE_DEADLINES = writeDeadlines();

    private static ScheduledThreadPoolExecutor writeDeadlines() {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "ws-write-deadline"); t.setDaemon(true); return t;
        });
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    private final ConcurrentHashMap<Long, Conn> conns = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private volatile ServerSocket serverSocket;
    private Handler handler;
    private ScheduledExecutorService keepalive;
    private boolean started;

    // ---------------- 启动 / 停机 ----------------

    /** Reserve a port without accepting clients or invoking callbacks. */
    public synchronized void bind(int port) throws IOException {
        if (stopped.get()) throw new IOException("WebSocket 服务已停止");
        if (serverSocket != null) {
            if (port != 0 && serverSocket.getLocalPort() != port) throw new IOException("WebSocket 端口不匹配");
            return;
        }
        serverSocket = new ServerSocket(port, 64);
    }

    /** 绑定端口并开始服务（监听线程均为守护线程，JVM 退出自动结束） */
    public synchronized void start(int port, Handler handler) throws IOException {
        if (started) throw new IOException("WebSocket 服务已启动");
        bind(port);
        this.handler = handler;
        ServerSocket ss = serverSocket;
        started = true;
        Thread accept = new Thread(() -> acceptLoop(ss), "ws-accept");
        accept.setDaemon(true);
        accept.start();
        keepalive = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ws-keepalive");
            t.setDaemon(true);
            return t;
        });
        keepalive.scheduleWithFixedDelay(this::sweepIdle, IDLE_SWEEP_SEC, IDLE_SWEEP_SEC, TimeUnit.SECONDS);
        System.out.println("[WS] WebSocket 服务已启动：ws://0.0.0.0:" + port + "（爬虫执行器接入端口）");
    }

    /** 停机：关监听端口并向全部在线连接发送 Close 帧 */
    public void stop() {
        stopped.set(true);
        if (keepalive != null) keepalive.shutdownNow();
        try {
            if (serverSocket != null) serverSocket.close(); // 解除 accept 阻塞，端口立即释放
        } catch (IOException ignored) {
        }
        for (Conn c : conns.values()) {
            closeConn(c, true, "服务关闭");
        }
    }

    // ---------------- 对外操作 ----------------

    /** WS 协议文档数据（/wsproto）：保活数值取自本类实现常量 */
    public static Map<String, Object> keepAliveFacts() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sweepSec", IDLE_SWEEP_SEC);
        m.put("pingAfterIdleSec", IDLE_PING_MS / 1000);
        m.put("dropAfterSilentSec", IDLE_DROP_MS / 1000);
        m.put("maxMessageKB", MAX_MESSAGE / 1024);
        m.put("writeTimeoutMs", WRITE_TIMEOUT_MS);
        return m;
    }

    /** 发送文本帧；连接不存在或已断返回 false */
    public boolean send(long connId, String text) {
        Conn c = conns.get(connId);
        if (c == null) return false;
        try {
            writeFrame(c, 0x1, text.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException e) {
            closeConn(c, false, null);
            return false;
        }
    }

    /** 主动断开；写锁繁忙时直接关闭 socket，不等待阻塞中的发送。 */
    public void close(long connId, String reason) {
        Conn c = conns.get(connId);
        if (c != null) closeConn(c, true, reason);
    }

    // ---------------- 接入与读写循环 ----------------

    private void acceptLoop(ServerSocket ss) {
        while (!stopped.get()) {
            try {
                Socket s = ss.accept();
                long id = seq.incrementAndGet();
                Thread t = new Thread(() -> serve(id, s), "ws-conn-" + id);
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!stopped.get()) System.out.println("[WS] accept 出错：" + e.getMessage());
            }
        }
    }

    private void serve(long id, Socket socket) {
        Conn c = null;
        try {
            socket.setTcpNoDelay(true);
            // 握手阶段限时：半截请求头挂住的连接不能永久占着线程与 FD（保活巡检只覆盖已注册连接）
            socket.setSoTimeout(15_000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            if (!handshake(in, out)) return; // 非 WebSocket 请求，已回 400
            socket.setSoTimeout(0); // 帧循环不限时，空闲连接由保活巡检断开
            c = new Conn(id, socket, in, out);
            c.lastReadAt = System.currentTimeMillis();
            conns.put(id, c);
            handler.onOpen(id, socket.getInetAddress().getHostAddress());
            frameLoop(c);
        } catch (IOException ignored) {
            // 握手读写失败 / 连接被对端断开，交给 finally 清理
        } finally {
            if (c != null) closeConn(c, false, null);
            else try {
                socket.close(); // 握手未完成的连接也必须关闭，防 FD 泄漏
            } catch (IOException ignored) {
            }
        }
    }

    /** 读取 HTTP Upgrade 头并完成握手；非 WS 请求回 400 后返回 false */
    private boolean handshake(InputStream in, OutputStream out) throws IOException {
        String head = readHead(in);
        String[] lines = head.split("\r\n");
        Map<String, String> h = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int p = lines[i].indexOf(':');
            if (p > 0) h.put(lines[i].substring(0, p).trim().toLowerCase(), lines[i].substring(p + 1).trim());
        }
        String key = h.get("sec-websocket-key");
        String upgrade = h.get("upgrade");
        boolean isGet = lines.length > 0 && lines[0].startsWith("GET ");
        if (!isGet || key == null || key.isEmpty() || upgrade == null || !upgrade.toLowerCase().contains("websocket")) {
            out.write(("HTTP/1.1 400 Bad Request\r\nContent-Type: text/plain; charset=utf-8\r\n"
                    + "Connection: close\r\n\r\nThis port serves WebSocket connections only.\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            return false;
        }
        String accept;
        try {
            // RFC 6455 握手规定 Sec-WebSocket-Accept = base64(sha1(key + 固定串))（wire protocol 要求，非加密选型）
            MessageDigest md = MessageDigest.getInstance("SHA-1"); // mimosa-ignore: WebSocket 握手协议规定的摘要算法
            accept = Base64.getEncoder()
                    .encodeToString(md.digest((key + WS_MAGIC).getBytes(StandardCharsets.ISO_8859_1)));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e); // JDK 规范保证 SHA-1 存在
        }
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        return true;
    }

    /** 读到空行（\r\n\r\n）为止的请求头，超 8KB 视为非法 */
    private String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        while (buf.size() < 8192) {
            int b = in.read();
            if (b < 0) throw new IOException("连接在握手阶段关闭");
            buf.write(b);
            int n = buf.size();
            if (n >= 4 && buf.toByteArray()[n - 4] == '\r' && buf.toByteArray()[n - 3] == '\n'
                    && buf.toByteArray()[n - 2] == '\r' && buf.toByteArray()[n - 1] == '\n') {
                return buf.toString(StandardCharsets.ISO_8859_1);
            }
        }
        throw new IOException("请求头过大");
    }

    private void frameLoop(Conn c) {
        try {
            while (true) {
                Frame f = readFrame(c.in);
                if (!handleFrame(c, f)) break;
            }
        } catch (IOException e) {
            // 对端断开或协议错误，统一走清理
        } finally {
            closeConn(c, false, null);
        }
    }

    /** 处理一帧；返回 false 表示连接应结束 */
    private boolean handleFrame(Conn c, Frame f) throws IOException {
        c.lastReadAt = System.currentTimeMillis();
        switch (f.opcode) {
            case 0x8: { // Close：回礼后结束
                byte[] echo = f.payload.length >= 2 ? Arrays.copyOf(f.payload, 2) : new byte[]{0x03, (byte) 0xE8};
                try {
                    writeFrame(c, 0x8, echo);
                } catch (IOException ignored) {
                }
                return false;
            }
            case 0x9: // Ping → Pong（载荷原样回）
                writeFrame(c, 0xA, f.payload);
                return true;
            case 0xA: // Pong：lastReadAt 已更新
                return true;
            case 0x1: // 文本帧
            case 0x0: // 续帧
                if (f.opcode == 0x1 && f.fin) {
                    deliver(c, f.payload);
                    return true;
                }
                if (f.opcode == 0x1) {
                    c.msgBuf = new ByteArrayOutputStream();
                    c.msgBuf.write(f.payload);
                    return true;
                }
                if (c.msgBuf == null) throw new IOException("意外的续帧");
                c.msgBuf.write(f.payload);
                if (c.msgBuf.size() > MAX_MESSAGE) throw new IOException("消息过大");
                if (f.fin) {
                    byte[] all = c.msgBuf.toByteArray();
                    c.msgBuf = null;
                    deliver(c, all);
                }
                return true;
            default:
                throw new IOException("不支持的帧类型 opcode=" + f.opcode); // 含二进制帧 0x2
        }
    }

    private void deliver(Conn c, byte[] payload) {
        String text = new String(payload, StandardCharsets.UTF_8);
        try {
            handler.onMessage(c.id, text);
        } catch (Exception e) {
            // 消息处理出错不拖垮连接，交由上层自行记录
            System.out.println("[WS] 连接 " + c.id + " 消息处理出错：" + e);
        }
    }

    // ---------------- 帧编解码 ----------------

    private Frame readFrame(InputStream in) throws IOException {
        int b0 = in.read();
        int b1 = in.read();
        if (b0 < 0 || b1 < 0) throw new IOException("连接已关闭");
        boolean fin = (b0 & 0x80) != 0;
        int opcode = b0 & 0x0F;
        int len = b1 & 0x7F;
        if (len == 126) {
            len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xFF);
        }
        if ((b1 & 0x80) == 0) throw new IOException("客户端帧未掩码（协议要求必须掩码）");
        if (len > MAX_MESSAGE || len < 0) throw new IOException("帧载荷过大");
        if (opcode >= 0x8 && len > 125) throw new IOException("控制帧载荷超限");
        byte[] mask = readFull(in, 4);
        byte[] payload = readFull(in, len);
        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
        return new Frame(fin, opcode, payload);
    }

    private byte[] readFull(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new IOException("连接已关闭");
            off += r;
        }
        return b;
    }

    /** 服务端 → 客户端帧不掩码；写操作加锁（保活线程与读线程共用连接） */
    private void writeFrame(Conn c, int opcode, byte[] payload) throws IOException {
        ScheduledFuture<?> deadline = WRITE_DEADLINES.schedule(() -> closeSocket(c), WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        boolean locked = false;
        try {
            locked = c.writeLock.tryLock(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!locked || c.closed.get()) throw new IOException("WebSocket 发送已超时或连接已关闭");
            writeFrameLocked(c, opcode, payload);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("WebSocket 发送被中断", e);
        } finally {
            deadline.cancel(false);
            if (locked) c.writeLock.unlock();
        }
    }

    private void writeFrameLocked(Conn c, int opcode, byte[] payload) throws IOException {
        OutputStream out = c.out;
        out.write(0x80 | opcode);
        int n = payload.length;
        if (n < 126) {
            out.write(n);
        } else if (n < 65536) {
            out.write(126); out.write(n >>> 8); out.write(n & 0xFF);
        } else {
            out.write(127);
            for (int i = 7; i >= 0; i--) out.write((int) (((long) n >>> (8 * i)) & 0xFF));
        }
        out.write(payload);
        out.flush();
    }

    private static void closeSocket(Conn c) {
        try { c.socket.close(); } catch (IOException ignored) { }
    }

    /** 唯一的连接关闭出口：保证 Close 帧只发一次、onClose 只回调一次 */
    private void closeConn(Conn c, boolean sendClose, String reason) {
        if (!c.closed.compareAndSet(false, true)) return;
        conns.remove(c.id);
        // Never wait for another sender's lock. Closing its socket releases a blocked write.
        if (sendClose && c.writeLock.tryLock()) {
            ScheduledFuture<?> deadline = WRITE_DEADLINES.schedule(() -> closeSocket(c), CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            try {
            byte[] r = (reason == null ? "" : reason).getBytes(StandardCharsets.UTF_8);
            if (r.length > 100) {
                byte[] t = new byte[100];
                System.arraycopy(r, 0, t, 0, 100);
                r = t;
            }
            byte[] payload = new byte[2 + r.length];
            payload[0] = 0x03;
            payload[1] = (byte) 0xE8; // 1000 正常关闭
            System.arraycopy(r, 0, payload, 2, r.length);
            try {
                writeFrameLocked(c, 0x8, payload);
            } catch (IOException ignored) {
            }
            } finally {
                deadline.cancel(false);
                closeSocket(c);
                c.writeLock.unlock();
            }
        }
        closeSocket(c);
        try {
            handler.onClose(c.id);
        } catch (Exception e) {
            System.out.println("[WS] 连接 " + c.id + " onClose 回调出错：" + e);
        }
    }

    /** 空闲探活：超 30 秒发 Ping，超 75 秒强制断开 */
    private void sweepIdle() {
        try {
            long now = System.currentTimeMillis();
            for (Conn c : conns.values()) {
                long idle = now - c.lastReadAt;
                if (idle > IDLE_DROP_MS) {
                    closeConn(c, true, "心跳超时");
                } else if (idle > IDLE_PING_MS) {
                    try {
                        writeFrame(c, 0x9, new byte[0]);
                    } catch (IOException e) {
                        closeConn(c, false, null);
                    }
                }
            }
        } catch (Exception e) {
            System.out.println("[WS] 保活巡检出错：" + e);
        }
    }

    // ---------------- 数据结构 ----------------

    private static final class Conn {
        final long id;
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        final ReentrantLock writeLock = new ReentrantLock();
        /** 分片消息聚合缓冲（仅文本帧使用） */
        ByteArrayOutputStream msgBuf;
        volatile long lastReadAt;
        final AtomicBoolean closed = new AtomicBoolean();

        Conn(long id, Socket socket, InputStream in, OutputStream out) {
            this.id = id;
            this.socket = socket;
            this.in = in;
            this.out = out;
        }
    }

    private static final class Frame {
        final boolean fin;
        final int opcode;
        final byte[] payload;

        Frame(boolean fin, int opcode, byte[] payload) {
            this.fin = fin;
            this.opcode = opcode;
            this.payload = payload;
        }
    }
}
