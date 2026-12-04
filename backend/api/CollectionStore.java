package api;

import framework.ApiException;
import framework.AuthManager;
import framework.Db;
import framework.Json;
import framework.TaskManager;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** Collection metadata only: payloads go to MQ and are never stored in these tables. */
public final class CollectionStore {
    private static volatile boolean ready;
    private static String schemaIdentity = "";
    private static final int MAX_DATA = 20 * 1024 * 1024;
    private static final Set<String> STATES = Set.of("pending", "running", "success", "fail");

    private CollectionStore() { }

    // No DDL inside a transaction (MySQL DDL would implicitly commit it).
    public static void ensure() {
        synchronized (Db.class) {
            String identity = Json.write(Db.info());
            if (ready && identity.equals(schemaIdentity)) return;
            Db.execute("CREATE TABLE IF NOT EXISTS crawler_collection_policy (biz_code VARCHAR(64) PRIMARY KEY,"
                    + " target_app VARCHAR(255) NOT NULL DEFAULT '', resource_type VARCHAR(64) NOT NULL DEFAULT 'detail',"
                    + " dedupe_mode VARCHAR(16) NOT NULL DEFAULT 'none', updated_at BIGINT NOT NULL)"
                    + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            Db.execute("CREATE TABLE IF NOT EXISTS crawler_collection_resource (resource_key CHAR(64) PRIMARY KEY,"
                    + " target_app VARCHAR(255) NOT NULL, resource_type VARCHAR(64) NOT NULL, resource_id VARCHAR(256) NOT NULL,"
                    + " task_id BIGINT NOT NULL DEFAULT 0, collected TINYINT NOT NULL DEFAULT 0,"
                    + " managed_detail TINYINT NOT NULL DEFAULT 0, last_delivery_id BIGINT NOT NULL DEFAULT 0,"
                    + " success_task_id BIGINT NOT NULL DEFAULT 0, success_run_count INT NOT NULL DEFAULT 0,"
                    + " collected_at BIGINT NOT NULL DEFAULT 0, created_at BIGINT NOT NULL, KEY idx_task (task_id))"
                    + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            Db.execute("CREATE TABLE IF NOT EXISTS crawler_collection_source (id BIGINT PRIMARY KEY AUTO_INCREMENT,"
                    + " source_key CHAR(64) NOT NULL UNIQUE, resource_key CHAR(64) NOT NULL, detail_task_id BIGINT NOT NULL,"
                    + " source_task_id BIGINT NOT NULL, source_run_count INT NOT NULL, source_level TINYINT NOT NULL,"
                    + " source_biz_code VARCHAR(64) NOT NULL, source_submitter VARCHAR(32) NOT NULL,"
                    + " root_task_id BIGINT NOT NULL, parent_task_id BIGINT NOT NULL, source_word VARCHAR(256) NOT NULL DEFAULT '',"
                    + " created_at BIGINT NOT NULL, KEY idx_detail (detail_task_id, id),"
                    + " KEY idx_resource (resource_key), KEY idx_biz (source_biz_code, detail_task_id))"
                    + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            Db.execute("CREATE TABLE IF NOT EXISTS crawler_collection_delivery (id BIGINT NOT NULL AUTO_INCREMENT UNIQUE, message_id CHAR(64) PRIMARY KEY,"
                    + " task_id BIGINT NOT NULL, run_count INT NOT NULL, record_key VARCHAR(256) NOT NULL,"
                    + " data_hash CHAR(64) NOT NULL, resource_key CHAR(64) NOT NULL DEFAULT '', metadata MEDIUMTEXT NOT NULL,"
                    + " state VARCHAR(16) NOT NULL DEFAULT 'pending', lease_token CHAR(32) NOT NULL DEFAULT '',"
                    + " lease_until BIGINT NOT NULL DEFAULT 0, confirmed_at BIGINT NOT NULL DEFAULT 0, created_at BIGINT NOT NULL,"
                    + " KEY idx_resource (resource_key, state), KEY idx_task (task_id, run_count))"
                    + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            Db.execute("CREATE TABLE IF NOT EXISTS crawler_collection_replay (task_id BIGINT PRIMARY KEY,"
                    + " next_run_count INT NOT NULL, created_at BIGINT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            Db.execute("CREATE TABLE IF NOT EXISTS crawler_collection_producer_success (task_id BIGINT PRIMARY KEY,"
                    + " run_count INT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            TaskManager.collectionPolicy((user, id) -> reuseCollected(user, id) == null,
                    CollectionStore::hasSuccessfulSource, (id, run) -> Db.execute(
                            "INSERT INTO crawler_collection_producer_success(task_id,run_count) VALUES(?,?)"
                                    + " ON DUPLICATE KEY UPDATE run_count=GREATEST(run_count,VALUES(run_count))", id, run),
                    CollectionStore::successfulSources);
            ready = true;
            schemaIdentity = identity;
        }
    }

    /** Callers always acquire AuthManager before Db; publish/notify never run under either lock. */
    private static <T> T locked(String username, String token, boolean transaction, Supplier<T> work) {
        ensure();
        synchronized (AuthManager.class) {
            requireSession(username, token);
            synchronized (Db.class) {
                if (!transaction) return work.get();
                Db.txBegin();
                try {
                    T value = work.get();
                    Db.txCommit();
                    return value;
                } catch (RuntimeException | Error failure) {
                    try { Db.txRollback(); } catch (RuntimeException ignored) { }
                    throw failure;
                }
            }
        }
    }

    static void requireSession(String username, String token) {
        AuthManager.Session session = AuthManager.session(token);
        if (username == null || session == null || !username.equals(session.username)) {
            throw new ApiException(401, "登录已失效，请重新登录");
        }
        requireUser(username);
    }

    private static void requireUser(String username) {
        if (username == null || AuthManager.findUser(username) == null) throw new ApiException(401, "账号不存在");
    }

    static Map<String, Object> policy(String bizCode) {
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_collection_policy WHERE biz_code = ?", bizCode);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("targetApp", rows.isEmpty() ? "" : text(rows.get(0).get("target_app")));
        out.put("resourceType", rows.isEmpty() ? "detail" : text(rows.get(0).get("resource_type")));
        out.put("dedupeMode", rows.isEmpty() ? "none" : text(rows.get(0).get("dedupe_mode")));
        return out;
    }

    static List<Map<String, Object>> businesses() {
        ensure();
        synchronized (Db.class) {
            List<Map<String, Object>> rows = TaskManager.bizList();
            for (Map<String, Object> row : rows) row.putAll(policy(text(row.get("code"))));
            return rows;
        }
    }

    static void saveBusiness(String username, String token, long id, String code, String name, String descr,
                             String params, boolean enabled, String targetApp, String resourceType, String mode) {
        saveBusiness(username, token, id, code, name, descr, params, enabled, targetApp, resourceType, mode, null);
    }

    static void saveBusiness(String username, String token, long id, String code, String name, String descr,
                             String params, boolean enabled, String targetApp, String resourceType, String mode, String paramSchema) {
        locked(username, token, true, () -> {
            if (!admin(username)) throw new ApiException(403, "业务管理操作仅 admin 组可用");
            String oldCode = id > 0 ? text(Db.cell("SELECT code FROM crawler_business WHERE id = ?", id)) : "";
            Map<String, Object> previous = policy(oldCode);
            String app = optional(targetApp == null && id > 0 ? text(previous.get("targetApp")) : targetApp, 255, "targetApp");
            String type = optional(resourceType == null && id > 0 ? text(previous.get("resourceType")) : resourceType, 64, "resourceType");
            if (type.isEmpty()) type = "detail";
            String dedupe = optional(mode == null && id > 0 ? text(previous.get("dedupeMode")) : mode, 16, "dedupeMode");
            if (dedupe.isEmpty()) dedupe = "none";
            if (!Set.of("none", "resource").contains(dedupe)) throw new ApiException("dedupeMode 只接受 none/resource");
            if (!app.isEmpty() && !app.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) throw new ApiException("targetApp 必须为目标 APP 包名");
            if (!type.matches("[A-Za-z0-9_\\-]{1,64}")) throw new ApiException("resourceType 格式无效");
            if ("resource".equals(dedupe) && app.isEmpty()) throw new ApiException("resource 去重必须配置 targetApp");
            TaskManager.bizSave(id, code, name, descr, params, enabled, paramSchema);
            if (!oldCode.isEmpty() && !oldCode.equals(code)) {
                Db.execute("DELETE FROM crawler_collection_policy WHERE biz_code = ?", oldCode);
            }
            Db.execute("INSERT INTO crawler_collection_policy (biz_code,target_app,resource_type,dedupe_mode,updated_at)"
                    + " VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE target_app=VALUES(target_app),"
                    + " resource_type=VALUES(resource_type),dedupe_mode=VALUES(dedupe_mode),updated_at=VALUES(updated_at)",
                    code.trim(), app, type, dedupe, now());
            return null;
        });
    }

    static void deleteBusiness(String username, String token, long id) {
        locked(username, token, true, () -> {
            if (!admin(username)) throw new ApiException(403, "业务管理操作仅 admin 组可用");
            String code = text(Db.cell("SELECT code FROM crawler_business WHERE id = ?", id));
            TaskManager.bizDelete(id);
            Db.execute("DELETE FROM crawler_collection_policy WHERE biz_code = ?", code);
            return null;
        });
    }

    /** Management grid: SQL pagination, with identical predicates for rows and count. */
    static Map<String, Object> taskPage(String username, String token, String bizCode, int level, String status,
                                      long parentId, boolean mine, String query, int page, int pageSize,
                                      String sort, String direction) {
        String biz = optional(bizCode, 64, "bizCode");
        String state = optional(status, 16, "status");
        String search = optional(query, 128, "q");
        Map<String, String> sorts = Map.ofEntries(
                Map.entry("id", "t.id"), Map.entry("name", "t.name"), Map.entry("bizCode", "t.biz_code"),
                Map.entry("level", "t.level"), Map.entry("parentId", "t.parent_id"), Map.entry("status", "t.status"),
                Map.entry("submitter", "t.submitter"), Map.entry("interval", "t.interval_seconds"),
                Map.entry("deviceName", "t.device_name"), Map.entry("lastMessage", "t.last_message"),
                Map.entry("createdAt", "t.created_at"), Map.entry("nextRunAt", "t.next_run_at"),
                Map.entry("lastRunAt", "t.last_run_at"), Map.entry("runCount", "t.run_count"), Map.entry("childCount", "child_count"));
        if (page < 0 || page > 1_000_000 || pageSize < 1 || pageSize > 100 || parentId < 0
                || level < -1 || level > 2 || (!state.isEmpty() && !STATES.contains(state))
                || !sorts.containsKey(sort) || !("asc".equals(direction) || "desc".equals(direction)))
            throw new ApiException("分页、筛选或排序参数无效");
        return locked(username, token, false, () -> {
            List<Object> ps = new ArrayList<>();
            StringBuilder where = new StringBuilder(" FROM crawler_task t WHERE ");
            if (biz.isEmpty()) {
                where.append(admin(username) && !mine ? "1=1" : "t.submitter=?");
                if (!admin(username) || mine) ps.add(username);
            } else {
                where.append(accessSql("t", username, ps));
                where.append(" AND (t.biz_code=? OR EXISTS (SELECT 1 FROM crawler_collection_source s"
                        + " JOIN crawler_task st ON st.id=s.source_task_id WHERE s.detail_task_id=t.id AND s.source_biz_code=? AND ");
                ps.add(biz); ps.add(biz);
                where.append(accessSql("st", username, ps)).append("))");
                if (mine) { where.append(" AND t.submitter=?"); ps.add(username); }
            }
            if (level >= 0) { where.append(" AND t.level=?"); ps.add(level); }
            if (parentId > 0) { where.append(" AND t.parent_id=?"); ps.add(parentId); }
            if (!state.isEmpty()) { where.append(" AND t.status=?"); ps.add(state); }
            if (!search.isEmpty()) {
                if (search.matches("[0-9]+")) {
                    long id;
                    try { id = Long.parseLong(search); } catch (NumberFormatException e) { id = -1; }
                    where.append(" AND t.id=?"); ps.add(id);
                } else {
                    String pattern = "%" + search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
                    where.append(" AND (LOWER(t.name) LIKE LOWER(?) ESCAPE '!' OR LOWER(t.biz_code) LIKE LOWER(?) ESCAPE '!')");
                    ps.add(pattern); ps.add(pattern);
                }
            }
            long total = number(Db.cell("SELECT COUNT(*)" + where, ps.toArray()));
            int actualPage = (int) Math.min(page, Math.max(0, (total - 1) / pageSize));
            List<Object> rowParams = new ArrayList<>();
            String childAuth = biz.isEmpty() ? "1=1" : accessSql("c", username, rowParams);
            rowParams.addAll(ps); rowParams.add(pageSize); rowParams.add((long) actualPage * pageSize);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> row : Db.query("SELECT t.*, (SELECT COUNT(*) FROM crawler_task c"
                    + " WHERE c.parent_id=t.id AND " + childAuth + ") AS child_count" + where
                    + " ORDER BY " + sorts.get(sort) + " " + direction + ", t.id " + direction + " LIMIT ? OFFSET ?", rowParams.toArray()))
                items.add(taskView(row, username));
            return map("items", items, "total", total, "page", actualPage, "pageSize", pageSize);
        });
    }

    static Map<String, Object> queryByBiz(String username, String token, String bizCode, int level, String status,
                                         long afterId, int limit) {
        String biz = required(bizCode, 64, "bizCode");
        String state = optional(status, 16, "status");
        page(afterId, limit);
        if (level < -1 || level > 2 || (!state.isEmpty() && !STATES.contains(state))) throw new ApiException("level/status 无效");
        return locked(username, token, false, () -> {
            List<Object> ps = new ArrayList<>();
            ps.add(afterId); ps.add(biz); ps.add(biz);
            String sourceAuth = accessSql("st", username, ps);
            StringBuilder sql = new StringBuilder("SELECT t.* FROM crawler_task t WHERE t.id > ? AND (t.biz_code = ?"
                    + " OR EXISTS (SELECT 1 FROM crawler_collection_source s JOIN crawler_task st ON st.id=s.source_task_id"
                    + " WHERE s.detail_task_id=t.id AND s.source_biz_code=? AND " + sourceAuth + ")) AND ");
            sql.append(accessSql("t", username, ps));
            if (level >= 0) { sql.append(" AND t.level = ?"); ps.add(level); }
            if (!state.isEmpty()) { sql.append(" AND t.status = ?"); ps.add(state); }
            sql.append(" ORDER BY t.id LIMIT ?"); ps.add(limit + 1);
            List<Map<String, Object>> rows = Db.query(sql.toString(), ps.toArray());
            boolean more = rows.size() > limit;
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> row : rows.subList(0, Math.min(rows.size(), limit))) {
                Map<String, Object> item = taskView(row, username);
                List<Object> sourceParams = new ArrayList<>(); sourceParams.add(number(row.get("id")));
                String auth = accessSql("st", username, sourceParams);
                sourceParams.add(username);
                List<Map<String, Object>> sourceBiz = Db.query("SELECT DISTINCT s.source_biz_code FROM crawler_collection_source s"
                        + " LEFT JOIN crawler_task st ON st.id=s.source_task_id WHERE s.detail_task_id=? AND (" + auth
                        + " OR (st.id IS NULL AND s.source_submitter=?)) ORDER BY s.source_biz_code LIMIT 501", sourceParams.toArray());
                item.put("sourceBizCodes", sourceBiz.subList(0, Math.min(sourceBiz.size(), 500)).stream().map(s -> text(s.get("source_biz_code"))).toList());
                item.put("sourceBizCodesTruncated", sourceBiz.size() > 500);
                items.add(item);
            }
            return map("items", items, "nextCursor", items.isEmpty() ? afterId : items.get(items.size() - 1).get("taskId"), "hasMore", more);
        });
    }

    static Map<String, Object> createDetail(String username, String token, String device, long sourceTaskId, int runCount,
                                           String detailId, String bizCode, long parentTaskId, String sourceWord,
                                           String params, String name) {
        String detail = required(detailId, 256, "detailId");
        String word = optional(sourceWord, 256, "sourceWord");
        String requestedBiz = optional(bizCode, 64, "bizCode");
        String taskName = optional(name, 128, "name");
        Map<String, Object> parameters = objectParams(params);
        if (parameters.containsKey("detail_id") && !detail.equals(text(parameters.get("detail_id")))) {
            throw new ApiException("params.detail_id 与 detailId 冲突");
        }
        parameters.put("detail_id", detail);
        return locked(username, token, true, () -> {
            Map<String, Object> source = requireAssigned(username, device, sourceTaskId, runCount);
            int level = (int) number(source.get("level"));
            if (level != 0 && level != 1) throw new ApiException("只有0/1级任务可创建下级详情任务");
            long parentId = parentTaskId > 0 ? parentTaskId : sourceTaskId;
            if (level == 1 && parentId != sourceTaskId) throw new ApiException("须使用当前来源任务作为父任务");
            Map<String, Object> parent = requireTask(parentId);
            requireAccess(parent, username);
            boolean direct = parentId == sourceTaskId;
            if ((!direct && number(parent.get("enabled")) != 1) || (!direct && (level != 0
                    || number(parent.get("level")) != 1 || number(parent.get("parent_id")) != sourceTaskId))) {
                throw new ApiException("parentTaskId 必须为当前来源或其已启用一级子任务");
            }
            int detailLevel = (int) number(parent.get("level")) + 1;
            // Server-owned dependency: registering a child never lets another device
            // start it before the list-producing run has completed successfully.
            parameters.put("_wait_task_id", sourceTaskId);
            parameters.put("_wait_run_count", runCount);
            String paramsJson = Json.write(parameters);
            if (paramsJson.length() > 4000) throw new ApiException("params 上限 4000 字符（含调度字段）");
            String biz = requestedBiz.isEmpty() ? text(parent.get("biz_code")) : requestedBiz;
            requireBiz(biz);
            Map<String, Object> policy = policy(biz);
            boolean global = "resource".equals(policy.get("dedupeMode"));
            String app = text(policy.get("targetApp")), type = text(policy.get("resourceType"));
            if (global && app.isEmpty()) throw new ApiException("业务缺少 targetApp 去重配置");
            String key = global ? hash("resource", app, type, detail) : hash("detail", parentId, biz, detail);
            Map<String, Object> resource = resource(key);
            long taskId = resource == null ? 0 : number(resource.get("task_id"));
            boolean collected = resource != null && number(resource.get("collected")) == 1;
            boolean exists = taskId > 0 && Db.cell("SELECT id FROM crawler_task WHERE id = ?", taskId) != null;
            Map<String, Object> existingTask = exists ? requireTask(taskId) : null;
            if (!collected && exists && number(existingTask.get("level")) == 0) {
                throw new ApiException(409, "资源已有跟任务，须由原任务完成或重试上传");
            }
            boolean created = false;
            if (!collected && !exists) {
                String finalName = taskName.isEmpty() ? text(parent.get("name")) + "-L" + detailLevel : taskName;
                if (finalName.length() > 128) finalName = finalName.substring(0, 128);
                taskId = number(Db.execute("INSERT INTO crawler_task (name,biz_code,level,parent_id,params,submitter,"
                        + "interval_seconds,timeout_seconds,enabled,status,created_at,next_run_at) VALUES (?,?,?,?,?,?,0,?,1,'pending',?,?)",
                        finalName, biz, detailLevel, parentId, paramsJson, text(parent.get("submitter")),
                        Math.max(10, number(parent.get("timeout_seconds"))), now(), now()).get("insertId"));
                if (resource == null) insertResource(key, app, type, detail, taskId, true);
                else {
                    Db.execute("UPDATE crawler_collection_resource SET task_id = ? WHERE resource_key = ?", taskId, key);
                    Db.execute("UPDATE crawler_collection_source SET detail_task_id = ? WHERE resource_key = ?", taskId, key);
                }
                created = true;
            }
            addSource(key, taskId, source, parentId, word);
            return map("taskId", taskId, "created", created, "duplicate", !created, "detailId", detail, "level", existingTask == null ? detailLevel : number(existingTask.get("level")),
                    "requestedLevel", detailLevel, "parentTaskId", existingTask == null ? parentId : number(existingTask.get("parent_id")),
                    "collected", collected, "sourceParentTaskId", parentId, "scheduled", created);
        });
    }

    static Map<String, Object> upload(String username, String token, String device, long taskId, int runCount,
                                      String resourceId, String recordKey, String rawData, String sourceWord) {
        return upload(username, token, device, taskId, runCount, resourceId, recordKey, rawData, sourceWord, "");
    }

    static Map<String, Object> upload(String username, String token, String device, long taskId, int runCount,
                                      String resourceId, String recordKey, String rawData, String sourceWord, String sourceUrl) {
        String record = required(recordKey, 128, "recordKey");
        String resourceIdValue = optional(resourceId, 256, "resourceId");
        String word = optional(sourceWord, 256, "sourceWord");
        String url = sourceUrl == null ? "" : sourceUrl;
        if (url.length() > 4096 || url.chars().anyMatch(c -> c <= 32 || c == 127)) throw new ApiException("sourceUrl 长度或字符无效");
        String endpoint = url.isEmpty() ? "" : QueueNames.endpoint(url);
        if (rawData == null || rawData.getBytes(StandardCharsets.UTF_8).length > MAX_DATA) throw new ApiException("data 必须为不超过20MiB的 JSON 对象或数组");
        Object data;
        try { data = Json.read(rawData); } catch (RuntimeException e) { throw new ApiException("data 不是合法 JSON"); }
        if (!(data instanceof Map<?, ?>) && !(data instanceof List<?>)) throw new ApiException("data 必须为 JSON 对象或数组");
        String messageId = hash("delivery", taskId, runCount, record);
        String leaseToken = UUID.randomUUID().toString().replace("-", "");
        Map<String, Object> reservation = locked(username, token, true, () -> {
            Map<String, Object> task = requireAssigned(username, device, taskId, runCount);
            String biz = text(task.get("biz_code")); requireBiz(biz);
            Map<String, Object> policy = policy(biz);
            boolean global = "resource".equals(policy.get("dedupeMode"));
            if (global && resourceIdValue.isEmpty()) throw new ApiException("此业务上传必须提供 resourceId");
            String key = global ? hash("resource", policy.get("targetApp"), policy.get("resourceType"), resourceIdValue) : "";
            Map<String, Object> resource = key.isEmpty() ? null : resource(key);
            if (global && text(policy.get("targetApp")).isEmpty()) throw new ApiException("业务缺少 targetApp 去重配置");
            List<Map<String, Object>> deliveries = Db.query("SELECT * FROM crawler_collection_delivery WHERE message_id = ? FOR UPDATE", messageId);
            Map<String, Object> old = deliveries.isEmpty() ? null : deliveries.get(0);
            Map<String, Object> oldMetadata = old == null ? null : objectParams(text(old.get("metadata")));
            boolean legacy = oldMetadata != null && !oldMetadata.containsKey("sourceEndpoint");
            if (legacy && !endpoint.isEmpty()) throw new ApiException(409, "旧投递未记录来源接口，不能用同一recordKey迁移来源");
            String dataHash = legacy
                    ? hash(canonical(data), resourceIdValue, word, biz, policy.get("targetApp"), policy.get("resourceType"), policy.get("dedupeMode"))
                    : hash(canonical(data), resourceIdValue, word, biz, policy.get("targetApp"), policy.get("resourceType"), policy.get("dedupeMode"), endpoint);
            if (old != null && (!dataHash.equals(text(old.get("data_hash"))) || !key.equals(text(old.get("resource_key"))))) {
                throw new ApiException(409, "同一 recordKey 不能更换数据、资源标识或来源接口");
            }
            if (resource == null && global) { insertResource(key, text(policy.get("targetApp")), text(policy.get("resourceType")), resourceIdValue, taskId, false); resource = resource(key); }
            if (global) addSource(key, number(resource.get("task_id")), task, number(task.get("parent_id")), word);
            if (old != null && "confirmed".equals(text(old.get("state")))) return uploadResult(messageId, true, true, false, oldMetadata);
            boolean refresh = resource != null && number(resource.get("task_id")) == taskId
                    && number(Db.cell("SELECT next_run_count FROM crawler_collection_replay WHERE task_id = ?", taskId)) == runCount
                    && (number(resource.get("success_task_id")) != taskId || number(resource.get("success_run_count")) != runCount);
            if (global && number(resource.get("collected")) == 1 && !refresh) {
                Object metadata = Db.cell("SELECT metadata FROM crawler_collection_delivery WHERE id = ?", number(resource.get("last_delivery_id")));
                return uploadResult(messageId, false, true, true, metadata == null ? null : objectParams(text(metadata)));
            }
            if (old != null && !(oldMetadata.get("deliveryRoute") instanceof Map<?, ?>)) {
                throw new ApiException(409, "旧未确认投递缺少路由快照，无法安全重试；请人工核对后重跑原任务");
            }
            if (old != null && "publishing".equals(text(old.get("state"))) && number(old.get("lease_until")) > now()) {
                throw new ApiException(409, "此记录正在发布，请使用原 recordKey 稍后重试");
            }
            if (global && Db.cell("SELECT message_id FROM crawler_collection_delivery WHERE resource_key = ?"
                    + " AND state = 'publishing' AND lease_until > ? AND message_id <> ? LIMIT 1", key, now(), messageId) != null) {
                throw new ApiException(409, "此资源正在发布，请稍后重试");
            }
            List<Map<String, Object>> sourceSnapshot = global ? allSources(key) : List.of(sourceView(task, number(task.get("parent_id")), word));
            Map<String, Object> envelope = old == null ? map("schemaVersion", 1, "messageId", messageId, "taskId", taskId, "runCount", runCount,
                    "level", number(task.get("level")), "bizCode", biz, "targetApp", policy.get("targetApp"),
                    "resourceType", policy.get("resourceType"), "resourceId", resourceIdValue, "recordKey", record,
                    "device", deviceName(device, username), "createdAt", now(), "sourceEndpoint", endpoint,
                    "deliveryRoute", freezeRoute(CollectorDelivery.route(url, text(policy.get("targetApp")))),
                    "sources", sourceSnapshot.subList(0, Math.min(sourceSnapshot.size(), 200)), "sourcesTruncated", sourceSnapshot.size() > 200)
                    : oldMetadata;
            long deliveryId;
            if (old == null) deliveryId = number(Db.execute("INSERT INTO crawler_collection_delivery (message_id,task_id,run_count,record_key,data_hash,"
                    + "resource_key,metadata,state,lease_token,lease_until,created_at) VALUES (?,?,?,?,?,?,?,'publishing',?,?,?)",
                    messageId, taskId, runCount, record, dataHash, key, Json.write(envelope), leaseToken, now() + 120, now()).get("insertId"));
            else {
                deliveryId = number(old.get("id"));
                Db.execute("UPDATE crawler_collection_delivery SET state='publishing',lease_token=?,lease_until=?"
                        + " WHERE message_id=? AND state<>'confirmed'", leaseToken, now() + 120, messageId);
            }
            envelope.put("data", data);
            return map("envelope", envelope, "resourceKey", key, "deliveryId", deliveryId);
        });
        if (!reservation.containsKey("envelope")) return reservation;
        try {
            @SuppressWarnings("unchecked") Map<String, Object> envelope = (Map<String, Object>) reservation.get("envelope");
            Map<String, Object> ack = CollectorDelivery.publish(envelope);
            if (ack == null || !Boolean.TRUE.equals(ack.get("confirmed"))) throw new ApiException(502, "消息队列未确认接收，请使用原 recordKey 重试");
            // The MQ acknowledgement remains a fact even if this task expires while waiting for the network.
            // Finalization uses the previously validated reservation, not a new user-controlled operation.
            synchronized (AuthManager.class) { synchronized (Db.class) {
                Db.txBegin();
                try {
                    Db.execute("UPDATE crawler_collection_delivery SET state='confirmed',lease_until=0,confirmed_at=? WHERE message_id=?", now(), messageId);
                    String key = text(reservation.get("resourceKey"));
                    if (!key.isEmpty()) Db.execute("UPDATE crawler_collection_resource SET collected=1,success_task_id=?,success_run_count=?,collected_at=?,last_delivery_id=?"
                            + " WHERE resource_key=? AND last_delivery_id<=?", taskId, runCount, now(), reservation.get("deliveryId"), key, reservation.get("deliveryId"));
                    Db.txCommit();
                } catch (RuntimeException | Error e) { try { Db.txRollback(); } catch (RuntimeException ignored) { } throw e; }
            } }
            @SuppressWarnings("unchecked") Map<String, Object> deliveredEnvelope = (Map<String, Object>) reservation.get("envelope");
            return uploadResult(messageId, true, false, false, deliveredEnvelope);
        } catch (RuntimeException failure) {
            synchronized (AuthManager.class) { synchronized (Db.class) {
                try { Db.execute("UPDATE crawler_collection_delivery SET state='pending',lease_until=0 WHERE message_id=?"
                        + " AND lease_token=? AND state='publishing'", messageId, leaseToken); }
                catch (RuntimeException ignored) { /* Preserve the original delivery/DB failure. */ }
            } }
            throw failure;
        }
    }

    static Map<String, Object> runtimeConfig(String username, String token, long taskId) {
        return locked(username, token, false, () -> {
            Map<String, Object> task = requireTask(taskId); requireAccess(task, username);
            Map<String, Object> config = map("taskId", taskId, "bizCode", task.get("biz_code"));
            config.putAll(policy(text(task.get("biz_code"))));
            config.putAll(CollectorSettings.runtimePolicy(text(config.get("targetApp"))));
            return config;
        });
    }

    static Map<String, Object> notifyEvent(String username, String token, String device, long taskId, int runCount,
                                          String event, String targetApp, String account) {
        if (!Set.of("quota", "cooldown", "upload_failure", "task_failure").contains(text(event))) throw new ApiException("event 无效");
        String app = optional(targetApp, 255, "targetApp"), identity = optional(account, 128, "account");
        Map<String, Object> context = locked(username, token, false, () -> {
            Map<String, Object> task = requireAssigned(username, device, taskId, runCount);
            Map<String, Object> policy = policy(text(task.get("biz_code")));
            String actualApp = text(policy.get("targetApp"));
            if (!app.isEmpty() && !app.equals(actualApp)) throw new ApiException("targetApp 与业务配置不一致");
            return map("taskId", taskId, "runCount", runCount, "level", task.get("level"), "bizCode", task.get("biz_code"),
                    "device", deviceName(device, username), "targetApp", actualApp, "account", identity);
        });
        return CollectorDelivery.notifyEvent(event, context);
    }

    static Map<String, Object> sources(String username, String token, long taskId, long afterId, int limit) {
        page(afterId, limit);
        return locked(username, token, false, () -> {
            requireAccess(requireTask(taskId), username);
            List<Map<String, Object>> rows = visibleSources(username, taskId, afterId, limit + 1);
            boolean more = rows.size() > limit;
            List<Map<String, Object>> items = new ArrayList<>(rows.subList(0, Math.min(limit, rows.size())));
            return map("items", items, "hasMore", more, "nextCursor", items.isEmpty() ? afterId : items.get(items.size() - 1).get("id"));
        });
    }

    /** Under AuthManager -> Db locks, after a successful user-requested Task.Run. */
    static Map<String, Object> resetBusinessTasks(String username, String token, long bizId, boolean preview) {
        return locked(username, token, !preview, () -> {
            if (!AuthManager.ADMIN_GROUP.equals(AuthManager.findUser(username).group))
                throw new ApiException(403, "重置业务任务仅 admin 组可用");
            List<Map<String, Object>> businesses = Db.query("SELECT id,code,name,enabled FROM crawler_business WHERE id = ?", bizId);
            if (businesses.isEmpty()) throw new ApiException("业务不存在：" + bizId);
            Map<String, Object> business = businesses.get(0);
            List<Map<String, Object>> tasks = Db.query("SELECT id,status,enabled FROM crawler_task WHERE biz_code = ? AND level = 0 ORDER BY id"
                    + (preview ? "" : " FOR UPDATE"), text(business.get("code")));
            int running = 0, success = 0, failed = 0, paused = 0, reset = 0;
            for (Map<String, Object> task : tasks) {
                String status = text(task.get("status"));
                if ("running".equals(status)) { running++; continue; }
                if ("success".equals(status)) success++;
                if ("fail".equals(status)) failed++;
                if (number(task.get("enabled")) != 1) paused++;
                if (!preview) {
                    long taskId = number(task.get("id"));
                    TaskManager.taskRun(taskId, username, true);
                    allowReplay(taskId);
                    reset++;
                }
            }
            return map("bizId", bizId, "bizCode", business.get("code"), "bizName", business.get("name"),
                    "businessEnabled", number(business.get("enabled")) == 1, "preview", preview,
                    "total", tasks.size(), "resettable", tasks.size() - running, "running", running,
                    "success", success, "failed", failed, "paused", paused, "resetCount", reset);
        });
    }

    static void allowReplay(long taskId) {
        Map<String, Object> task = requireTask(taskId);
        Db.execute("INSERT INTO crawler_collection_replay (task_id,next_run_count,created_at) VALUES (?,?,?)"
                + " ON DUPLICATE KEY UPDATE next_run_count=VALUES(next_run_count),created_at=VALUES(created_at)",
                taskId, number(task.get("run_count")) + 1, now());
    }

    /** Only generated detail tasks are reusable; discovery/root tasks must continue finding new resources. */
    static Map<String, Object> reuseCollected(String username, long taskId) {
        Map<String, Object> task = requireTask(taskId);
        requireAccess(task, username);
        if (number(task.get("enabled")) != 1 || "running".equals(text(task.get("status")))) return null;
        if (number(task.get("next_run_at")) > now()) return null;
        List<Map<String, Object>> resources = Db.query("SELECT resource_key,collected FROM crawler_collection_resource WHERE task_id=? AND managed_detail=1 LIMIT 1", taskId);
        if (resources.isEmpty()) return null;
        Map<String, Object> resource = resources.get(0);
        if (Db.cell("SELECT message_id FROM crawler_collection_delivery WHERE resource_key=? AND state='publishing' AND lease_until>? LIMIT 1",
                resource.get("resource_key"), now()) != null) {
            return map("taskId", taskId, "claimed", false, "status", task.get("status"), "reason", "resource_publishing");
        }
        if (number(resource.get("collected")) != 1 || number(Db.cell("SELECT next_run_count FROM crawler_collection_replay WHERE task_id = ?", taskId))
                == number(task.get("run_count")) + 1) return null;
        long interval = number(task.get("interval_seconds"));
        Db.execute("UPDATE crawler_task SET status='success',last_status='success',last_message=?,last_finish_at=?,next_run_at=? WHERE id=? AND status<>'running'",
                "资源已成功采集，本轮复用已采标识", now(), interval > 0 ? now() + interval : 0, taskId);
        return map("taskId", taskId, "claimed", false, "status", "success", "reason", "already_collected", "reused", true);
    }

    /** Caller must hold AuthManager.class then Db.class. The row is a snapshot, not an authorization token. */
    static Map<String, Object> requireAssigned(String username, String device, long taskId, int runCount) {
        requireUser(username);
        Map<String, Object> task = requireTask(taskId); requireAccess(task, username);
        String actualDevice = deviceName(device, username);
        List<Map<String, Object>> devices = Db.query("SELECT username, enabled FROM crawler_device WHERE name = ?", actualDevice);
        if (devices.isEmpty() || !username.equals(text(devices.get(0).get("username")))
                || number(devices.get(0).get("enabled")) != 1 || !actualDevice.equals(text(task.get("device_name")))) {
            throw new ApiException(403, "任务未分配给当前账号的启用设备");
        }
        if (!"running".equals(text(task.get("status")))
                || runCount <= 0 || number(task.get("run_count")) != runCount) throw new ApiException(409, "任务已停止或执行轮次已变化");
        if (!framework.TaskProgressMonitor.deadlineValid(task)) {
            throw new ApiException(409, "当前任务轮次已超时");
        }
        return new LinkedHashMap<>(task);
    }

    private static boolean hasSuccessfulSource(Map<String, Object> task) {
        long taskId = number(task.get("id"));
        return Db.cell("SELECT 1 FROM crawler_collection_source s"
                + " LEFT JOIN crawler_task p ON p.id=s.source_task_id"
                + " LEFT JOIN crawler_collection_producer_success ok ON ok.task_id=s.source_task_id"
                + " WHERE s.detail_task_id=? AND s.source_task_id<>? AND (p.id IS NULL OR p.enabled=1)"
                + " AND ((p.status='success' AND p.run_count>=s.source_run_count) OR ok.run_count>=s.source_run_count) LIMIT 1",
                taskId, taskId) != null;
    }

    /** Read-only, bounded to the current discovery page. No task parameters or payloads are returned. */
    static Set<Long> successfulSources(List<Map<String, Object>> tasks) {
        if (tasks.isEmpty()) return Set.of();
        if (tasks.size() > 100) throw new ApiException("依赖查询超过单页上限");
        String placeholders = String.join(",", java.util.Collections.nCopies(tasks.size(), "?"));
        Object[] ids = tasks.stream().map(t -> t.get("id")).toArray();
        Set<Long> ready = new java.util.HashSet<>();
        for (Map<String, Object> row : Db.query("SELECT DISTINCT s.detail_task_id FROM crawler_collection_source s"
                + " LEFT JOIN crawler_task p ON p.id=s.source_task_id"
                + " LEFT JOIN crawler_collection_producer_success ok ON ok.task_id=s.source_task_id"
                + " WHERE s.detail_task_id IN (" + placeholders + ") AND s.source_task_id<>s.detail_task_id"
                + " AND (p.id IS NULL OR p.enabled=1)"
                + " AND ((p.status='success' AND p.run_count>=s.source_run_count) OR ok.run_count>=s.source_run_count)", ids))
            ready.add(number(row.get("detail_task_id")));
        return ready;
    }

    private static List<Map<String, Object>> visibleSources(String username, long taskId, long after, int limit) {
        List<Object> ps = new ArrayList<>(); ps.add(taskId); ps.add(after);
        String auth = accessSql("st", username, ps);
        ps.add(username); ps.add(limit);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : Db.query("SELECT s.*,r.resource_id,r.collected FROM crawler_collection_source s"
                + " LEFT JOIN crawler_collection_resource r ON r.resource_key=s.resource_key LEFT JOIN crawler_task st ON st.id=s.source_task_id"
                + " WHERE s.detail_task_id=? AND s.id>? AND (" + auth + " OR (st.id IS NULL AND s.source_submitter=?)) ORDER BY s.id LIMIT ?", ps.toArray())) {
            out.add(sourceRow(row));
        }
        return out;
    }

    private static List<Map<String, Object>> allSources(String key) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : Db.query("SELECT s.*,r.resource_id,r.collected FROM crawler_collection_source s"
                + " LEFT JOIN crawler_collection_resource r ON r.resource_key=s.resource_key WHERE s.resource_key = ? ORDER BY s.id LIMIT 201", key)) out.add(sourceRow(row));
        return out;
    }

