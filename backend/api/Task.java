package api;

import framework.Api;
import framework.ApiException;
import framework.ApiParam;
import framework.AuthManager;
import framework.Db;
import framework.Desc;
import framework.ReturnNote;
import framework.TaskManager;
import framework.Title;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 爬虫任务接口：提交（跟任务/1级/2级）、列表、日志、立即执行、暂停/恢复、编辑、删除。
 * 全部需登录（框架内置规则）；普通用户只能操作自己提交的任务，admin 可见全部。
 */
@Title("爬虫任务")
@Desc("提交与跟踪爬虫任务：跟任务（level 0，可设间隔周期跑列表）→ 1级任务（level 1，抓上级发现的目标）→ 2级任务（level 2）。系统只记录任务状态与运行日志")
public class Task extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("submit", List.of(
                new ApiParam("name").require(true).min(1).max(128).desc("任务名称"),
                new ApiParam("bizCode").require(true).min(2).max(64).desc("业务编码（须已存在于业务管理）"),
                new ApiParam("level").type("int").def("0").min(0).max(2).desc("任务级别：0 跟任务 / 1 一级 / 2 二级"),
                new ApiParam("parentId").type("int").def("0").desc("上级任务 id（level≥1 时必填，且上级级别须相邻）"),
                new ApiParam("params").max(4000).desc("任务参数 JSON 对象串，如 {\"url\":\"https://...\"}；留空用业务默认参数"),
                new ApiParam("intervalSeconds").type("int").def("0").desc("执行间隔秒数：0=一次性；≥10 则按间隔重复执行（跟任务常用）"),
                new ApiParam("timeoutSeconds").type("int").def("600").min(10).max(86400).desc("单次执行超时秒数，默认 600")
        ));
        rules.put("list", List.of(
                new ApiParam("beforeId").type("long").def("0").min(0).desc("兼容数组接口的倒序游标；新界面使用Task.Page"),
                new ApiParam("limit").type("int").def("100").min(1).max(100),
                new ApiParam("level").type("int").def("-1").min(-1).max(2).desc("按级别过滤：-1=全部"),
                new ApiParam("status").max(16).desc("按状态过滤：pending/running/success/fail，空=全部"),
                new ApiParam("parentId").type("int").def("0").desc("按上级任务过滤：0=全部"),
                new ApiParam("mine").type("int").def("0").min(0).max(1).desc("1=只看自己的任务（admin 用，普通用户恒只看自己）")
        ));
        rules.put("log", List.of(
                new ApiParam("id").type("int").require(true).desc("任务 id"),
                new ApiParam("limit").type("int").def("500").min(1).max(TaskManager.LOG_KEEP).desc("每次读取行数，最多5000行（时间正序）"),
                new ApiParam("afterId").type("long").def("0").min(0).desc("仅取此日志行号后的新增记录，与beforeId二选一"),
                new ApiParam("beforeId").type("long").def("0").min(0).desc("仅取此日志行号前的历史记录，与afterId二选一")
        ));
        rules.put("page", List.of(
                new ApiParam("bizCode").max(64),
                new ApiParam("level").type("int").def("-1").min(-1).max(2),
                new ApiParam("status").max(16),
                new ApiParam("parentId").type("long").def("0").min(0),
                new ApiParam("mine").type("int").def("0").min(0).max(1),
                new ApiParam("q").max(128).desc("数字精确匹配ID，其余按名称/业务搜索"),
                new ApiParam("page").type("int").def("0").min(0).max(1000000),
                new ApiParam("pageSize").type("int").def("50").min(1).max(100),
                new ApiParam("sort").def("id").max(32),
                new ApiParam("direction").def("desc").max(4)
        ));
        rules.put("run", List.of(new ApiParam("id").type("int").require(true).desc("任务 id")));
        rules.put("pause", List.of(new ApiParam("id").type("int").require(true).desc("任务 id")));
        rules.put("resume", List.of(new ApiParam("id").type("int").require(true).desc("任务 id")));
        rules.put("update", List.of(
                new ApiParam("id").type("int").require(true).desc("任务 id"),
                new ApiParam("name").max(128).desc("新任务名称（不传不改）"),
                new ApiParam("params").max(4000).desc("任务参数 JSON 对象串（不传不改，整体覆盖）"),
                new ApiParam("resetParams").type("int").def("0").min(0).max(1).desc("1=清空参数并恢复为业务默认参数（与 params 二选一）"),
                new ApiParam("intervalSeconds").type("int").desc("执行间隔秒数：0=一次性；≥10 按间隔重复（不传不改；改动后未在执行中的任务从现在起按新间隔重排下次执行时间）"),
                new ApiParam("timeoutSeconds").type("int").desc("单次执行超时秒数 10~86400（不传不改）")
        ));
        rules.put("delete", List.of(new ApiParam("id").type("int").require(true).desc("任务 id（有下级任务时拒绝）")));
        rules.put("pull", List.of(
                new ApiParam("taskId").type("int").require(true).desc("要拉取的任务编号（跟任务或子任务）"),
                new ApiParam("device").max(64).desc("设备名（缺省=登录账号名；首次拉取自动注册设备档，停用设备拒绝）")
        ));
        rules.put("devicesync", List.of(
                new ApiParam("device").max(64).desc("设备名，缺省使用登录账号名；自动注册并保活"),
                new ApiParam("afterAt").type("long").def("0").min(0).desc("上次返回的任务时间游标"),
                new ApiParam("afterId").type("long").def("0").min(0).desc("上次返回的任务编号游标")
        ));
        rules.put("deviceheartbeat", List.of(new ApiParam("device").max(64).desc("设备名，缺省使用登录账号名；仅注册/保活，不扫描任务")));
        rules.put("children", List.of(
                new ApiParam("parentTaskId").type("int").require(true).desc("父任务 id"),
                new ApiParam("afterId").type("long").def("0").min(0),
                new ApiParam("limit").type("int").def("100").min(1).max(100),
                new ApiParam("includeAncestors").type("int").def("0").min(0).max(1)
                        .desc("1=同时返回有待执行后代的已完成一级任务，供执行器遍历二级任务；默认 0 保持旧行为")
        ));
        rules.put("childrenpage", rules.get("children"));
        rules.put("bootstrap", List.of(
                new ApiParam("taskIds").require(true).min(1).max(2000)
                        .desc("关注的任务编号，逗号分隔，最多 100 个正整数；只读初始化，不认领任务或注册设备")
        ));
        rules.put("spawn", List.of(
                new ApiParam("runCount").type("int").require(true).min(1).desc("父任务当前执行轮次，由run/Pull返回"),
                new ApiParam("parentTaskId").type("int").require(true).desc("父任务 id（当前执行的 run 的 taskId）"),
                new ApiParam("device").max(64).desc("执行器设备名（须与 Pull 时一致；缺省=登录账号名）"),
                new ApiParam("name").max(128).desc("子任务名，缺省为 父任务名-L<级别>"),
                new ApiParam("bizCode").max(64).desc("业务编码，缺省继承父任务"),
                new ApiParam("params").max(4000).desc("任务参数 JSON 对象串，如 {\"url\":\"https://...\"}"),
                new ApiParam("intervalSeconds").type("int").def("0").desc("0=一次性；≥10 周期重复（跟任务常用）")
        ));
        rules.put("report", List.of(
                new ApiParam("runCount").type("int").require(true).min(1).desc("当前执行轮次，由run/Pull返回"),
                new ApiParam("taskId").type("int").require(true).desc("任务 id"),
                new ApiParam("status").require(true).desc("success / fail"),
                new ApiParam("message").max(1000).desc("结果说明（失败写明原因）"),
                new ApiParam("device").max(64).desc("设备名（须与 Pull 时一致，防串报）")
        ));
        // 注意：规则表按方法名全小写查找（ApiServer 用 toLowerCase 取 key），驼峰方法名的 key 必须全小写
        rules.put("addlog", List.of(
                new ApiParam("runCount").type("int").require(true).min(1).desc("当前执行轮次，由run/Pull返回"),
                new ApiParam("taskId").type("int").require(true).desc("任务 id"),
                new ApiParam("lines").require(true).max(8000).desc("日志行 JSON 数组串，如 [\"行1\",\"行2\"]；单条≤2000 字、单次≤100 条"),
                new ApiParam("device").max(64).desc("设备名（缺省=登录账号名）")
        ));
        rules.put("executorlist", List.of(
                new ApiParam("id").type("int").require(true).desc("任务 id（仅 admin 可查看）")
        ));
        rules.put("setexecutors", List.of(
                new ApiParam("id").type("int").require(true).desc("任务 id（仅 admin 可设置）"),
                new ApiParam("usernames").max(2000).desc("获授权的执行器账号，逗号分隔；留空撤销直接授权")
        ));
        rules.put("querybybiz", List.of(
                new ApiParam("bizCode").require(true).min(2).max(64).desc("执行业务或已关联来源业务编码"),
                new ApiParam("level").type("int").def("-1").min(-1).max(2),
                new ApiParam("status").max(16),
                new ApiParam("afterId").type("int").def("0").min(0),
                new ApiParam("limit").type("int").def("100").min(1).max(500)
        ));
        rules.put("createdetail", List.of(
                new ApiParam("sourceTaskId").type("int").require(true).min(1),
                new ApiParam("runCount").type("int").require(true).min(1).max(Integer.MAX_VALUE),
                new ApiParam("device").max(64),
                new ApiParam("detailId").require(true).min(1).max(256),
                new ApiParam("bizCode").max(64),
                new ApiParam("parentTaskId").type("int").def("0").min(0),
                new ApiParam("sourceWord").max(256),
                new ApiParam("params").max(4000),
                new ApiParam("name").max(128)
        ));
        rules.put("uploaddata", List.of(
                new ApiParam("taskId").type("int").require(true).min(1),
                new ApiParam("runCount").type("int").require(true).min(1).max(Integer.MAX_VALUE),
                new ApiParam("device").max(64),
                new ApiParam("resourceId").max(256),
                new ApiParam("recordKey").require(true).min(1).max(128),
                new ApiParam("data").require(true).max(20 * 1024 * 1024).desc("JSON 对象/数组，UTF-8最多20MiB"),
                new ApiParam("sourceWord").max(256),
                new ApiParam("sourceUrl").max(4096).desc("原拦截HTTP(S) URL；URL队列模式必填，只保留域名、端口和原始路径，不存query/fragment")
        ));
        rules.put("runtimeconfig", List.of(new ApiParam("taskId").type("int").require(true).min(1)));
        rules.put("sources", List.of(
                new ApiParam("taskId").type("int").require(true).min(1),
                new ApiParam("afterId").type("int").def("0").min(0),
                new ApiParam("limit").type("int").def("100").min(1).max(500)
        ));
        rules.put("notifyevent", List.of(
                new ApiParam("taskId").type("int").require(true).min(1),
                new ApiParam("runCount").type("int").require(true).min(1).max(Integer.MAX_VALUE),
                new ApiParam("device").max(64),
                new ApiParam("event").require(true).max(32),
                new ApiParam("targetApp").max(255),
                new ApiParam("account").max(128)
        ));
        return rules;
    }

    @Title("提交任务")
    @Desc("创建爬虫任务并入队。跟任务可设 intervalSeconds 周期重复；1级/2级任务必须指定上级任务（也可由执行器跑完后自动派生）")
    @ReturnNote("id 新任务 id")
    public Object submit() {
        synchronized (AuthManager.class) {
            CollectionStore.requireSession(getUsername(), getToken());
            synchronized (Db.class) {
                long id = TaskManager.taskSubmit(getUsername(), isAdmin(), getString("name"), getString("bizCode"),
                        getInt("level"), getLong("parentId"), getString("params"), getInt("intervalSeconds"), getInt("timeoutSeconds"));
                return Map.of("id", id);
            }
        }
    }

    @Title("任务列表")
    @Desc("查任务及状态（含下级任务数 childCount）。admin 默认全部任务，普通用户只看自己的")
    @ReturnNote("数组：id/name/bizCode/level/parentId/params/submitter/intervalSeconds/timeoutSeconds/enabled/status/deviceName/lastStatus/lastMessage/lastFinishAt/runCount/createdAt/nextRunAt/lastRunAt/childCount")
    public Object list() {
        return TaskManager.taskList(getUsername(), isAdmin(), getInt("level"), getString("status"),
                getLong("parentId"), getInt("mine") == 1, getLong("beforeId"), getInt("limit"));
    }

    @Title("分页查询任务")
    @Desc("数据库分页/搜索/排序。普通列表保持属主权限；按业务查询包含获授权的来源关联任务。每页最多100条")
    @ReturnNote("items/total/page/pageSize；page从0开始，删除导致越界时返回最后有效页")
    public Object page() {
        return CollectionStore.taskPage(getUsername(), getToken(), getString("bizCode"), getInt("level"), getString("status"),
                getLong("parentId"), getInt("mine") == 1, getString("q"), getInt("page"), getInt("pageSize"),
                getString("sort"), getString("direction"));
    }

    @Title("任务日志")
    @Desc("查看任务运行日志（执行器回报 + 系统调度记录），时间正序")
    @ReturnNote("数组：id 行号; line 日志内容; createdAt 时间戳(秒)")
    public Object log() {
        return TaskManager.taskLog(getUsername(), isAdmin(), getLong("id"), getInt("limit"), getLong("afterId"), getLong("beforeId"));
    }

    @Title("立即执行")
    @Desc("把任务置为待执行并立刻入队（暂停中的任务会一并恢复；不影响间隔配置）")
    @ReturnNote("ok 已入队")
    public Object run() {
        CollectionStore.ensure();
        synchronized (AuthManager.class) {
            CollectionStore.requireSession(getUsername(), getToken());
            synchronized (Db.class) {
                Db.txBegin();
                try {
                    TaskManager.taskRun(getLong("id"), getUsername(), isAdmin());
                    CollectionStore.allowReplay(getLong("id"));
                    Db.txCommit();
                } catch (RuntimeException | Error failure) {
                    try { Db.txRollback(); } catch (RuntimeException ignored) { }
                    throw failure;
                }
            }
        }
        return ok();
    }

    @Title("暂停任务")
    @Desc("暂停调度（正在执行的一轮会跑完，之后不再触发）")
    @ReturnNote("ok 已暂停")
    public Object pause() {
        TaskManager.taskPause(getLong("id"), getUsername(), isAdmin());
        return ok();
    }

    @Title("恢复任务")
    @Desc("恢复调度（间隔任务按 next_run_at 继续轮转）")
    @ReturnNote("ok 已恢复")
    public Object resume() {
        TaskManager.taskResume(getLong("id"), getUsername(), isAdmin());
        return ok();
    }

    @Title("编辑任务")
    @Desc("修改任务的名称/参数/执行间隔/超时（不传的项不改；params 整体覆盖，resetParams=1 恢复业务默认参数）。改间隔后，未在执行中的任务从现在起按新间隔重排下次执行时间；正在执行的本轮结束后按新间隔排下一轮")
    @ReturnNote("ok 已保存")
    public Object update() {
        Long interval = getString("intervalSeconds") == null ? null : getLong("intervalSeconds");
        Long timeout = getString("timeoutSeconds") == null ? null : getLong("timeoutSeconds");
        TaskManager.taskUpdate(getLong("id"), getUsername(), isAdmin(), getString("name"), getString("params"),
                getInt("resetParams") == 1, interval, timeout);
        return ok();
    }

    @Title("删除任务")
    @Desc("删除任务及其日志；有下级任务时拒绝")
    @ReturnNote("ok 已删除")
    public Object delete() {
        TaskManager.taskDelete(getLong("id"), getUsername(), isAdmin());
        return ok();
    }

    // ---------------- 拉取模式（执行器主动按编号拉任务，不维持 WS 长连接） ----------------

    @Title("拉取任务")
    @Desc("拉模式：按编号认领到期任务（原子认领，WS 推送与拉取互不双抢）。到期返回 claimed=true 与完整任务；"
            + "未到期/被抢先/停用返回 claimed=false 与当前状态，供客户端礼貌轮询。首次拉取自动注册设备档")
    @ReturnNote("claimed 是否认领成功; task 认领到的任务(taskId/name/bizCode/level/parentTaskId/timeoutSeconds/params); "
            + "未认领时返回 status/nextRunAt/intervalSeconds/reason")
    public Object pull() {
        CollectionStore.ensure();
        synchronized (AuthManager.class) {
            CollectionStore.requireSession(getUsername(), getToken());
            synchronized (Db.class) {
                if (!TaskManager.deviceReadyForTask(getUsername(), getLong("taskId"), getString("device")))
                    return Map.of("claimed", false, "reason", "设备未绑定该业务、业务已停用或设备忙碌");
                Map<String, Object> reused = CollectionStore.reuseCollected(getUsername(), getLong("taskId"));
                if (reused != null) return reused;
                Map<String, Object> claimed = TaskManager.pullTask(getUsername(), getLong("taskId"), getString("device"));
                if (Boolean.TRUE.equals(claimed.get("claimed")) && claimed.get("task") instanceof Map<?, ?> value) {
                    @SuppressWarnings("unchecked") Map<String, Object> task = (Map<String, Object>) value;
                    task.put("runCount", taskNumber(Db.cell("SELECT run_count FROM crawler_task WHERE id = ?", getLong("taskId"))));
                }
                return claimed;
            }
        }
    }

    @Title("同步设备业务与待执行任务")
    @Desc("自动注册/心跳并返回云端绑定的已启用业务，以及该账号获授权且到期的任务。"
            + "不认领、不重跑任务；不同业务的子任务独立分配。hasMore 时使用返回游标继续，扫描结束游标归零")
    @ReturnNote("device/bizCodes/taskIds/hasMore/afterAt/afterId；每页最多100任务")
    public Object deviceSync() {
        synchronized (AuthManager.class) {
            CollectionStore.requireSession(getUsername(), getToken());
        }
        Object result = TaskManager.deviceSync(getUsername(), getString("device"), getLong("afterAt"), getLong("afterId"));
        synchronized (AuthManager.class) { CollectionStore.requireSession(getUsername(), getToken()); }
        return result;
    }

    @Title("设备保活")
    @Desc("仅注册并保活已授权设备，不扫描任务或变更业务绑定；执行器独立心跳使用此接口")
    @ReturnNote("device/online；不返回任务列表")
    public Object deviceHeartbeat() {
        synchronized (AuthManager.class) {
            CollectionStore.requireSession(getUsername(), getToken());
            return TaskManager.deviceHeartbeat(getUsername(), getString("device"));
        }
    }

    @Title("按业务查询可执行任务")
    @Desc("游标分页，匹配执行业务或来源业务；只返回当前账号仍获执行授权的任务，不因来源关联自动授予共享任务权限")
    @ReturnNote("items/nextCursor/hasMore；items含taskId、params对象、sourceBizCodes、level、parentTaskId、runCount")
    public Object queryByBiz() {
        return CollectionStore.queryByBiz(getUsername(), getToken(), getString("bizCode"), getInt("level"),
                getString("status"), getLong("afterId"), getInt("limit"));
    }

    @Title("创建详情任务")
    @Desc("当前轮次创建下一级详情：跟任务默认创建一级，一级创建二级；跟任务可显式指定其一级子任务创建二级。新任务等待来源任务成功；已成功资源只补来源，不重新采集")
    @ReturnNote("taskId/created/duplicate/detailId/level/parentTaskId/collected/scheduled")
    public Object createDetail() {
        return CollectionStore.createDetail(getUsername(), getToken(), getString("device"), getLong("sourceTaskId"), getInt("runCount"),
                getString("detailId"), getString("bizCode"), getLong("parentTaskId"), getString("sourceWord"), getString("params"), getString("name"));
    }

    @Title("上传采集结果")
    @Desc("0/1/2级任务都可上传；去重按业务配置，MQ明确确认后才标记成功。不保存正文，失败需携原数据和recordKey重试；消费者按messageId幂等")
    @ReturnNote("messageId/confirmed/published/duplicate/skipped/reason/exchangeName/queueName；目标APP来自业务配置；skipped=已采资源仅补来源，未发送新消息")
    public Object uploadData() {
        return CollectionStore.upload(getUsername(), getToken(), getString("device"), getLong("taskId"), getInt("runCount"),
                getString("resourceId"), getString("recordKey"), getString("data"), getString("sourceWord"), getString("sourceUrl"));
    }

    @Title("任务运行配置")
    @Desc("任务可执行授权校验；领任务前可查目标APP、资源去重策略和APP统一限流配置，不认领任务")
    public Object runtimeConfig() { return CollectionStore.runtimeConfig(getUsername(), getToken(), getLong("taskId")); }

    @Title("任务来源关联")
    @Desc("当前任务和来源均按执行授权过滤，仅返回业务/关联词/根父任务等元数据，不返回其他来源参数")
    public Object sources() { return CollectionStore.sources(getUsername(), getToken(), getLong("taskId"), getLong("afterId"), getInt("limit")); }

    @Title("报告运行事件")
    @Desc("仅当前执行轮次可报告quota/cooldown/upload_failure/task_failure，通知仅携任务和APP等元数据")
    public Object notifyEvent() {
        return CollectionStore.notifyEvent(getUsername(), getToken(), getString("device"), getLong("taskId"), getInt("runCount"),
                getString("event"), getString("targetApp"), getString("account"));
    }

    @Title("子任务列表")
    @Desc("拉模式：列出父任务下可执行的子任务；includeAncestors=1 时也返回有待执行后代的一级任务供递归遍历")
    @ReturnNote("兼容数组，每次最多100条；完整遍历请使用Task.ChildrenPage的nextCursor/hasMore")
    public Object children() {
        return TaskManager.childTaskPage(getUsername(), getLong("parentTaskId"), getInt("includeAncestors") == 1,
                getLong("afterId"), getInt("limit")).get("items");
    }

    @Title("分页读取子任务")
    @Desc("按ID游标每页最多100条；hasMore为true时，即使items为空也须沿nextCursor继续。不认领任务")
    @ReturnNote("items/nextCursor/hasMore；权限过滤不会阻塞游标前进")
    public Object childrenPage() {
        return TaskManager.childTaskPage(getUsername(), getLong("parentTaskId"), getInt("includeAncestors") == 1,
                getLong("afterId"), getInt("limit"));
    }

    @Title("初始化业务列表")
    @Desc("只读获取关注任务及最多两层已启用子任务的业务编码，供执行器启动时拉取脚本包并恢复监听。"
            + "任务执行权限与 Pull/Children 一致；已完成任务仍参与，停用节点不加入且不继续下探。不会认领任务、修改状态或注册设备")
    @ReturnNote("bizCodes 去重后的业务编码数组；不含任务参数")
    public Object bootstrap() {
        String raw = getString("taskIds");
        if (raw == null || raw.isBlank() || raw.length() > 2000) {
            throw new ApiException("taskIds 必须为不超过 2000 字符的任务编号列表");
        }
        String[] parts = raw.split(",", -1);
        if (parts.length > 100) throw new ApiException("taskIds 最多 100 个任务编号");
        Set<Long> roots = new LinkedHashSet<>();
        for (String part : parts) {
            String value = part.trim();
            if (!value.matches("[0-9]+")) throw new ApiException("taskIds 只接受逗号分隔的正整数");
            try {
                long id = Long.parseLong(value);
                if (id <= 0) throw new NumberFormatException();
                roots.add(id);
            } catch (NumberFormatException e) {
                throw new ApiException("taskIds 包含无效任务编号");
            }
        }
        Set<String> bizCodes = new LinkedHashSet<>();
        Set<Long> visited = new LinkedHashSet<>();
        List<Long> frontier = new ArrayList<>();
        // Reuse the engine's executor permission check, including ancestor grants.
        // Match the authorization engine's AuthManager -> Db lock order.
        synchronized (AuthManager.class) {
            synchronized (Db.class) {
                for (long id : roots) {
                    TaskManager.childTasks(getUsername(), id, true);
                    List<Map<String, Object>> rows = Db.query(
                            "SELECT id, biz_code, enabled FROM crawler_task WHERE id = ?", id);
                    if (rows.isEmpty()) throw new ApiException("任务不存在：" + id);
                    Map<String, Object> row = rows.get(0);
                    if (taskNumber(row.get("enabled")) != 1) continue;
                    visited.add(id);
                    frontier.add(id);
                    addBootstrapBiz(bizCodes, row);
                }
                for (int depth = 0; depth < 2 && !frontier.isEmpty(); depth++) {
                    String placeholders = String.join(",", java.util.Collections.nCopies(frontier.size(), "?"));
                    List<Long> next = new ArrayList<>();
                    for (Map<String, Object> row : Db.query(
                            "SELECT id, biz_code FROM crawler_task WHERE enabled = 1 AND parent_id IN ("
                                    + placeholders + ") ORDER BY id", frontier.toArray())) {
                        long id = taskNumber(row.get("id"));
                        if (!visited.add(id)) continue;
                        try {
                            TaskManager.childTasks(getUsername(), id, true);
                        } catch (ApiException e) {
                            if (e.ret == 403) continue;
                            throw e;
                        }
                        addBootstrapBiz(bizCodes, row);
                        next.add(id);
                    }
                    frontier = next;
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("bizCodes", new ArrayList<>(bizCodes));
        return result;
    }

    private static long taskNumber(Object value) {
        return value instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(value));
    }

    private static void addBootstrapBiz(Set<String> bizCodes, Map<String, Object> row) {
        Object code = row.get("biz_code");
        if (code != null && !code.toString().isBlank()) bizCodes.add(code.toString());
    }

    @Title("派生子任务")
    @Desc("拉模式：执行器跑完上级任务后申报下级任务（与 WS spawn 同规则：级别=父+1 封顶 2 级、继承父超时与提交人、不设子任务数或全库任务总数的创建上限）")
    @ReturnNote("action=spawned; parentTaskId; taskId 新任务 id（0=被拒）; message 被拒原因（成功为空串）")
    public Object spawn() {
        return TaskManager.spawnChild(getUsername(), getString("device") == null ? getUsername() : getString("device"),
                getLong("parentTaskId"), getString("name"), getString("bizCode"),
                getString("params"), getLong("intervalSeconds"), getInt("runCount"));
    }

    @Title("回报执行结果")
    @Desc("拉模式：任务执行结束回报（success/fail）。与 WS status 同规则：校验任务派给哪个设备（防串报）、"
            + "间隔任务自动重排下一轮、已被超时结算的迟到回报忽略")
    @ReturnNote("ok 已记录")
    public Object report() {
        String st = getString("status");
        if (!"success".equals(st) && !"fail".equals(st)) {
            throw new ApiException("status 只接受 success / fail");
        }
        TaskManager.reportTask(getString("device"), getUsername(), getLong("taskId"), st, getString("message"), getInt("runCount"));
        return ok();
    }

    @Title("追加运行日志")
    @Desc("拉模式：批量追加任务运行日志（与 WS log 同规则：单条≤2000 字、单次≤100 条、只认自己拉取的任务）")
    @ReturnNote("ok 已写入")
    public Object addLog() {
        TaskManager.appendLogLines(getString("device"), getUsername(), getLong("taskId"), getString("lines"), getInt("runCount"));
        return ok();
    }

    @Title("查看执行器授权")
    @Desc("查看该任务的直接授权账号；上级任务授权自动覆盖下级任务。仅 admin 组可用")
    @ReturnNote("用户名数组")
    public Object executorList() {
        requireAdmin();
        return TaskManager.executorList(getLong("id"));
    }

    @Title("设置执行器授权")
    @Desc("设置可执行该任务及其下级任务的账号；留空撤销该任务的直接授权。仅 admin 组可用")
    @ReturnNote("ok 已保存")
    public Object setExecutors() {
        requireAdmin();
        String names = getString("usernames");
        TaskManager.setExecutors(getLong("id"), names == null || names.isBlank()
                ? List.of() : List.of(names.trim().split("[,，\\s]+")));
        return ok();
    }

    private boolean isAdmin() {
        AuthManager.User u = AuthManager.findUser(getUsername());
        return u != null && AuthManager.ADMIN_GROUP.equals(u.group);
    }

    private void requireAdmin() {
        if (!isAdmin()) throw new ApiException(403, "执行器授权仅 admin 组可管理");
    }

    private static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }
}
