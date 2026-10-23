package com.crawler.executor.hook;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONObject;
import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.TimeZone;
import java.util.UUID;

/** Request metadata outbox in the target UID. It never stores URLs, headers or bodies. */
final class RequestCounter {
    private final HostIdentity host;
    private final HookRules rules;
    private SQLiteDatabase db;
    private volatile boolean enabled;
    private volatile String binding = "";
    private volatile String timezone = "Asia/Shanghai";
    private volatile boolean injected;
    private volatile boolean scopeInspectionFailed;

    RequestCounter(String dataDir, HostIdentity host, HookRules rules) {
        this.host = host;
        this.rules = rules;
        try {
            File data = new File(dataDir).getCanonicalFile();
            File directory = new File(data, "files/crawler-hook").getCanonicalFile();
            if (!data.isAbsolute() || !directory.getPath().startsWith(data.getPath() + File.separator)) return;
            if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) return;
            db = SQLiteDatabase.openOrCreateDatabase(new File(directory, "request-counts.db"), null);
            db.enableWriteAheadLogging();
            db.execSQL("CREATE TABLE IF NOT EXISTS events (id TEXT PRIMARY KEY,binding TEXT NOT NULL,at INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS settings (name TEXT PRIMARY KEY,value TEXT NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS losses (id TEXT PRIMARY KEY,binding TEXT NOT NULL,day TEXT NOT NULL,zone TEXT NOT NULL,at INTEGER NOT NULL,dropped INTEGER NOT NULL,UNIQUE(binding,day,zone))");
            binding = setting("binding", "");
            enabled = "1".equals(setting("enabled", "0"));
            timezone = setting("timezone", "Asia/Shanghai");
        } catch (Throwable ignored) { db = null; }
    }

    private String setting(String name, String fallback) {
        try (Cursor cursor = db.rawQuery("SELECT value FROM settings WHERE name = ?", new String[]{name})) {
            return cursor.moveToFirst() ? cursor.getString(0) : fallback;
        }
    }
    private void put(String key, String value) {
        ContentValues values = new ContentValues(); values.put("name", key); values.put("value", value);
        if (db.insertWithOnConflict("settings", null, values, SQLiteDatabase.CONFLICT_REPLACE) == -1) throw new IllegalStateException("counter settings write failed");
    }
    synchronized void configure(JSONObject config) {
        if (db == null || config == null) return;
        try {
            String nextBinding = config.optString("binding");
            if (!nextBinding.isEmpty() && !nextBinding.matches("[a-fA-F0-9-]{36}")) return;
            boolean nextEnabled = config.optBoolean("enabled");
            String nextZone = config.optString("timezone", "Asia/Shanghai");
            if (!new HashSet<>(Arrays.asList(TimeZone.getAvailableIDs())).contains(nextZone)) return;
            db.beginTransaction();
            try {
                put("binding", nextBinding); put("enabled", nextEnabled ? "1" : "0"); put("timezone", nextZone);
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
            binding = nextBinding; enabled = nextEnabled; timezone = nextZone;
        } catch (Throwable ignored) { loss(); }
    }
    synchronized void loss() {
        loss(binding, System.currentTimeMillis());
    }
    private void loss(String token, long at) {
        if (db == null) return;
        if (token.isEmpty()) return;
        try {
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT);
            format.setTimeZone(TimeZone.getTimeZone(timezone));
            String day = format.format(new Date(at));
            // Group unknown exchanges by their actual occurrence day, never the later sync day.
            db.beginTransaction();
            try {
                String id = UUID.randomUUID().toString(); long dropped = 0, firstAt = at;
                try (Cursor cursor = db.rawQuery("SELECT id,dropped,at FROM losses WHERE binding = ? AND day = ? AND zone = ?", new String[]{token,day,timezone})) {
                    if (cursor.moveToFirst()) { id = cursor.getString(0); dropped = cursor.getLong(1); firstAt = cursor.getLong(2); }
                }
                ContentValues values = new ContentValues(); values.put("id",id); values.put("binding",token);
                values.put("day",day); values.put("zone",timezone); values.put("at",firstAt); values.put("dropped",dropped+1);
                if (db.insertWithOnConflict("losses",null,values,SQLiteDatabase.CONFLICT_REPLACE) == -1) throw new IllegalStateException("counter loss write failed");
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
        catch (Throwable ignored) { db = null; }
    }

    /** Runs only for a request selected by the same live host/path rules as the mirror. */
    private void record() {
        String token, id; long at;
        synchronized (this) {
            if (db == null) return;
            // Target processes share this DB. A sleeping process must not keep an obsolete binding.
            binding = setting("binding", ""); enabled = "1".equals(setting("enabled", "0"));
            timezone = setting("timezone", "Asia/Shanghai");
            token = binding; if (!enabled || token.isEmpty()) return;
            id = UUID.randomUUID().toString(); at = System.currentTimeMillis();
            try {
                try (Cursor cursor = db.rawQuery("SELECT COUNT(*) FROM events", null)) {
                    if (cursor.moveToFirst() && cursor.getLong(0) >= 50000) { loss(token, at); return; }
                }
                ContentValues values = new ContentValues(); values.put("id", id); values.put("binding", token); values.put("at", at);
                db.insertOrThrow("events", null, values);
            } catch (Throwable ignored) {
                loss(token, at); return;
            }
        }
        // Fast loopback delivery counts before the original request; failure preserves the outbox.
        deliver(id, token, at);
    }
    private boolean deliver(String id, String token, long at) {
        try {
            JSONObject event = host.envelope("request_count").put("id", id).put("binding", token).put("ts", at);
            JSONObject result = new JSONObject(new String(HookTransport.postCounter(event.toString().getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8));
            if (!result.optBoolean("accepted")) return false;
            synchronized (this) { if (db != null) db.delete("events", "id = ?", new String[]{id}); }
            return true;
        } catch (Throwable ignored) { return false; }
    }
    void flush() {
        for (int i = 0; i < 100; i++) {
            String id, token, zone; long at;
            synchronized (this) {
                if (db == null) return;
                try (Cursor cursor = db.rawQuery("SELECT id,binding,zone,at FROM losses ORDER BY at,id LIMIT 1", null)) {
                    if (!cursor.moveToFirst()) break;
                    id = cursor.getString(0); token = cursor.getString(1); zone = cursor.getString(2); at = cursor.getLong(3);
                } catch (Throwable ignored) { return; }
            }
            try {
                JSONObject event = host.envelope("request_loss").put("id", id).put("binding", token).put("ts", at).put("timezone", zone);
                JSONObject reply = new JSONObject(new String(HookTransport.postCounter(event.toString().getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8));
                if (!reply.optBoolean("accepted")) return;
                synchronized (this) { if (db != null) db.delete("losses", "id = ?", new String[]{id}); }
            } catch (Throwable ignored) { return; }
        }
        for (int i = 0; i < 100; i++) {
            String id, token; long at;
            synchronized (this) {
                if (db == null) return;
                try (Cursor cursor = db.rawQuery("SELECT id,binding,at FROM events ORDER BY at,id LIMIT 1", null)) {
                    if (!cursor.moveToFirst()) return;
                    id = cursor.getString(0); token = cursor.getString(1); at = cursor.getLong(2);
                } catch (Throwable ignored) { return; }
            }
            if (!deliver(id, token, at)) return;
        }
    }
    synchronized void addStatus(JSONObject message) throws Exception {
        long pending = 0, dropped = 0;
        if (db != null) {
            binding = setting("binding", ""); enabled = "1".equals(setting("enabled", "0")); timezone = setting("timezone", "Asia/Shanghai");
            try (Cursor cursor = db.rawQuery("SELECT COUNT(*) FROM events", null)) { if (cursor.moveToFirst()) pending = cursor.getLong(0); }
            // Pending unknown-count reports stop automation until durably attributed in the executor.
            try (Cursor cursor = db.rawQuery("SELECT COUNT(*) FROM losses", null)) { if (cursor.moveToFirst()) dropped = cursor.getLong(0); }
        }
        boolean scopeReady = db != null && declaredScope(rules.current()) && !scopeInspectionFailed;
        message.put("counterReady", db != null && injected && enabled && !binding.isEmpty() && scopeReady)
            .put("counterMode", "hook-rules-v1")
            .put("counterScopeReady", scopeReady)
            .put("counterBinding", binding).put("counterPending", pending).put("counterDropped", dropped);
    }

    Object interceptor(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> type = Class.forName("okhttp3.Interceptor", false, loader);
        Class<?> chain = Class.forName("okhttp3.Interceptor$Chain", false, loader);
        Method request = chain.getMethod("request");
        Class<?> requestType = Class.forName("okhttp3.Request", false, loader);
        Method proceed = chain.getMethod("proceed", requestType);
        Method url;
        try { url = requestType.getMethod("url"); }
        catch (ReflectiveOperationException failure) { scopeInspectionFailed = true; throw failure; }
        InvocationHandler handler = new CounterHandler(request, proceed, url);
        injected = true;
        return Proxy.newProxyInstance(loader, new Class<?>[]{type}, handler);
    }
    static boolean owns(Object object) {
        return object != null && Proxy.isProxyClass(object.getClass()) && Proxy.getInvocationHandler(object) instanceof CounterHandler;
    }
    private static boolean declaredScope(HookRules.Snapshot snapshot) {
        // Legacy mirror-all and an empty rule set are not an explicitly selected request scope.
        return snapshot != null && snapshot.rules != null && !snapshot.rules.isEmpty();
    }
    private final class CounterHandler implements InvocationHandler {
        private final Method request, proceed, url;
        CounterHandler(Method request, Method proceed, Method url) { this.request = request; this.proceed = proceed; this.url = url; }
        @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                if (method.getName().equals("toString")) return "CxHookRequestCounter";
                if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                if (method.getName().equals("equals")) return proxy == args[0];
            }
            if (!method.getName().equals("intercept")) throw new UnsupportedOperationException(method.getName());
            try {
                Object originalRequest = request.invoke(args[0]);
                HookRules.Snapshot snapshot = rules.current();
                if (declaredScope(snapshot)) {
                    boolean selected = false;
                    try {
                        Object address = url.invoke(originalRequest);
                        if (address == null) scopeInspectionFailed = true;
                        else selected = snapshot.limit(address.toString()) > 0;
                    } catch (Throwable ignored) {
                        // We cannot attribute an unreadable URL to the selected scope. Do not
                        // invent a loss event, but never report this process's counter as ready.
                        scopeInspectionFailed = true;
                    }
                    if (selected) try { record(); } catch (Throwable ignored) { loss(); }
                }
                return proceed.invoke(args[0], originalRequest);
            } catch (InvocationTargetException wrapped) { throw wrapped.getCause(); }
        }
    }
}