    private static Map<String, Object> sourceRow(Map<String, Object> row) {
        return map("id", number(row.get("id")), "sourceTaskId", number(row.get("source_task_id")),
                "sourceRunCount", number(row.get("source_run_count")), "sourceBizCode", text(row.get("source_biz_code")),
                "level", number(row.get("source_level")), "rootTaskId", number(row.get("root_task_id")),
                "parentTaskId", number(row.get("parent_task_id")), "sourceWord", text(row.get("source_word")),
                "resourceId", text(row.get("resource_id")), "collected", number(row.get("collected")) == 1);
    }

    private static Map<String, Object> sourceView(Map<String, Object> task, long parentId, String word) {
        return map("sourceTaskId", number(task.get("id")), "sourceRunCount", number(task.get("run_count")),
                "sourceBizCode", text(task.get("biz_code")), "level", number(task.get("level")),
                "rootTaskId", rootId(task), "parentTaskId", parentId, "sourceWord", word);
    }

    private static void addSource(String key, long detailTaskId, Map<String, Object> source, long parentId, String word) {
        long id = number(source.get("id"));
        // The dependency belongs to the first discovery of this source relation.
        // Rediscovery must not replace an already satisfied round with a later failed round.
        Db.execute("INSERT INTO crawler_collection_source (source_key,resource_key,detail_task_id,source_task_id,source_run_count,source_level,"
                + "source_biz_code,source_submitter,root_task_id,parent_task_id,source_word,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)"
                + " ON DUPLICATE KEY UPDATE detail_task_id=VALUES(detail_task_id)",
                hash(key, id, parentId, word), key, detailTaskId, id, number(source.get("run_count")), number(source.get("level")),
                text(source.get("biz_code")), text(source.get("submitter")), rootId(source), parentId, word, now());
    }

