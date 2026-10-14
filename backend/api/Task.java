package api;

import framework.Api;
import framework.ApiException;
import framework.ApiParam;
import framework.AuthManager;
import framework.Desc;
import framework.ReturnNote;
import framework.TaskManager;
import framework.Title;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
                new ApiParam("level").type("int").def("-1").min(-1).max(2).desc("按级别过滤：-1=全部"),
                new ApiParam("status").max(16).desc("按状态过滤：pending/running/success/fail，空=全部"),
                new ApiParam("parentId").type("int").def("0").desc("按上级任务过滤：0=全部"),
                new ApiParam("mine").type("int").def("0").min(0).max(1).desc("1=只看自己的任务（admin 用，普通用户恒只看自己）")
        ));
        rules.put("log", List.of(
                new ApiParam("id").type("int").require(true).desc("任务 id"),
                new ApiParam("limit").type("int").def("200").min(1).max(500).desc("返回最近多少行（时间正序）")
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
        return rules;
    }

    @Title("提交任务")
    @Desc("创建爬虫任务并入队。跟任务可设 intervalSeconds 周期重复；1级/2级任务必须指定上级任务（也可由执行器跑完后自动派生）")
    @ReturnNote("id 新任务 id")
    public Object submit() {
        long id = TaskManager.taskSubmit(getUsername(), isAdmin(), getString("name"), getString("bizCode"),
                getInt("level"), getLong("parentId"), getString("params"), getInt("intervalSeconds"), getInt("timeoutSeconds"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        return data;
    }

    @Title("任务列表")
    @Desc("查任务及状态（含下级任务数 childCount）。admin 默认全部任务，普通用户只看自己的")
    @ReturnNote("数组：id/name/bizCode/level/parentId/params/submitter/intervalSeconds/timeoutSeconds/enabled/status/deviceName/lastStatus/lastMessage/lastFinishAt/runCount/createdAt/nextRunAt/lastRunAt/childCount")
    public Object list() {
        return TaskManager.taskList(getUsername(), isAdmin(), getInt("level"), getString("status"),
                getLong("parentId"), getInt("mine") == 1);
    }

    @Title("任务日志")
    @Desc("查看任务运行日志（执行器回报 + 系统调度记录），时间正序")
    @ReturnNote("数组：id 行号; line 日志内容; createdAt 时间戳(秒)")
    public Object log() {
        return TaskManager.taskLog(getUsername(), isAdmin(), getLong("id"), getInt("limit"));
    }

    @Title("立即执行")
    @Desc("把任务置为待执行并立刻入队（暂停中的任务会一并恢复；不影响间隔配置）")
    @ReturnNote("ok 已入队")
    public Object run() {
        TaskManager.taskRun(getLong("id"), getUsername(), isAdmin());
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

    private boolean isAdmin() {
        AuthManager.User u = AuthManager.findUser(getUsername());
        return u != null && AuthManager.ADMIN_GROUP.equals(u.group);
    }

    private static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }
}
