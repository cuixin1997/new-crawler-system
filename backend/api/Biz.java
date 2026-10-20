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
import java.util.ArrayList;
import java.util.LinkedHashSet;

/**
 * 业务管理接口：爬虫业务类型目录（提交任务时必选）。
 * List 需登录；Save/Delete 仅 admin 组。业务被任务引用时禁删（可停用）。
 */
@Title("业务管理")
@Desc("爬虫业务类型目录：code 唯一编码（执行器 hello 时按它声明支持的业务），name/descr 展示用，default_params 为提交任务时自动带入的默认参数")
public class Biz extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("save", List.of(
                new ApiParam("id").type("int").def("0").desc("业务 id：0=新增，>0=编辑"),
                new ApiParam("code").require(true).min(2).max(64).desc("业务编码：2-64 位字母/数字/下划线/横线，唯一"),
                new ApiParam("name").require(true).min(1).max(64).desc("业务名称"),
                new ApiParam("descr").max(255).desc("业务说明"),
                new ApiParam("defaultParams").max(4000).desc("默认参数 JSON 对象串，可空"),
                new ApiParam("targetApp").max(255).desc("目标APP包名，resource去重必填"),
                new ApiParam("resourceType").max(64).desc("资源类型，新增缺省detail"),
                new ApiParam("dedupeMode").max(16).desc("none/resource，新增缺省none；编辑不传保留"),
                new ApiParam("enabled").type("int").def("1").min(0).max(1).desc("1=启用 0=停用（停用后不可提交该业务任务）")
        ));
        rules.put("del", List.of(
                new ApiParam("id").type("int").require(true).desc("业务 id（已被任务使用时拒绝）")
        ));
        rules.put("devices", List.of(new ApiParam("id").type("int").require(true).min(1).desc("业务 id")));
        rules.put("setdevices", List.of(
                new ApiParam("id").type("int").require(true).min(1).desc("业务 id"),
                new ApiParam("deviceIds").require(true).max(12000).desc("设备编号 JSON 数组；[] 解除全部绑定，最多500台")
        ));
        return rules;
    }

    @Title("业务列表")
    @Desc("全部业务与在用任务数（taskCount）")
    @ReturnNote("数组：id/code/name/descr/defaultParams/enabled/createdAt/taskCount")
    public Object list() {
        List<Map<String, Object>> rows = CollectionStore.businesses();
        for (Map<String, Object> row : rows) row.put("boundDevices", TaskManager.bizDevices(((Number) row.get("id")).longValue()));
        return rows;
    }

    @Title("业务绑定设备")
    @Desc("查看业务绑定的设备，仅管理员可用")
    public Object devices() {
        requireAdmin();
        return TaskManager.bizDevices(getLong("id"));
    }

    @Title("设置业务绑定设备")
    @Desc("全量设置业务设备并授权其账号执行该业务任务，无需逐任务授权；空数组解绑全部，正在执行的本轮继续，之后不得再领取")
    public Object setDevices() {
        synchronized (AuthManager.class) {
            CollectionStore.requireSession(getUsername(), getToken());
            requireAdmin();
            Object parsed;
            try { parsed = framework.Json.read(getString("deviceIds")); }
            catch (RuntimeException invalid) { throw new ApiException("deviceIds 必须为正整数 JSON 数组"); }
            if (!(parsed instanceof List<?> values) || values.size() > 500)
                throw new ApiException("deviceIds 必须为最多500个正整数的 JSON 数组");
            LinkedHashSet<Long> ids = new LinkedHashSet<>();
            for (Object value : values) {
                if (!(value instanceof Long || value instanceof Integer) || ((Number) value).longValue() <= 0)
                    throw new ApiException("deviceIds 只接受正整数设备编号");
                ids.add(((Number) value).longValue());
            }
            TaskManager.setBizDevices(getLong("id"), new ArrayList<>(ids));
            return ok();
        }
    }

    @Title("保存业务")
    @Desc("新增或编辑业务（id=0 新增）；编码唯一")
    @ReturnNote("ok 保存成功")
    public Object save() {
        requireAdmin();
        CollectionStore.saveBusiness(getUsername(), getToken(), getLong("id"), getString("code"), getString("name"), getString("descr"),
                getString("defaultParams"), getInt("enabled") == 1, getString("targetApp"), getString("resourceType"), getString("dedupeMode"));
        return ok();
    }

    @Title("删除业务")
    @Desc("删除业务；已被任务引用时拒绝（可改为停用）")
    @ReturnNote("ok 删除成功")
    public Object del() {
        requireAdmin();
        CollectionStore.deleteBusiness(getUsername(), getToken(), getLong("id"));
        return ok();
    }

    private void requireAdmin() {
        AuthManager.User u = AuthManager.findUser(getUsername());
        if (u == null || !AuthManager.ADMIN_GROUP.equals(u.group)) {
            throw new ApiException(403, "业务管理操作仅 admin 组可用");
        }
    }

    private static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }
}