    private static long rootId(Map<String, Object> task) {
        Map<String, Object> current = task;
        for (int i = 0; i < 2 && number(current.get("parent_id")) > 0; i++) {
            List<Map<String, Object>> parents = Db.query("SELECT * FROM crawler_task WHERE id = ?", number(current.get("parent_id")));
            if (parents.isEmpty()) break;
            current = parents.get(0);
        }
        return number(current.get("id"));
    }

    private static Map<String, Object> resource(String key) {
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_collection_resource WHERE resource_key = ? FOR UPDATE", key);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static void insertResource(String key, String app, String type, String id, long taskId, boolean managedDetail) {
        Db.execute("INSERT INTO crawler_collection_resource (resource_key,target_app,resource_type,resource_id,task_id,managed_detail,created_at) VALUES (?,?,?,?,?,?,?)",
                key, app, type, id, taskId, managedDetail ? 1 : 0, now());
    }

    static Map<String, Object> requireTask(long taskId) {
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_task WHERE id = ?", taskId);
        if (rows.isEmpty()) throw new ApiException(404, "任务不存在：" + taskId);
        return rows.get(0);
    }

    static void requireAccess(Map<String, Object> task, String username) {
        requireUser(username);
        if (TaskManager.canExecuteTask(task, username)) return;
        throw new ApiException(403, "未获授权执行此任务");
    }

