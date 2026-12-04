package framework;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Field definitions used only when a person creates or edits task parameters. */
final class TaskParamSchema {
    private final List<Field> common;
    private final Map<String, List<Field>> levels;

    private TaskParamSchema(List<Field> common, Map<String, List<Field>> levels) {
        this.common = common;
        this.levels = levels;
    }

    private record Field(String key, String label, String type, boolean required, Object defaultValue) {
        void check(Object value) {
            if (type.equals("number")) {
                if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue()))
                    throw new ApiException("参数 " + label + "（" + key + "）必须为有限的 JSON 数字");
            } else {
                if (!(value instanceof String text))
                    throw new ApiException("参数 " + label + "（" + key + "）必须为文本");
                if (required && text.isBlank()) throw missing();
            }
        }

        ApiException missing() { return new ApiException("参数 " + label + "（" + key + "）必填"); }

        Map<String, Object> json() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("key", key);
            result.put("label", label);
            result.put("type", type);
            result.put("required", required);
            if (defaultValue != null) result.put("defaultValue", defaultValue);
            return result;
        }
    }

    private static Object parse(String text, String name) {
        try { return McpJson.read(text); }
        catch (IllegalArgumentException e) { throw new ApiException(name + " 不是合法 JSON"); }
    }

    private static Map<?, ?> object(Object value, Set<String> keys, String where) {
        if (!(value instanceof Map<?, ?> map) || !keys.containsAll(map.keySet()))
            throw new ApiException(where + " 必须是仅含受支持键的 JSON 对象");
        return map;
    }

    private static String fieldText(Object value, String property) {
        if (!(value instanceof String text) || text.isBlank()) throw new ApiException("字段 " + property + " 必须是非空文本");
        return text.strip();
    }

    private static List<Field> fields(Object value, String where) {
        if (!(value instanceof List<?> list)) throw new ApiException(where + " 必须是字段数组");
        List<Field> result = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (Object item : list) {
            Map<?, ?> entry = object(item, Set.of("key", "label", "type", "required", "defaultValue"), where + " 中的字段");
            String key = fieldText(entry.get("key"), "key");
            String label = fieldText(entry.get("label"), "label");
            if (!keys.add(key)) throw new ApiException(where + " 中的字段 key 重复：" + key);
            Object type = entry.get("type");
            if (!"number".equals(type) && !"text".equals(type)) throw new ApiException(key + " 的 type 只接受 text/number");
            Object required = entry.containsKey("required") ? entry.get("required") : false;
            if (!(required instanceof Boolean flag)) throw new ApiException(key + " 的 required 必须为布尔值");
            Field field = new Field(key, label, (String) type, flag, entry.get("defaultValue"));
            if (entry.containsKey("defaultValue")) field.check(field.defaultValue());
            result.add(field);
        }
        return result;
    }

    static TaskParamSchema read(String text) {
        if (text == null || text.isBlank()) return null;
        Object value = parse(text, "paramSchema");
        if (value == null) return null;
        Map<?, ?> root = object(value, Set.of("common", "levels"), "paramSchema");
        List<Field> common = root.containsKey("common") ? fields(root.get("common"), "common") : List.of();
        Map<String, List<Field>> levels = new LinkedHashMap<>();
        if (root.containsKey("levels")) {
            Map<?, ?> entries = object(root.get("levels"), Set.of("0", "1", "2"), "levels");
            entries.forEach((k, v) -> levels.put((String) k, fields(v, "levels." + k)));
        }
        return common.isEmpty() && levels.isEmpty() ? null : new TaskParamSchema(common, levels);
    }

    Map<String, Object> json() {
        Map<String, Object> byLevel = new LinkedHashMap<>();
        levels.forEach((key, value) -> byLevel.put(key, value.stream().map(Field::json).toList()));
        return Map.of("common", common.stream().map(Field::json).toList(), "levels", byLevel);
    }

    String storageJson() {
        checkEditableNumbers(common);
        for (List<Field> group : levels.values()) checkEditableNumbers(group);
        String value = Json.write(json());
        if (value.getBytes(StandardCharsets.UTF_8).length > 16_777_215)
            throw new ApiException("paramSchema 超过 MEDIUMTEXT 存储上限（UTF-8 16,777,215 字节）");
        return value;
    }

    // JavaScript form editors must be able to round-trip every new integer default exactly.
    // Existing task values and schemas loaded without being edited keep their original contract.
    private static void checkEditableNumbers(List<Field> fields) {
        for (Field field : fields) {
            if (field.defaultValue instanceof Number number) {
                double value = number.doubleValue();
                if (Math.rint(value) == value && Math.abs(value) > 9_007_199_254_740_991d)
                    throw new ApiException("字段 " + field.label + " 的默认整数超出安全范围，超长编号请使用文本类型");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> exactParams(String text) {
        if (text.isEmpty()) return Map.of();
        Object parsed = parse(text, "params");
        if (!(parsed instanceof Map<?, ?>)) throw new ApiException("params 必须为 JSON 对象");
        return (Map<String, Object>) parsed;
    }

    /** Previously stored free-form tasks may use the legacy parser's more permissive syntax. */
    static Map<String, Object> executionParams(String text) {
        try { return exactParams(text); }
        catch (ApiException invalid) { return Json.readMap(text); }
    }

    static Map<String, Object> payloadParams(String text) {
        try { return executionParams(text); }
        catch (IllegalArgumentException invalid) { return Map.of(); }
    }

    /** Explicit values replace task parameters. Create/reset also pick up unrelated legacy defaults. */
    static String resolve(Map<String, Object> business, int level, String raw, boolean createOrReset) {
        String input = raw == null ? "" : raw.trim();
        String defaults = (String) business.getOrDefault("default_params", "");
        TaskParamSchema schema = read((String) business.get("param_schema"));
        String result;
        if (schema == null) {
            if (!input.isEmpty()) {
                try { Json.readMap(input); }
                catch (IllegalArgumentException invalid) { throw new ApiException("params 不是合法的 JSON 对象"); }
            }
            result = createOrReset && input.isEmpty() ? defaults : input;
        } else {
            Map<String, Object> supplied = exactParams(input);
            Map<String, Object> legacy = exactParams(defaults);
            Map<String, Object> merged = new LinkedHashMap<>();
            if (createOrReset) {
                merged.putAll(legacy);
                for (Field field : schema.common) merged.remove(field.key);
                for (List<Field> group : schema.levels.values())
                    for (Field field : group) merged.remove(field.key);
            }
            merged.putAll(supplied);
            for (Field field : schema.levels.getOrDefault(Integer.toString(level), schema.common)) {
                if (!supplied.containsKey(field.key)) {
                    if (field.defaultValue != null) merged.put(field.key, field.defaultValue);
                    else if (legacy.containsKey(field.key)) merged.put(field.key, legacy.get(field.key));
                }
                if (merged.containsKey(field.key)) field.check(merged.get(field.key));
                else if (field.required) throw field.missing();
            }
            result = Json.write(merged);
        }
        if (result.length() > 4000) throw new ApiException("params 过长（上限 4000 字符）");
        return result;
    }
}
