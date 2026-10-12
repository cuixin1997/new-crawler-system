package framework;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 极简 JSON 序列化/解析（零依赖）。支持 Map、Collection、数组、String、Number、Boolean、null，以及普通 Java 对象（按字段名输出）；read() 解析为 Map/List/String/Long/Double/Boolean/null */
public final class Json {

    private Json() {
    }

    public static String write(Object v) {
        StringBuilder sb = new StringBuilder();
        writeValue(sb, v);
        return sb.toString();
    }

    private static void writeValue(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
            return;
        }
        if (v instanceof String s) {
            writeString(sb, s);
            return;
        }
        if (v instanceof Boolean || v instanceof Number) {
            // JSON 标准不支持 NaN/Infinity，序列化为 null 保证输出始终是合法 JSON
            if ((v instanceof Double d && (d.isNaN() || d.isInfinite()))
                    || (v instanceof Float f && (f.isNaN() || f.isInfinite()))) {
                sb.append("null");
            } else {
                sb.append(v);
            }
            return;
        }
        if (v instanceof Character) {
            writeString(sb, String.valueOf(v));
            return;
        }
        if (v instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeString(sb, String.valueOf(e.getKey()));
                sb.append(':');
                writeValue(sb, e.getValue());
            }
            sb.append('}');
            return;
        }
        if (v instanceof Collection<?> c) {
            sb.append('[');
            boolean first = true;
            for (Object o : c) {
                if (!first) sb.append(',');
                first = false;
                writeValue(sb, o);
            }
            sb.append(']');
            return;
        }
        if (v.getClass().isArray()) {
            sb.append('[');
            int n = Array.getLength(v);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                writeValue(sb, Array.get(v, i));
            }
            sb.append(']');
            return;
        }
        // 普通 Java 对象：按字段名输出
        try {
            sb.append('{');
            boolean first = true;
            for (Class<?> c = v.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    int mod = f.getModifiers();
                    if (Modifier.isStatic(mod) || Modifier.isTransient(mod)) continue;
                    f.setAccessible(true);
                    if (!first) sb.append(',');
                    first = false;
                    writeString(sb, f.getName());
                    sb.append(':');
                    writeValue(sb, f.get(v));
                }
            }
            sb.append('}');
        } catch (IllegalAccessException e) {
            throw new RuntimeException("JSON 序列化失败: " + v.getClass().getName(), e);
        }
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
                }
            }
        }
        sb.append('"');
    }

    // ---------------- 反序列化（read） ----------------

    /**
     * 解析 JSON 字符串：对象转 Map（保持键序）、数组转 List、整数转 Long、小数转 Double。
     * 解析失败抛 IllegalArgumentException。
     */
    public static Object read(String s) {
        if (s == null) throw new IllegalArgumentException("JSON 内容为 null");
        P p = new P(s);
        p.ws();
        Object v = p.value();
        p.ws();
        if (p.i < p.n) throw p.err("尾部有多余字符");
        return v;
    }

    /** 便捷方法：解析为 Map（顶层必须是 JSON 对象），出错抛异常 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> readMap(String s) {
        Object v = read(s);
        if (!(v instanceof Map)) throw new IllegalArgumentException("顶层不是 JSON 对象");
        return (Map<String, Object>) v;
    }

    /** 递归下降解析器（仅本类使用） */
    private static final class P {
        final String s;
        final int n;
        int i = 0;

        P(String s) {
            this.s = s;
            this.n = s.length();
        }

        void ws() {
            while (i < n && Character.isWhitespace(s.charAt(i))) i++;
        }

        char peek() {
            if (i >= n) throw err("意外的输入结束");
            return s.charAt(i);
        }

        IllegalArgumentException err(String msg) {
            int pos = Math.min(i, n);
            return new IllegalArgumentException("JSON 解析错误（位置 " + pos + "）：" + msg + "，附近内容：\""
                    + s.substring(Math.max(0, pos - 10), Math.min(n, pos + 10)) + "\"");
        }

        Object value() {
            char c = peek();
            switch (c) {
                case '{': return obj();
                case '[': return arr();
                case '"': return str();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default: return num();
            }
        }

        void expect(String word) {
            if (!s.startsWith(word, i)) throw err("期望 " + word);
            i += word.length();
        }

        Map<String, Object> obj() {
            i++; // 跳过 {
            Map<String, Object> m = new LinkedHashMap<>();
            ws();
            if (peek() == '}') { i++; return m; }
            while (true) {
                ws();
                if (peek() != '"') throw err("对象的键必须是字符串");
                String k = str();
                ws();
                if (peek() != ':') throw err("缺少 :");
                i++;
                ws();
                m.put(k, value());
                ws();
                char c = peek();
                if (c == ',') { i++; continue; }
                if (c == '}') { i++; return m; }
                throw err("期望 , 或 }");
            }
        }

        List<Object> arr() {
            i++; // 跳过 [
            List<Object> l = new ArrayList<>();
            ws();
            if (peek() == ']') { i++; return l; }
            while (true) {
                ws();
                l.add(value());
                ws();
                char c = peek();
                if (c == ',') { i++; continue; }
                if (c == ']') { i++; return l; }
                throw err("期望 , 或 ]");
            }
        }

        String str() {
            StringBuilder sb = new StringBuilder();
            i++; // 跳过开头的 "
            while (i < n) {
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (i >= n) throw err("非法的转义");
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (i + 4 > n) throw err("非法的 \\u 转义");
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            } catch (NumberFormatException ex) {
                                throw err("非法的 \\u 转义");
                            }
                            i += 4;
                        }
                        default -> throw err("不支持的转义字符");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw err("字符串未闭合");
        }

        Object num() {
            int start = i;
            if (peek() == '-') i++;
            while (i < n && "0123456789+-.eE".indexOf(s.charAt(i)) >= 0) i++;
            String t = s.substring(start, i);
            if (t.isEmpty() || "-".equals(t)) throw err("非法的值");
            try {
                if (t.indexOf('.') < 0 && t.toLowerCase().indexOf('e') < 0) return Long.parseLong(t);
                return Double.parseDouble(t);
            } catch (NumberFormatException e) {
                throw err("非法的数字：" + t);
            }
        }
    }
}