    private static String accessSql(String alias, String username, List<Object> ps) {
        requireUser(username);
        if (admin(username)) return "1=1";
        ps.add(username); ps.add(username); ps.add(username); ps.add(username); ps.add(username); ps.add(username);
        return "(" + alias + ".submitter=? OR EXISTS (SELECT 1 FROM crawler_task_executor e WHERE e.task_id=" + alias + ".id AND e.username=?)"
                + " OR EXISTS (SELECT 1 FROM crawler_task_executor e WHERE e.task_id=" + alias + ".parent_id AND e.username=?)"
                + " OR EXISTS (SELECT 1 FROM crawler_task p JOIN crawler_task_executor e ON e.task_id=p.parent_id"
                + " WHERE p.id=" + alias + ".parent_id AND e.username=?)"
                + " OR EXISTS (SELECT 1 FROM crawler_business_device bd JOIN crawler_business b ON b.id=bd.business_id"
                + " JOIN crawler_device d ON d.id=bd.device_id WHERE b.code=" + alias + ".biz_code"
                + " AND b.enabled=1 AND d.enabled=1 AND d.username=?)"
                + " OR (" + alias + ".status='running' AND EXISTS (SELECT 1 FROM crawler_device d"
                + " WHERE d.name=" + alias + ".device_name AND d.username=?)))";
    }

