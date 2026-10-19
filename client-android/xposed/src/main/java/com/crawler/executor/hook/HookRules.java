package com.crawler.executor.hook;

import android.system.Os;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Immutable, process-local rules; the only disk data is a validated configuration snapshot. */
final class HookRules {
    static final int MAX_BODY_BYTES = 20 * 1024 * 1024;
    static final int MAX_CONFIG_BYTES = 256 * 1024;
    static final int MAX_RULES = 256;

    private volatile Snapshot current = Snapshot.legacy();
    private File cacheFile;
    private File dataDirectory;
    private String app;

    Snapshot current() { return current; }

    /** Called only with the host's first ApplicationInfo.dataDir, never a shared package's dir. */
    synchronized void restore(String dataDir, String packageName) {
        if (app != null) return;
        app = packageName;
        try {
            if (!new File(dataDir).isAbsolute()) return;
            File data = new File(dataDir).getCanonicalFile();
            if (!data.isAbsolute() || !data.isDirectory() || data.getParentFile() == null) return;
            File directory = new File(data, "files/crawler-hook").getCanonicalFile();
            if (!directory.getPath().startsWith(data.getPath() + File.separator)) return;
            dataDirectory = data;
            cacheFile = new File(directory, "rules-v1.json");
            if (!cacheFile.isFile()) return;
            if (!cacheFile.getCanonicalFile().getParentFile().equals(directory)) return;
            byte[] bytes = readLimited(cacheFile);
            JSONObject saved = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            if (!packageName.equals(saved.optString("app"))) return;
            current = Snapshot.parse(saved);
        } catch (Throwable ignored) {
            // A missing/invalid cache never prevents the host App from starting.
        }
    }

    synchronized void apply(JSONObject response) throws Exception {
        Snapshot updated = Snapshot.parse(response);
        boolean changed = !updated.json().toString().equals(current.json().toString());
        current = updated;
        if (changed) persist(updated);
    }

    private void persist(Snapshot snapshot) {
        if (cacheFile == null || app == null) return;
        File temporary = null;
        try {
            File directory = cacheFile.getParentFile();
            if (!directory.getCanonicalFile().equals(directory)
                    || !directory.getPath().startsWith(dataDirectory.getPath() + File.separator)) return;
            if (!directory.isDirectory() && !directory.mkdirs()) return;
            directory.setReadable(false, false);
            directory.setWritable(false, false);
            directory.setExecutable(false, false);
            directory.setReadable(true, true);
            directory.setWritable(true, true);
            directory.setExecutable(true, true);
            byte[] bytes = snapshot.json().put("app", app).toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_CONFIG_BYTES) return;
            temporary = new File(directory, "rules-v1-" + UUID.randomUUID() + ".tmp");
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                temporary.setReadable(false, false);
                temporary.setWritable(false, false);
                temporary.setReadable(true, true);
                temporary.setWritable(true, true);
                output.write(bytes);
                output.getFD().sync();
            }
            // Both paths are in the same private directory; POSIX rename atomically replaces.
            Os.rename(temporary.getAbsolutePath(), cacheFile.getAbsolutePath());
        } catch (Exception ignored) {
            // Applying valid live rules remains useful even when the host storage is unavailable.
        } finally {
            if (temporary != null) temporary.delete();
        }
    }

    private static byte[] readLimited(File file) throws IOException {
        if (file.length() > MAX_CONFIG_BYTES) throw new IOException("configuration too large");
        try (FileInputStream input = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int count;
            while ((count = input.read(chunk)) >= 0) {
                if (bytes.size() + count > MAX_CONFIG_BYTES) throw new IOException("configuration too large");
                bytes.write(chunk, 0, count);
            }
            return bytes.toByteArray();
        }
    }

    static final class Rule {
        final String host;
        final String path;
        final int maxBodyBytes;

        Rule(String host, String path, int maxBodyBytes) {
            this.host = host;
            this.path = path;
            this.maxBodyBytes = maxBodyBytes;
        }

        JSONObject json() throws Exception {
            return new JSONObject().put("host", host).put("path", path).put("maxBodyBytes", maxBodyBytes);
        }
    }

    static final class Snapshot {
        final String version;
        final List<Rule> rules; // null preserves the original full-traffic behavior.

        private Snapshot(String version, List<Rule> rules) {
            this.version = version;
            this.rules = rules == null ? null : Collections.unmodifiableList(rules);
        }

        static Snapshot legacy() { return new Snapshot("legacy", null); }

        static Snapshot parse(JSONObject json) throws Exception {
            Object versionValue = json.opt("version");
            if (!(versionValue instanceof String)) throw new IllegalArgumentException("invalid rule version");
            String version = (String) versionValue;
            if ("legacy".equals(version)) {
                if (!json.has("rules") || !json.isNull("rules")) throw new IllegalArgumentException("legacy rules must be null");
                return legacy();
            }
            if (!version.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("invalid rule version");
            JSONArray entries = json.getJSONArray("rules");
            if (entries.length() > MAX_RULES) throw new IllegalArgumentException("too many rules");
            List<Rule> rules = new ArrayList<>();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                Object hostValue = entry.opt("host");
                Object pathValue = entry.opt("path");
                Object maxValue = entry.opt("maxBodyBytes");
                if (!(hostValue instanceof String) || !(pathValue instanceof String) || !(maxValue instanceof Number)) {
                    throw new IllegalArgumentException("invalid rule fields");
                }
                String host = ((String) hostValue).toLowerCase(Locale.ROOT);
                String path = (String) pathValue;
                double maxNumber = ((Number) maxValue).doubleValue();
                int max = ((Number) maxValue).intValue();
                if (maxNumber != max || max < 1 || max > MAX_BODY_BYTES || host.length() > 253
                        || path.length() > 2048 || !path.startsWith("/") || path.indexOf('?') >= 0
                        || path.indexOf('#') >= 0 || path.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("invalid rule bounds");
                }
                URI pathCheck = new URI("https://rule.invalid" + path);
                if (!path.equals(pathCheck.getRawPath()) || pathCheck.getRawQuery() != null
                        || pathCheck.getRawFragment() != null) throw new IllegalArgumentException("invalid rule path");
                if (!host.isEmpty()) {
                    URI parsed = new URI("https://" + host + "/");
                    if (parsed.getHost() == null || !host.equalsIgnoreCase(parsed.getHost())
                            || parsed.getPort() != -1 || parsed.getRawUserInfo() != null) {
                        throw new IllegalArgumentException("invalid rule host");
                    }
                }
                rules.add(new Rule(host, path, max));
            }
            return new Snapshot(version, rules);
        }

        /** -1 = legacy; 0 = reject; positive = selected response-body byte limit. */
        int limit(String url) {
            if (rules == null) return -1;
            try {
                URI parsed = new URI(url);
                String host = parsed.getHost();
                String path = parsed.getRawPath();
                if (host == null || path == null) return 0;
                int limit = 0;
                for (Rule rule : rules) {
                    if ((rule.host.isEmpty() || rule.host.equalsIgnoreCase(host)) && rule.path.equals(path)) {
                        limit = Math.max(limit, rule.maxBodyBytes);
                    }
                }
                return limit;
            } catch (Exception ignored) {
                return 0;
            }
        }

        JSONObject json() throws Exception {
            JSONObject json = new JSONObject().put("version", version);
            if (rules == null) return json.put("rules", JSONObject.NULL);
            JSONArray entries = new JSONArray();
            for (Rule rule : rules) entries.put(rule.json());
            return json.put("rules", entries);
        }
    }
}
