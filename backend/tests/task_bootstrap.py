"""Run Bootstrap permission/traversal checks without MySQL or third-party libraries.

Usage (repository root): python -X utf8 backend/tests/task_bootstrap.py

Compile the production backend into a temporary directory, then shadow only Db
with a read-only in-memory fixture. Task, TaskManager (including canExecute) and
AuthManager are the real compiled classes. This checks API logic and the built-in
login requirement, not the HTTP transport, MySQL protocol or device integration.
"""

from pathlib import Path
import os
import shutil
import subprocess
import tempfile


DB_FIXTURE = r'''
package framework;
import java.util.*;
public final class Db {
    public static final Map<Long, Map<String, Object>> tasks = new LinkedHashMap<>();
    public static final Map<Long, Set<String>> grants = new HashMap<>();
    public static int reads;

    public static List<Map<String, Object>> query(String sql, Object... params) {
        reads++;
        if (sql.startsWith("SELECT * FROM crawler_task WHERE id = ?")
                || sql.equals("SELECT id, biz_code, enabled FROM crawler_task WHERE id = ?")) {
            Map<String, Object> task = tasks.get(((Number) params[0]).longValue());
            return task == null ? List.of() : List.of(task);
        }
        // All fixture tasks are completed one-shot tasks, so Children returns no
        // eligible work after its production requireExecutor permission check.
        if (sql.startsWith("SELECT t.id, t.name, t.biz_code")) return List.of();
        if (sql.startsWith("SELECT id, biz_code FROM crawler_task WHERE enabled = 1 AND parent_id IN (")) {
            Set<Long> parents = new HashSet<>();
            for (Object value : params) parents.add(((Number) value).longValue());
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> row : tasks.values()) {
                if (((Number) row.get("enabled")).intValue() == 1
                        && parents.contains(((Number) row.get("parent_id")).longValue())) out.add(row);
            }
            return out;
        }
        throw new AssertionError("Unexpected query: " + sql);
    }

    public static Object cell(String sql, Object... params) {
        reads++;
        if (sql.startsWith("SELECT 1 FROM crawler_business_device") || sql.startsWith("SELECT 1 FROM crawler_device")) return null;
        long id = ((Number) params[0]).longValue();
        if (sql.startsWith("SELECT 1 FROM crawler_task_executor")) {
            return grants.getOrDefault(id, Set.of()).contains(params[1]) ? 1 : null;
        }
        if (sql.equals("SELECT parent_id FROM crawler_task WHERE id = ?")) {
            return tasks.containsKey(id) ? tasks.get(id).get("parent_id") : null;
        }
        throw new AssertionError("Unexpected cell: " + sql);
    }

    public static Map<String, Object> execute(String sql, Object... params) {
        throw new AssertionError("Bootstrap must not mutate or register a device");
    }
}
'''

TEST_SOURCE = r'''
import api.Task;
import framework.*;
import java.util.*;
import java.lang.reflect.*;

public class BootstrapTest {
    static int checks;

    static class Request extends Task {
        Request(String username, String ids) {
            session = new AuthManager.Session();
            session.username = username;
            params.put("taskIds", ids);
        }
    }

    static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    static void row(long id, long parent, String biz, String user, int enabled) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("parent_id", parent);
        row.put("biz_code", biz);
        row.put("submitter", user);
        row.put("enabled", enabled);
        row.put("status", "success");
        row.put("params", "{\"secret\":\"synthetic\"}");
        Db.tasks.put(id, row);
    }

    static void expect(String user, String ids, int ret) {
        try {
            new Request(user, ids).bootstrap();
            throw new AssertionError("Expected denial for " + user + " " + ids);
        } catch (ApiException error) {
            check(error.ret == ret, "Denial code mismatch");
        }
    }

    static List<?> codes(String user, String ids) {
        Map<?, ?> out = (Map<?, ?>) new Request(user, ids).bootstrap();
        check(out.size() == 1 && out.containsKey("bizCodes"), "Response exposes task metadata");
        return (List<?>) out.get("bizCodes");
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Field usersField = AuthManager.class.getDeclaredField("users");
        usersField.setAccessible(true);
        List<AuthManager.User> users = (List<AuthManager.User>) usersField.get(null);
        for (String name : List.of("alice", "worker", "bob", "admin")) {
            AuthManager.User user = new AuthManager.User();
            user.username = name;
            user.group = name.equals("admin") ? "admin" : "worker";
            users.add(user);
        }

        row(1, 0, "root", "alice", 1);
        row(2, 1, "child", "alice", 1);
        row(3, 2, "grand", "alice", 1);
        row(4, 1, "disabled", "alice", 0);
        row(5, 4, "under-disabled", "alice", 1);
        row(6, 1, "foreign", "bob", 1);
        row(7, 0, "disabled-root", "alice", 0);
        row(8, 7, "hidden", "alice", 1);
        row(9, 0, "unrelated", "bob", 1);
        // Deliberately malformed third-level row to enforce the traversal bound.
        row(10, 3, "too-deep", "alice", 1);
        row(11, 1, "child", "alice", 1);

        check(codes("alice", "1,1").equals(List.of("root", "child", "grand")),
                "Completed tasks / dedup / depth / disabled branch / child permission failed");
        check(codes("alice", "7").isEmpty(), "Disabled root traversed");
        expect("bob", "1", 403);
        expect("alice", "1,9", 403);
        expect("alice", "999", 400);

        Db.grants.put(1L, Set.of("worker"));
        check(codes("worker", "1").equals(List.of("root", "child", "foreign", "grand")),
                "Ancestor grant failed");
        check(codes("worker", "3").equals(List.of("grand")),
                "Directly watched descendant permission failed");
        check(codes("admin", "9").equals(List.of("unrelated")), "Admin bypass failed");
        Db.grants.clear();
        expect("worker", "1", 403);

        int before = Db.reads;
        for (String bad : Arrays.asList(null, "", " ", "0", "-1", "1,,2", "1,", "1 OR 1=1",
                "9223372036854775808", String.join(",", Collections.nCopies(101, "1")), "1".repeat(2001))) {
            expect("alice", bad, 400);
        }
        check(Db.reads == before, "Malformed input reached database");
        check("login".equals(AuthManager.effective("Task.Bootstrap").get("access")),
                "Bootstrap is not login-only");
        System.out.println("Bootstrap checks passed: " + checks
                + "; production Task/TaskManager/AuthManager with an in-memory read-only DB fixture");
    }
}
'''


def main():
    backend = Path(__file__).resolve().parents[1]
    javac = shutil.which("javac")
    java = shutil.which("java")
    if not javac or not java:
        raise SystemExit("JDK 17 javac and java must be available on PATH")
    with tempfile.TemporaryDirectory(prefix="crawler-bootstrap-") as temporary:
        work = Path(temporary)
        production = work / "production"
        fixture = work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        db_source = fixture / "framework" / "Db.java"
        test_source = fixture / "BootstrapTest.java"
        db_source.write_text(DB_FIXTURE, encoding="utf-8")
        test_source.write_text(TEST_SOURCE, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")),
                   *sorted((backend / "api").glob("*.java"))]
        subprocess.run([javac, "-encoding", "UTF-8", "-d", str(production),
                        *map(str, sources)], cwd=backend, check=True)
        subprocess.run([javac, "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture),
                        str(db_source), str(test_source)], check=True)
        subprocess.run([java, "-cp", os.pathsep.join((str(fixture), str(production))),
                        "BootstrapTest"], check=True)


if __name__ == "__main__":
    main()