    private static void requireBiz(String biz) {
        List<Map<String, Object>> rows = Db.query("SELECT enabled FROM crawler_business WHERE code = ?", biz);
        if (rows.isEmpty() || number(rows.get(0).get("enabled")) != 1) throw new ApiException("业务不存在或已停用：" + biz);
    }

    private static boolean admin(String username) {
        AuthManager.User user = AuthManager.findUser(username);
        return user != null && AuthManager.ADMIN_GROUP.equals(user.group);
    }

    private static Map<String, Object> taskView(Map<String, Object> row, String username) {
        List<Object> childParams = new ArrayList<>(); childParams.add(number(row.get("id")));
        String childAccess = accessSql("c", username, childParams);
        long children = row.containsKey("child_count") ? number(row.get("child_count"))
                : number(Db.cell("SELECT COUNT(*) FROM crawler_task c WHERE c.parent_id=? AND " + childAccess, childParams.toArray()));
        return map("id", number(row.get("id")), "taskId", number(row.get("id")), "name", text(row.get("name")),
                "bizCode", text(row.get("biz_code")), "level", number(row.get("level")), "parentTaskId", number(row.get("parent_id")),
                "parentId", number(row.get("parent_id")), "childCount", children, "submitter", text(row.get("submitter")),
                "deviceName", text(row.get("device_name")), "lastStatus", text(row.get("last_status")),
                "lastMessage", text(row.get("last_message")), "lastFinishAt", number(row.get("last_finish_at")),
                "createdAt", number(row.get("created_at")), "lastRunAt", number(row.get("last_run_at")),
                "params", objectParams(text(row.get("params"))), "status", text(row.get("status")), "runCount", number(row.get("run_count")),
                "paramsJson", text(row.get("params")),
                "enabled", number(row.get("enabled")) == 1, "nextRunAt", number(row.get("next_run_at")),
                "timeoutSeconds", number(row.get("timeout_seconds")), "intervalSeconds", number(row.get("interval_seconds")));
    }

