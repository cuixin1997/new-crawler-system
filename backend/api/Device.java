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
 * 设备管理接口：爬虫执行器通过 WebSocket 长连接自动注册（见 TaskManager）。
 * List 需登录（任务页展示在线设备）；SetEnabled/Delete 仅 admin 组。
 */
@Title("设备管理")
@Desc("爬虫执行器设备：连上 ws://主机:8081 发 hello 即自动注册并保活在线状态。启停/删除仅 admin")
public class Device extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("setenabled", List.of(
                new ApiParam("id").type("int").require(true).desc("设备 id"),
                new ApiParam("enabled").type("int").require(true).min(0).max(1).desc("1=启用 0=停用（停用立即断开其连接）")
        ));
        rules.put("del", List.of(
                new ApiParam("id").type("int").require(true).desc("设备 id（在线设备拒绝删除）")
        ));
        rules.put("apps", List.of(new ApiParam("deviceId").type("long").require(true).min(1).desc("设备编号")));
        rules.put("reportapps", List.of(
                new ApiParam("device").require(true).min(1).max(64).desc("当前账号已注册的设备名"),
                new ApiParam("apps").require(true).max(262144).desc("应用名称和包名JSON数组，最多1000项/256KiB")
        ));
        return rules;
    }

    @Title("设备列表")
    @Desc("全部已注册设备与在线状态。boundBusinesses 为后台绑定的全部业务，含已停用业务；types 为执行器通过 WS hello 声明的能力，留空表示不额外限制已绑定业务")
    @ReturnNote("数组：id/name/username/boundBusinesses[{id,code,name,enabled}]/types/ip/online/enabled/registeredAt/lastOnlineAt/taskOk/taskFail/runningNow；未绑定时 boundBusinesses 为空数组")
    public Object list() {
        return TaskManager.deviceInfos();
    }

    @Title("设备已安装应用列表")
    @Desc("仅管理员读取设备同步的可启动应用名称/包名，包含更新时间；不读取应用内部数据")
    @ReturnNote("deviceId/deviceName/online/enabled/updatedAt/apps[{packageName,label}]")
    public Object apps() { return DeviceAppStore.read(getUsername(), getToken(), getLong("deviceId")); }

    @Title("上报本设备应用列表")
    @Desc("已登录执行器仅能上报自己已启用设备的可启动应用名称/包名；空数组表示成功扫描但没有可启动应用")
    public Object reportApps() { return DeviceAppStore.report(getUsername(), getToken(), getString("device"), getString("apps")); }

    @Title("启用/停用设备")
    @Desc("停用后设备连接立即断开，且无法再接入")
    @ReturnNote("ok 设置成功")
    public Object setenabled() {
        requireAdmin();
        TaskManager.deviceSetEnabled(getLong("id"), getInt("enabled") == 1);
        return ok();
    }

    @Title("删除设备")
    @Desc("删除设备记录（在线设备拒绝，先停用）")
    @ReturnNote("ok 删除成功")
    public Object del() {
        requireAdmin();
        TaskManager.deviceDelete(getLong("id"));
        return ok();
    }

    private void requireAdmin() {
        AuthManager.User u = AuthManager.findUser(getUsername());
        if (u == null || !AuthManager.ADMIN_GROUP.equals(u.group)) {
            throw new ApiException(403, "设备管理操作仅 admin 组可用");
        }
    }

    private static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }
}
