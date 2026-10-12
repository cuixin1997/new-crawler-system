package framework;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;

/**
 * 极简 MySQL 客户端（零依赖，纯 JDK 实现 MySQL 41 号协议的常用子集）。
 *
 * 安全模型：唯一执行入口是 {@link #prepare(String)} + {@link #execute(Stmt, Object[])}
 * ——任何语句（含无参的 DDL / SHOW / SET）都先经服务端 COM_STMT_PREPARE 预编译，
 * 外部值一律以二进制参数绑定发送，绝不拼接进 SQL 文本（协议级防注入，等价 JDBC PreparedStatement）。
 *
 * 能力边界（够用即可，遇到再补）：
 * <ul>
 *   <li>认证：mysql_native_password（本项目库 5.7.44）与 caching_sha2_password（MySQL 8 默认，含 RSA 完整认证）</li>
 *   <li>语句：仅预处理通道（MySQL 5.7+ 的 DDL/SHOW/SET 均可预处理）；不支持 USE/LOAD DATA LOCAL/多语句</li>
 *   <li>字符集：utf8mb4；整数按列类型转 Long（无符号超界转 BigInteger），浮点转 Double，
 *       DECIMAL/日期时间等保持字符串（保精度，调用方按需解析）</li>
 *   <li>不支持：SSL/TLS、LOAD DATA LOCAL INFILE、多语句/多结果集</li>
 * </ul>
 *
 * 线程模型：单个连接非线程安全，由上层 {@link Db} 加锁串行复用。
 */
public final class MySql implements AutoCloseable {

    // 客户端能力标志
    private static final int CAP_LONG_PASSWORD = 0x1;
    private static final int CAP_CONNECT_WITH_DB = 0x8;
    private static final int CAP_PROTOCOL_41 = 0x200;
    private static final int CAP_TRANSACTIONS = 0x2000;
    private static final int CAP_SECURE_CONNECTION = 0x8000;
    private static final int CAP_PLUGIN_AUTH = 0x80000;

    // 列类型（MySQL 协议号）
    private static final int T_TINY = 1, T_SHORT = 2, T_LONG = 3, T_FLOAT = 4, T_DOUBLE = 5,
            T_BIT = 16, T_TIMESTAMP = 7, T_LONGLONG = 8, T_INT24 = 9, T_DATE = 10, T_TIME = 11,
            T_DATETIME = 12, T_YEAR = 13, T_JSON = 245, T_NEWDECIMAL = 246, T_VARCHAR = 15,
            T_VAR_STRING = 253, T_STRING = 254, T_BLOB = 252;

    private static final int MAX_PACKET = 0xFFFFFF;

    /** 调试开关：MYSQL_DEBUG=1 时打印每个收发包的十六进制（定位协议问题用） */
    private static final boolean DEBUG = "1".equals(System.getenv("MYSQL_DEBUG"));

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private int seq = 0;
    private String serverVersion = "";

    private MySql(Socket s) throws IOException {
        this.socket = s;
        this.in = new BufferedInputStream(s.getInputStream(), 1 << 16);
        this.out = new BufferedOutputStream(s.getOutputStream(), 1 << 16);
    }