    private static Map<String, Object> freezeRoute(Map<String, Object> route) {
        Map<String, Object> clean = new LinkedHashMap<>();
        for (String field : List.of("mode", "queueName", "exchange", "routingKey", "endpoint")) clean.put(field, text(route.get(field)));
        if (route.get("topologyVersion") instanceof Number version) clean.put("topologyVersion", version.intValue());
        if (route.containsKey("exchangeType")) clean.put("exchangeType", text(route.get("exchangeType")));
        return clean;
    }

    private static String queueName(Map<String, Object> metadata) {
        return metadata != null && metadata.get("deliveryRoute") instanceof Map<?, ?> route ? text(route.get("queueName")) : "";
    }

    private static Map<String, Object> uploadResult(String id, boolean confirmed, boolean duplicate, boolean skipped, Map<String, Object> metadata) {
        String exchange = metadata != null && metadata.get("deliveryRoute") instanceof Map<?, ?> route ? text(route.get("exchange")) : "";
        return map("messageId", id, "confirmed", confirmed, "duplicate", duplicate, "skipped", skipped,
                "reason", skipped ? "already_collected" : "", "published", confirmed && !duplicate,
                "queueName", queueName(metadata), "exchangeName", exchange);
    }

    private static Map<String, Object> objectParams(String raw) {
        if (raw == null || raw.isBlank()) return new LinkedHashMap<>();
        try { return new LinkedHashMap<>(Json.readMap(raw)); }
        catch (RuntimeException e) { throw new ApiException("params 必须为合法 JSON 对象"); }
    }

