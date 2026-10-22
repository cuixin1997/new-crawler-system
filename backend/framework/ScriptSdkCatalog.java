package framework;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Read-only SDK reference compiled from the same catalog as the script editor. */
public final class ScriptSdkCatalog {
    private static final Map<String,Object> CATALOG = Json.readMap(ScriptSdkData.JSON);
    private static final List<Map<String,Object>> GROUPS = rows(CATALOG.get("groups"));
    private static final List<Map<String,Object>> COMMANDS = rows(CATALOG.get("commands"));

    private ScriptSdkCatalog() { }

    public static Map<String,Object> list(Map<String,Object> arguments) {
        String query = text(arguments.getOrDefault("q", "")).strip().toLowerCase(Locale.ROOT);
        String group = text(arguments.getOrDefault("group", ""));
        String kind = text(arguments.getOrDefault("kind", ""));
        int page = ((Number) arguments.getOrDefault("page", 0)).intValue();
        int pageSize = ((Number) arguments.getOrDefault("pageSize", 20)).intValue();
        List<Map<String,Object>> matches = new ArrayList<>();
        for (Map<String,Object> command : COMMANDS) {
            if (!group.isEmpty() && !group.equals(command.get("group"))) continue;
            if (!kind.isEmpty() && !kind.equals(command.get("kind"))) continue;
            Map<String,Object> summary = summary(command);
            String searchable = searchText(command, summary);
            if (!query.isEmpty() && !List.of(query.split("\\s+")).stream().allMatch(searchable::contains)) continue;
            matches.add(summary);
        }
        int start = Math.min(page * pageSize, matches.size());
        int end = Math.min(start + pageSize, matches.size());
        return Map.of("catalogVersion", ScriptSdkData.VERSION, "groups", copy(GROUPS),
                "total", matches.size(), "page", page, "pageSize", pageSize,
                "items", new ArrayList<>(matches.subList(start, end)));
    }

    public static Map<String,Object> get(String id) {
        Map<String,Object> found = null;
        for (Map<String,Object> command : COMMANDS) {
            if (!id.equals(command.get("id")) && !id.equals(fullName(command))) continue;
            if (found != null) throw invalid("命令名称不唯一，请使用完整目录ID");
            found = command;
        }
        if (found == null) throw invalid("内置命令不存在；请先使用script_commands_list检索目录ID");
        Map<String,Object> detail = new LinkedHashMap<>(found);
        detail.putAll(summary(found));
        List<Map<String,Object>> parameters = new ArrayList<>();
        for (Map<String,Object> original : rows(found.get("parameters"))) {
            Map<String,Object> parameter = new LinkedHashMap<>(original);
            String label = text(original.get("label"));
            int equals = label.indexOf('=');
            parameter.put("required", equals < 0);
            if (equals >= 0) parameter.put("defaultExpression", label.substring(equals + 1));
            parameters.add(parameter);
        }
        detail.put("parameters", parameters);
        return Map.of("catalogVersion", ScriptSdkData.VERSION, "command", detail);
    }

    public static String resourceJson() {
        Map<String,Object> resource = new LinkedHashMap<>(CATALOG);
        resource.put("catalogVersion", ScriptSdkData.VERSION);
        return Json.write(resource);
    }

    private static Map<String,Object> summary(Map<String,Object> command) {
        Map<String,Object> group = GROUPS.stream().filter(row -> row.get("id").equals(command.get("group")))
                .findFirst().orElseThrow(() -> new IllegalStateException("SDK command group missing"));
        Map<String,Object> summary = new LinkedHashMap<>();
        for (String key : List.of("id", "group", "name", "kind", "signature", "description"))
            summary.put(key, command.get(key));
        summary.put("fullName", fullName(command));
        summary.put("groupTitle", group.get("title"));
        summary.put("receiver", group.get("receiver"));
        summary.put("capability", group.get("capability"));
        return summary;
    }

    private static String fullName(Map<String,Object> command) {
        String signature = text(command.get("signature"));
        int open = signature.indexOf('(');
        return open < 0 ? signature : signature.substring(0, open);
    }

    private static String searchText(Map<String,Object> command, Map<String,Object> summary) {
        return (Json.write(command) + " " + Json.write(summary)).toLowerCase(Locale.ROOT);
    }

    private static Object copy(Object value) { return Json.read(Json.write(value)); }
    private static String text(Object value) { return value == null ? "" : String.valueOf(value); }
    private static McpEndpoint.RpcException invalid(String message) { return new McpEndpoint.RpcException(-32602, message); }
    @SuppressWarnings("unchecked") private static List<Map<String,Object>> rows(Object value) {
        if (!(value instanceof List<?>)) throw new IllegalStateException("Invalid compiled SDK catalog");
        return (List<Map<String,Object>>) value;
    }
}