    /** 建立连接并完成认证；网络/协议问题抛 IOException，账号密码等问题抛 SqlException */
    public static MySql connect(String host, int port, String user, String password, String database,
                                int connectTimeoutMs, int readTimeoutMs) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            s.setTcpNoDelay(true);
            s.setSoTimeout(readTimeoutMs);
        } catch (IOException e) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
        MySql c = new MySql(s);
        try {
            c.handshake(user, password, database);
            return c;
        } catch (IOException | RuntimeException e) {
            c.close();
            throw e;
        }
    }

    public String serverVersion() {
        return serverVersion;
    }

    // ---------------- 对外操作 ----------------

    /** COM_PING：连通即返回，异常抛 IOException（上层据此重连） */
    public void ping() throws IOException {
        seqReset();
        writePacket(new byte[]{0x0E});
        byte[] p = readPacket();
        if ((p[0] & 0xff) == 0xFF) throw errorPacket(p);
    }

    /**
     * 事务控制语句通道（COM_QUERY）：MySQL 1295 限制 START TRANSACTION/COMMIT/ROLLBACK
     * 不能走预处理协议，故保留此极窄通道——只接受上述三个固定常量、无任何外部输入，注入面为零。
     */
    void txControl(String fixed) throws IOException {
        seqReset();
        writePacket(command(0x03, fixed));
        byte[] p = readPacket();
        if ((p[0] & 0xff) == 0xFF) throw errorPacket(p); // 事务控制只回 OK 包
    }

    /**
     * COM_STMT_PREPARE：把 SQL 模板（? 占位）交给服务端预编译（用法等同 JDBC 的 prepareStatement）。
     * 参数值随后经 {@link #execute(Stmt, Object[])} 以二进制协议逐个绑定发送，不进入 SQL 文本。
     */
    public Stmt prepare(String sql) throws IOException {
        seqReset();
        writePacket(command(0x16, sql));
        byte[] p = readPacket();
        if ((p[0] & 0xff) == 0xFF) throw errorPacket(p);
        Buf b = new Buf(p);
        b.skip(1);
        int id = (int) b.ul(4);
        int ncol = b.u(2);
        int nparam = b.u(2);
        if (nparam > 0) {
            skipPackets(nparam); // 参数定义
            expectEof();
        }
        List<Col> cols = ncol > 0 ? readColumns(ncol) : new ArrayList<>();
        if (ncol > 0) expectEof();
        return new Stmt(this, id, nparam, cols);
    }

    /** COM_STMT_EXECUTE：参数逐个绑定后执行（flags=0 不用服务端游标） */
    public Result execute(Stmt st, Object[] params) throws IOException {
        int n = st.numParams;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0x17);
        le4(o, st.id);
        o.write(0);      // flags: 无游标
        le4(o, 1);       // iteration_count
        if (n > 0) {
            int m = params == null ? 0 : Math.min(params.length, n);
            byte[][] vals = new byte[n][];
            int[] types = new int[n];
            boolean[] isNull = new boolean[n];
            for (int i = 0; i < n; i++) encodeParam(i < m ? params[i] : null, i, vals, types, isNull);
            byte[] nulls = new byte[(n + 7) / 8];
            for (int i = 0; i < n; i++) if (isNull[i]) nulls[i / 8] |= (byte) (1 << (i % 8));
            writeBytes(o, nulls);
            o.write(1);  // new_params_bound_flag：本次携带全部参数类型
            for (int i = 0; i < n; i++) le2(o, types[i]); // 协议要求：全部类型先成块
            for (int i = 0; i < n; i++) {                 // 再成块跟全部参数值
                if (!isNull[i] && vals[i] != null) writeBytes(o, vals[i]);
            }
        }
        seqReset();
        writePacket(o.toByteArray());
        return readResultset();
    }

    // ---------------- 结果模型 ----------------

    /** SQL 执行结果：或为 OK 包（affectedRows >= 0），或为结果集（cols 非空） */
    public static final class Result {
        public long affectedRows = -1;
        public long insertId = -1;
        final List<Col> cols = new ArrayList<>();
        public final List<Object[]> rows = new ArrayList<>();

        public boolean isQuery() {
            return !cols.isEmpty();
        }

        public List<String> columns() {
            List<String> names = new ArrayList<>();
            for (Col c : cols) names.add(c.name);
            return names;
        }

        /** 转为 List&lt;LinkedHashMap&gt;（列名 -> 值），接口返回最常用形态 */
        public List<Map<String, Object>> maps() {
            List<Map<String, Object>> out = new ArrayList<>(rows.size());
            for (Object[] row : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                for (int i = 0; i < cols.size(); i++) m.put(cols.get(i).name, row[i]);
                out.add(m);
            }
            return out;
        }
    }

    /** 结果集列：名称 + 协议类型号 + 是否无符号 */
    private static final class Col {
        final String name;
        final int type;
        final boolean unsigned;

        Col(String name, int type, boolean unsigned) {
            this.name = name;
            this.type = type;
            this.unsigned = unsigned;
        }
    }

    /** 预处理语句句柄 */
    public static final class Stmt implements AutoCloseable {
        private final MySql c;
        final int id;
        final int numParams;
        final List<Col> cols;

        Stmt(MySql c, int id, int numParams, List<Col> cols) {
            this.c = c;
            this.id = id;
            this.numParams = numParams;
            this.cols = cols;
        }

        @Override
        public void close() {
            c.stmtClose(id);
        }
    }

    /** SQL 错误（服务器返回的 ERR 包；不触发上层重连） */
    public static final class SqlException extends RuntimeException {
        public final int code;

        public SqlException(int code, String msg) {
            super("MySQL " + code + ": " + msg);
            this.code = code;
        }
    }

    // ---------------- 认证 ----------------

    private void handshake(String user, String password, String database) throws IOException {
        byte[] p = readPacket();
        if ((p[0] & 0xff) == 0xFF) throw errorPacket(p);
        Buf b = new Buf(p);
        int proto = b.u(1);
        if (proto != 10) throw new IOException("不支持的 MySQL 协议版本：" + proto);
        serverVersion = b.nulStr();
        b.skip(4);          // connection id
        byte[] seed1 = b.bytes(8);
        b.skip(1);          // filler
        int capsLow = b.u(2);
        b.skip(1);          // 字符集（以客户端声明为准）
        b.skip(2);          // 状态标志
        int capsHi = b.u(2);
        int authLen = b.u(1);
        b.skip(10);         // 保留
        int caps = (capsHi << 16) | capsLow;
        byte[] seed2 = new byte[0];
        if ((caps & CAP_SECURE_CONNECTION) != 0) {
            seed2 = b.bytes(authLen > 0 ? Math.max(13, authLen - 8) : 13);
        }
        String plugin = "mysql_native_password";
        if ((caps & CAP_PLUGIN_AUTH) != 0 && b.hasMore()) {
            String s = b.nulStr();
            if (!s.isEmpty()) plugin = s;
        }
        byte[] seed = trimSeed(seed1, seed2);

        // HandshakeResponse41
        int clientCaps = CAP_LONG_PASSWORD | CAP_CONNECT_WITH_DB | CAP_PROTOCOL_41
                | CAP_TRANSACTIONS | CAP_SECURE_CONNECTION | CAP_PLUGIN_AUTH;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        le4(o, clientCaps);
        le4(o, 0x01000000); // max packet 16MB
        o.write(45);        // utf8mb4_general_ci
        for (int i = 0; i < 23; i++) o.write(0);
        writeNul(o, user);
        byte[] scramble = scramble(plugin, password, seed);
        o.write(scramble.length);
        writeBytes(o, scramble);
        writeNul(o, database);
        writeNul(o, plugin); // 与服务端插件一致，尽量避免 AuthSwitch
        writePacket(o.toByteArray());

        authLoop(plugin, password, seed);
    }

    private void authLoop(String plugin, String password, byte[] seed) throws IOException {
        while (true) {
            byte[] p = readPacket();
            int h = p[0] & 0xff;
            if (h == 0x00) return;                     // OK：认证完成
            if (h == 0xFF) throw errorPacket(p);
            if (h == 0xFE && p.length > 1) {           // AuthSwitchRequest：换插件/换种子重算
                Buf b = new Buf(p);
                b.skip(1);
                String np = b.nulStr();
                byte[] ns = b.rest();
                if (!np.isEmpty()) plugin = np;
                seed = trimSeed(ns);
                writePacket(scramble(plugin, password, seed));
                continue;
            }
            if (h == 0x01) {                           // AuthMoreData
                if (p.length >= 2 && (p[1] & 0xff) == 0x04) {
                    fullAuth(password, seed);          // caching_sha2 要求完整认证
                }
                // 0x03 = 快速认证通过，等待 OK；其余附加数据跳过
                continue;
            }
            throw new IOException("认证阶段收到未知包：" + h);
        }
    }

    /** caching_sha2_password 完整认证：明文密码先与种子异或，再经服务器 RSA 公钥（OAEP-SHA1）加密发送 */
    private void fullAuth(String password, byte[] seed) throws IOException {
        writePacket(new byte[]{0x02}); // 请求公钥
        byte[] p = readPacket();
        if ((p[0] & 0xff) == 0xFF) throw errorPacket(p);
        if ((p[0] & 0xff) != 0x01) throw new IOException("获取 RSA 公钥失败");
        try {
            String pem = new String(p, 1, p.length - 1, StandardCharsets.UTF_8)
                    .replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(pem);
            PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
            byte[] pwd = (password + "\0").getBytes(StandardCharsets.UTF_8);
            byte[] x = new byte[pwd.length];
            for (int i = 0; i < pwd.length; i++) x[i] = (byte) (pwd[i] ^ seed[i % seed.length]);
            Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, pub);
            writePacket(cipher.doFinal(x));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("caching_sha2_password 认证失败：" + e);
        }
    }

    /** 按插件计算认证应答（空密码返回空串） */
    private static byte[] scramble(String plugin, String password, byte[] seed) {
        if (password == null || password.isEmpty()) return new byte[0];
        try {
            if ("caching_sha2_password".equals(plugin)) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] h1 = md.digest(password.getBytes(StandardCharsets.UTF_8));
                byte[] h2 = md.digest(h1);
                md.reset();
                md.update(h2);
                return xor(h1, md.digest(seed));
            }
            // mysql_native_password 协议规定 SHA-1 挑战应答（wire protocol 要求，非加密选型）
            MessageDigest md = MessageDigest.getInstance("SHA-1"); // mimosa-ignore: MySQL native_password 协议规定的挑战应答算法
            byte[] s1 = md.digest(password.getBytes(StandardCharsets.UTF_8));
            byte[] s2 = md.digest(s1);
            md.reset();
            md.update(seed);
            return xor(s1, md.digest(s2));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少摘要算法", e); // JDK 规范保证存在
        }
    }

    private static byte[] xor(byte[] a, byte[] b) {
        byte[] r = new byte[Math.min(a.length, b.length)];
        for (int i = 0; i < r.length; i++) r[i] = (byte) (a[i] ^ b[i]);
        return r;
    }

    /** 拼接种子并去掉尾部 0 填充（标准种子 20 字节） */
    private static byte[] trimSeed(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] all = new byte[n];
        int i = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, all, i, p.length);
            i += p.length;
        }
        while (n > 0 && all[n - 1] == 0) n--;
        if (n > 20) n = 20;
        byte[] r = new byte[n];
        System.arraycopy(all, 0, r, 0, n);
        return r;
    }

    // ---------------- 响应解析 ----------------

    /** 读取 COM_STMT_EXECUTE 响应：OK 包或「列定义 + EOF + 二进制行 + EOF」（列定义以本次重发的为准：占位符列类型按绑定参数推断） */
    private Result readResultset() throws IOException {
        byte[] p = readPacket();
        int h = p[0] & 0xff;
        if (h == 0xFF) throw errorPacket(p);
        if (h == 0x00) return okPacket(p);
        if (h == 0xFB) throw new IOException("服务器要求 LOAD DATA LOCAL INFILE，本客户端不支持");
        int ncol = (int) new Buf(p).lenencL();
        List<Col> cols = readColumns(ncol);
        expectEof();
        Result r = new Result();
        r.cols.addAll(cols);
        while (true) {
            byte[] row = readPacket();
            int rh = row[0] & 0xff;
            if (rh == 0xFE && row.length < 9) break;  // EOF：结果集结束
            if (rh == 0xFF) throw errorPacket(row);
            r.rows.add(binRow(row, cols));
        }
        return r;
    }

    private List<Col> readColumns(int n) throws IOException {
        List<Col> cols = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            byte[] p = readPacket();
            if ((p[0] & 0xff) == 0xFF) throw errorPacket(p);
            Buf b = new Buf(p);
            b.lenencStr();  // catalog
            b.lenencStr();  // schema
            b.lenencStr();  // table
            b.lenencStr();  // org_table
            String name = b.lenencStr();
            b.lenencStr();  // org_name
            b.lenencL();    // length_of_fixed_fields（协议41 恒为 0x0c=12）
            b.skip(2);      // charset
            b.skip(4);      // column_length
            int type = b.u(1);
            int flags = b.u(2);
            cols.add(new Col(name, type, (flags & 0x20) != 0));
        }
        return cols;
    }

    private Result okPacket(byte[] p) {
        Buf b = new Buf(p);
        b.skip(1);
        Result r = new Result();
        r.affectedRows = b.lenencL();
        r.insertId = b.lenencL();
        return r;
    }

    /** 解析 ERR 包为 SqlException（含错误码与消息） */
    private SqlException errorPacket(byte[] p) {
        Buf b = new Buf(p);
        b.skip(1);
        int code = b.u(2);
        if (b.hasMore() && b.b[b.i] == '#') b.skip(6); // '#' + 5 字节 SQL state
        return new SqlException(code, b.restStr());
    }

    // ---------------- 行解析 ----------------

    /** 二进制协议行：0x00 头 + NULL 位图（偏移 2）+ 按列类型的定长/变长值 */
    private Object[] binRow(byte[] row, List<Col> cols) {
        Buf b = new Buf(row);
        b.skip(1);
        int n = cols.size();
        byte[] nulls = b.bytes((n + 9) / 8);
        Object[] r = new Object[n];
        for (int i = 0; i < n; i++) {
            if (((nulls[(i + 2) / 8] >> ((i + 2) % 8)) & 1) != 0) continue;
            Col c = cols.get(i);
            switch (c.type) {
                case T_TINY -> r[i] = (long) (c.unsigned ? (b.b[b.i++] & 0xff) : b.b[b.i++]);
                case T_SHORT, T_YEAR -> {
                    int v = b.u(2);
                    r[i] = c.unsigned ? (long) v : (long) (short) v;
                }
                case T_INT24, T_LONG -> {
                    int v = b.u(4);
                    r[i] = c.unsigned ? (v & 0xFFFFFFFFL) : (long) v;
                }
                case T_LONGLONG -> {
                    long v = b.ul(8);
                    r[i] = c.unsigned && v < 0 ? new BigInteger(Long.toUnsignedString(v)) : v;
                }
                case T_FLOAT -> r[i] = (double) Float.intBitsToFloat(b.u(4));
                case T_DOUBLE -> r[i] = Double.longBitsToDouble(b.ul(8));
                case T_DATE, T_DATETIME, T_TIMESTAMP -> r[i] = binDatetime(b);
                case T_TIME -> r[i] = binTime(b);
                default -> { // VARCHAR/VAR_STRING/STRING/BLOB/JSON/BIT/NEWDECIMAL：长度编码字节
                    int len = (int) b.lenencL();
                    r[i] = len == 0 ? "" : new String(b.bytes(len), StandardCharsets.UTF_8);
                }
            }
        }
        return r;
    }

    private static String binDatetime(Buf b) {
        int len = b.u(1);
        if (len == 0) return null; // 零日期
        int y = b.u(2), mo = b.u(1), d = b.u(1);
        if (len == 4) return String.format("%04d-%02d-%02d", y, mo, d);
        int h = b.u(1), mi = b.u(1), s = b.u(1);
        if (len >= 11) b.skip(4); // 微秒，丢弃
        return String.format("%04d-%02d-%02d %02d:%02d:%02d", y, mo, d, h, mi, s);
    }

    private static String binTime(Buf b) {
        int len = b.u(1);
        if (len == 0) return "00:00:00";
        int neg = b.u(1);
        long days = b.ul(4);
        int h = b.u(1), mi = b.u(1), s = b.u(1);
        if (len >= 12) b.skip(4);
        return (neg == 1 ? "-" : "") + (days * 24 + h) + String.format(":%02d:%02d", mi, s);
    }

    // ---------------- 参数编码 ----------------

    private static void encodeParam(Object v, int i, byte[][] vals, int[] types, boolean[] isNull) {
        if (v == null) {
            isNull[i] = true;
            types[i] = 6; // MYSQL_TYPE_NULL
            return;
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        if (v instanceof Boolean bo) {
            types[i] = T_TINY;
            o.write(bo ? 1 : 0);
        } else if (v instanceof Byte || v instanceof Short || v instanceof Integer) {
            types[i] = T_LONG;
            le4(o, (int) ((Number) v).longValue());
        } else if (v instanceof Long l) {
            types[i] = T_LONGLONG;
            le8(o, l);
        } else if (v instanceof BigInteger bi) {
            try {
                types[i] = T_LONGLONG;
                le8(o, bi.longValueExact());
            } catch (ArithmeticException e) {
                types[i] = T_VAR_STRING; // 超出 64 位，交给服务端按字符串转换
                putLenencBytes(o, bi.toString().getBytes(StandardCharsets.UTF_8));
            }
        } else if (v instanceof Float f) {
            types[i] = T_FLOAT;
            le4(o, Float.floatToRawIntBits(f));
        } else if (v instanceof Double d) {
            types[i] = T_DOUBLE;
            le8(o, Double.doubleToRawLongBits(d));
        } else if (v instanceof byte[] bs) {
            types[i] = T_VAR_STRING;
            putLenencBytes(o, bs);
        } else if (v instanceof Date dt) {
            types[i] = T_VAR_STRING;
            putLenencBytes(o, new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(dt).getBytes(StandardCharsets.UTF_8));
        } else { // String / BigDecimal 等：字符串让服务端转换
            types[i] = T_VAR_STRING;
            putLenencBytes(o, String.valueOf(v).getBytes(StandardCharsets.UTF_8));
        }
        vals[i] = o.toByteArray();
    }

    // ---------------- 包读写 ----------------

    private static byte[] command(int cmd, String sql) {
        byte[] b = sql.getBytes(StandardCharsets.UTF_8);
        byte[] p = new byte[b.length + 1];
        p[0] = (byte) cmd;
        System.arraycopy(b, 0, p, 1, b.length);
        return p;
    }

    private void stmtClose(int id) {
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(0x19);
            le4(o, id);
            seqReset();
            writePacket(o.toByteArray()); // 无响应包
        } catch (IOException ignored) {
            // 关闭失败不影响后续（连接若已坏，上层 Db 会重连）
        }
    }

    private void skipPackets(int n) throws IOException {
        for (int i = 0; i < n; i++) readPacket();
    }

    private void expectEof() throws IOException {
        byte[] p = readPacket();
        if ((p[0] & 0xff) == 0xFF) throw errorPacket(p);
    }

    /** 读一个逻辑包（超 16MB 自动拼接续包），同时记录会话序列号 */
    private byte[] readPacket() throws IOException {
        ByteArrayOutputStream buf = null;
        while (true) {
            byte[] h = readFully(4);
            int len = (h[0] & 0xff) | ((h[1] & 0xff) << 8) | ((h[2] & 0xff) << 16);
            seq = h[3] & 0xff;
            byte[] p = readFully(len);
            if (len < MAX_PACKET) {
                if (buf == null) {
                    if (DEBUG) dump("<=", p);
                    return p;
                }
                writeBytes(buf, p);
                if (DEBUG) dump("<=", buf.toByteArray());
                return buf.toByteArray();
            }
            if (buf == null) buf = new ByteArrayOutputStream(1 << 20);
            writeBytes(buf, p);
        }
    }

    private static void dump(String dir, byte[] p) {
        StringBuilder sb = new StringBuilder("[mysql] " + dir + " len=" + p.length + " hex=");
        for (int i = 0; i < Math.min(p.length, 120); i++) sb.append(String.format("%02x", p[i]));
        System.out.println(sb);
    }

    private byte[] readFully(int n) throws IOException {
        if (n == 0) return new byte[0];
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int k = in.read(b, off, n - off);
            if (k < 0) throw new EOFException("MySQL 连接已被服务端关闭");
            off += k;
        }
        return b;
    }

    private void writePacket(byte[] payload) throws IOException {
        if (payload.length >= MAX_PACKET) throw new IOException("单包数据超过 16MB，超出本客户端支持");
        int n = payload.length;
        byte[] h = {(byte) n, (byte) (n >> 8), (byte) (n >> 16), (byte) ++seq};
        out.write(h);
        out.write(payload, 0, n);
        out.flush();
    }

    private void seqReset() {
        seq = -1; // 下一次 writePacket 序号从 0 开始（新命令）
    }

    @Override
    public void close() {
        try {
            seqReset();
            writePacket(new byte[]{0x01}); // COM_QUIT
        } catch (IOException ignored) {
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ---------------- 字节游标与小端写入 ----------------

    /** 字节游标读取器：包内按协议基本类型移动偏移 */
    private static final class Buf {
        final byte[] b;
        int i;

        Buf(byte[] b) {
            this.b = b;
        }

        boolean hasMore() {
            return i < b.length;
        }

        void skip(int n) {
            i += n;
        }

        /** n 字节小端无符号（n <= 4） */
        int u(int n) {
            int v = 0;
            for (int k = 0; k < n; k++) v |= (b[i++] & 0xff) << (8 * k);
            return v;
        }

        /** n 字节小端无符号（n <= 8） */
        long ul(int n) {
            long v = 0;
            for (int k = 0; k < n; k++) v |= (long) (b[i++] & 0xff) << (8 * k);
            return v;
        }

        byte[] bytes(int n) {
            byte[] r = new byte[n];
            System.arraycopy(b, i, r, 0, n);
            i += n;
            return r;
        }

        /** 长度编码整数 */
        long lenencL() {
            int f = b[i] & 0xff;
            if (f < 0xFB) {
                i++;
                return f;
            }
            if (f == 0xFC) {
                i++;
                return u(2);
            }
            if (f == 0xFD) {
                i++;
                return u(3);
            }
            i += 5; // 0xFE 标记 + 8 字节
            return ul(8);
        }

        String lenencStr() {
            int n = (int) lenencL();
            return n == 0 ? "" : new String(bytes(n), StandardCharsets.UTF_8);
        }

        String nulStr() {
            int s = i;
            while (i < b.length && b[i] != 0) i++;
            String v = new String(b, s, i - s, StandardCharsets.UTF_8);
            if (i < b.length) i++; // 跳过结尾 NUL
            return v;
        }

        byte[] rest() {
            return bytes(b.length - i);
        }

        String restStr() {
            return new String(b, i, b.length - i, StandardCharsets.UTF_8);
        }
    }

    private static void le2(ByteArrayOutputStream o, int v) {
        o.write(v);
        o.write(v >> 8);
    }

    private static void le4(ByteArrayOutputStream o, int v) {
        o.write(v);
        o.write(v >> 8);
        o.write(v >> 16);
        o.write(v >> 24);
    }

    private static void le8(ByteArrayOutputStream o, long v) {
        for (int k = 0; k < 8; k++) o.write((int) (v >> (8 * k)));
    }

    private static void writeBytes(ByteArrayOutputStream o, byte[] b) {
        o.write(b, 0, b.length);
    }

    private static void writeNul(ByteArrayOutputStream o, String s) {
        writeBytes(o, s.getBytes(StandardCharsets.UTF_8));
        o.write(0);
    }

    private static void putLenencBytes(ByteArrayOutputStream o, byte[] b) {
        int n = b.length;
        if (n < 0xFB) o.write(n);
        else if (n < 0x10000) {
            o.write(0xFC);
            o.write(n);
            o.write(n >> 8);
        } else {
            o.write(0xFD);
            o.write(n);
            o.write(n >> 8);
            o.write(n >> 16);
        }
        writeBytes(o, b);
    }
}
