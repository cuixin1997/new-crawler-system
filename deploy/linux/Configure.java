package release;

import framework.Json;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Creates first-run stack configuration without replacing existing settings. */
public final class Configure {
    private Configure() {}

    public static void main(String[] args) {
        try {
            configure(Path.of(args.length == 0 ? "data" : args[0]));
            System.out.println("Container configuration is ready");
        } catch (MissingSetting failure) {
            System.err.println("Container configuration requires " + failure.setting);
            System.exit(1);
        } catch (Exception failure) {
            // Paths, exception messages and environment values can contain secrets.
            System.err.println("Container configuration failed: " + failure.getClass().getSimpleName());
            System.exit(1);
        }
    }

    private static void configure(Path data) throws Exception {
        Path db = data.resolve("db.json"), collector = data.resolve("collector.json");
        boolean createDb = missing(db), createCollector = missing(collector);
        // Resolve all required values before creating either file.
        Map<String, Object> database = createDb ? database() : null;
        Map<String, Object> collection = createCollector ? collection() : null;
        if (!createDb && !createCollector) return;
        try {
            Files.createDirectories(data, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (UnsupportedOperationException unsupported) {
            Files.createDirectories(data);
        }
        if (!Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException();
        try { Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rwx------")); }
        catch (UnsupportedOperationException unsupported) { /* Windows uses inherited ACLs. */ }
        if (database != null) create(db, database);
        if (collection != null) create(collector, collection);
    }

    private static boolean missing(Path path) throws Exception {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException();
        return false;
    }

    private static Map<String, Object> database() {
        Map<String, Object> db = new LinkedHashMap<>();
        db.put("host", "mysql"); db.put("port", 3306);
        db.put("user", optional("MYSQL_USER", "crawler"));
        db.put("password", required("MYSQL_PASSWORD"));
        db.put("database", optional("MYSQL_DATABASE", "crawler"));
        db.put("timeoutSeconds", 120);
        return db;
    }

    private static Map<String, Object> collection() {
        Map<String, Object> rabbit = new LinkedHashMap<>();
        rabbit.put("enabled", true); rabbit.put("host", "rabbitmq"); rabbit.put("port", 5672);
        rabbit.put("tls", false); rabbit.put("managementPort", 15672); rabbit.put("managementTls", false);
        rabbit.put("username", optional("RABBITMQ_USER", "crawler"));
        rabbit.put("password", required("RABBITMQ_PASSWORD"));
        rabbit.put("virtualHost", optional("RABBITMQ_VHOST", "crawler"));
        rabbit.put("exchange", ""); rabbit.put("routingKey", ""); rabbit.put("timeoutSeconds", 10);
        rabbit.put("queueMode", "url"); rabbit.put("queuePrefix", "");
        Map<String, Object> ding = new LinkedHashMap<>();
        ding.put("enabled", false); ding.put("webhook", ""); ding.put("secret", "");
        ding.put("events", List.of("quota", "upload_failure", "task_failure"));
        ding.put("minimumIntervalSeconds", 300);
        return Map.of("rabbit", rabbit, "ding", ding, "limits", List.of());
    }

    private static String optional(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isEmpty()) throw new MissingSetting(key);
        return value;
    }

    private static void create(Path target, Map<String, Object> value) throws Exception {
        Path temporary;
        try {
            temporary = Files.createTempFile(target.getParent(), ".configure-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException unsupported) {
            temporary = Files.createTempFile(target.getParent(), ".configure-", ".tmp");
        }
        try {
            Files.writeString(temporary, Json.write(value) + "\n", StandardCharsets.UTF_8);
            // A same-directory hard link publishes the completed file atomically.
            // CREATE_NEW semantics ensure a concurrent writer is never replaced.
            try {
                if (Files.getFileStore(temporary).supportsFileAttributeView("posix"))
                    Files.createLink(target, temporary);
                else
                    Files.move(temporary, target); // Windows move fails if the destination exists.
            }
            catch (FileAlreadyExistsException existing) { /* Preserve the winning configuration. */ }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static final class MissingSetting extends RuntimeException {
        final String setting;
        MissingSetting(String setting) { this.setting = setting; }
    }
}