    private static String canonical(Object value) {
        if (value instanceof Map<?, ?> input) {
            Map<String, Object> sorted = new java.util.TreeMap<>();
            input.forEach((k, v) -> sorted.put(String.valueOf(k), canonicalValue(v)));
            return Json.write(sorted);
        }
        return Json.write(canonicalValue(value));
    }

    private static Object canonicalValue(Object value) {
        if (value instanceof Map<?, ?> input) {
            Map<String, Object> sorted = new java.util.TreeMap<>();
            input.forEach((k, v) -> sorted.put(String.valueOf(k), canonicalValue(v))); return sorted;
        }
        if (value instanceof List<?> input) return input.stream().map(CollectionStore::canonicalValue).toList();
        return value;
    }

    private static String hash(Object... values) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(Json.write(values).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(bytes);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void page(long afterId, int limit) { if (afterId < 0 || limit < 1 || limit > 500) throw new ApiException("分页参数超出范围"); }
    private static String required(String value, int max, String name) {
        String result = optional(value, max, name);
        if (result.isEmpty()) throw new ApiException(name + " 不能为空"); return result;
    }
    private static String optional(String value, int max, String name) {
        String result = value == null ? "" : value.trim();
        if (result.length() > max || result.codePoints().anyMatch(c -> Character.isISOControl(c))) throw new ApiException(name + " 长度或字符无效");
        return result;
    }
    private static String deviceName(String device, String username) { return device == null || device.isBlank() ? username : device.trim(); }
    private static long number(Object value) { return value == null ? 0 : value instanceof Number n ? n.longValue() : Long.parseLong(value.toString()); }
    private static String text(Object value) { return value == null ? "" : value.toString(); }
    private static long now() { return System.currentTimeMillis() / 1000; }
    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) out.put((String) pairs[i], pairs[i + 1]); return out;
    }
}
