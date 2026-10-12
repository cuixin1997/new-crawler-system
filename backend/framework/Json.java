package framework;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Map;

/** 极简 JSON 序列化（零依赖）。支持 Map、Collection、数组、String、Number、Boolean、null，以及普通 Java 对象（按字段名输出） */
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
}
