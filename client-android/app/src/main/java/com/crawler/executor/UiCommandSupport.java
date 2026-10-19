package com.crawler.executor;

import org.json.JSONObject;
import java.util.Random;
import java.util.Set;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;

/** Selector and gesture geometry, independent of Android for deterministic JVM checks. */
public final class UiCommandSupport {
    private static final Set<String> STRINGS = new HashSet<>(Arrays.asList("text", "text_contains", "id", "desc", "desc_contains", "class_name"));
    private static final Set<String> BOOLEANS = new HashSet<>(Arrays.asList("editable", "enabled", "selected", "clickable", "visible"));
    private UiCommandSupport() {}

    public static JSONObject selector(String raw) {
        if (raw == null || raw.length() > 65536) throw new IllegalArgumentException("选择器 JSON 无效或过大");
        final JSONObject query;
        try { query = new JSONObject(raw); }
        catch (Exception failure) { throw new IllegalArgumentException("选择器必须是 JSON 对象", failure); }
        for (Iterator<String> keys = query.keys(); keys.hasNext();) {
            String key = keys.next();
            Object value = query.opt(key);
            if (STRINGS.contains(key)) {
                if (!(value instanceof String)) throw new IllegalArgumentException("选择器 " + key + " 必须是字符串");
            } else if (BOOLEANS.contains(key)) {
                if (!(value instanceof Boolean)) throw new IllegalArgumentException("选择器 " + key + " 必须是布尔值");
            } else throw new IllegalArgumentException("未知选择器字段：" + key);
        }
        return query;
    }

    public static boolean matches(JSONObject query, JSONObject node) {
        for (Iterator<String> keys = query.keys(); keys.hasNext();) {
            String key = keys.next();
            Object value = query.opt(key);
            if (key.equals("text_contains")) {
                if (!node.optString("text").contains((String) value)) return false;
            } else if (key.equals("desc_contains")) {
                if (!node.optString("desc").contains((String) value)) return false;
            } else if (!value.equals(node.opt(key))) return false;
        }
        return true;
    }

    public static final class Bounds {
        public final int left, top, right, bottom;
        public Bounds(int left, int top, int right, int bottom) {
            this.left = left; this.top = top; this.right = right; this.bottom = bottom;
        }
        public boolean valid() { return left < right && top < bottom; }
        public int centerX() { return (int) (left + ((long) right - left - 1) / 2); }
        public int centerY() { return (int) (top + ((long) bottom - top - 1) / 2); }
        public Bounds intersect(Bounds other) {
            return new Bounds(Math.max(left, other.left), Math.max(top, other.top),
                Math.min(right, other.right), Math.min(bottom, other.bottom));
        }
    }

    public static final class Point {
        public final int x, y;
        Point(int x, int y) { this.x = x; this.y = y; }
    }

    /** Pixel radius is bounded; coordinates use exclusive right/bottom edges like Android Rect. */
    public static Point point(int x, int y, int jitter, Bounds bounds, Random random) {
        if (jitter < 0 || jitter > 64) throw new IllegalArgumentException("随机像素半径必须为 0 到 64");
        if (!bounds.valid()) throw new IllegalArgumentException("手势可见范围为空");
        long baseX = Math.max(bounds.left, Math.min((long) bounds.right - 1, x));
        long baseY = Math.max(bounds.top, Math.min((long) bounds.bottom - 1, y));
        int dx = 0, dy = 0;
        if (jitter != 0) {
            do {
                dx = random.nextInt(jitter * 2 + 1) - jitter;
                dy = random.nextInt(jitter * 2 + 1) - jitter;
            } while (dx * dx + dy * dy > jitter * jitter);
        }
        return new Point((int) Math.max(bounds.left, Math.min((long) bounds.right - 1, baseX + dx)),
            (int) Math.max(bounds.top, Math.min((long) bounds.bottom - 1, baseY + dy)));
    }
}
