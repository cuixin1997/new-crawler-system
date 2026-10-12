package api;

import framework.Api;
import framework.ApiException;
import framework.ApiParam;
import framework.AuthManager;
import framework.Desc;
import framework.ReturnNote;
import framework.Title;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 权限管理接口（仅 admin 组可调用，由框架内置规则保证）。
 * 也可打开 /admin 可视化管理页完成同样的配置。
 */
@Title("权限管理")
@Desc("管理用户、权限组、API 分组与访问规则；全部接口仅 admin 组可用，需先 Auth.Login 获取 token")
public class Admin extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("groupadd", List.of(
                new ApiParam("name").require(true).min(1).max(32).desc("权限组名，如：爬虫组"),
                new ApiParam("desc").max(200).desc("组说明")
        ));
        rules.put("groupdel", List.of(
                new ApiParam("name").require(true).desc("要删除的权限组名（组下有用户时拒绝）")
        ));
        rules.put("groupsetdesc", List.of(
                new ApiParam("name").require(true).desc("权限组名"),
                new ApiParam("desc").max(200).desc("新的组说明")
        ));
        rules.put("useradd", List.of(
                new ApiParam("username").require(true).min(2).max(32).desc("用户名：字母/数字/下划线/横线/中文"),
                new ApiParam("password").require(true).min(6).max(64).desc("初始密码，至少 6 位"),
                new ApiParam("group").require(true).desc("所属权限组名")
        ));
        rules.put("userdel", List.of(
                new ApiParam("username").require(true).desc("要删除的用户名（内置 admin 不可删）")
        ));
        rules.put("usersetgroup", List.of(
                new ApiParam("username").require(true).desc("用户名"),
                new ApiParam("group").require(true).desc("新的权限组名（立即生效，无需重新登录）")
        ));
        rules.put("userresetpassword", List.of(
                new ApiParam("username").require(true).desc("用户名"),
                new ApiParam("newPassword").require(true).min(6).max(64).desc("新密码，至少 6 位（该用户全部登录会下线）")
        ));
        rules.put("apigroupadd", List.of(
                new ApiParam("name").require(true).min(1).max(32).desc("API 分组名，如：爬虫接口"),
                new ApiParam("apis").type("array").require(true).desc("组内接口，逗号分隔，支持 类.方法 精确与 类.* 通配，如 Crawler.*,Report.Export"),
                new ApiParam("desc").max(200).desc("分组说明")
        ));
        rules.put("apigroupsetapis", List.of(
                new ApiParam("name").require(true).desc("API 分组名"),
                new ApiParam("apis").type("array").require(true).desc("新的接口列表，逗号分隔")
        ));
        rules.put("apigroupdel", List.of(
                new ApiParam("name").require(true).desc("要删除的 API 分组名（其授权规则一并删除）")
        ));
        rules.put("rulesetservice", List.of(
                new ApiParam("service").require(true).max(128).desc("接口名，格式 类名.方法名，如 Demo.echo"),
                new ApiParam("access").type("enum").require(true).range("public", "login", "groups").desc("访问级别：public 公开 / login 需登录 / groups 限指定权限组"),
                new ApiParam("allowGroups").type("array").desc("access=groups 时的权限组列表，逗号分隔")
        ));
        rules.put("ruledelservice", List.of(
                new ApiParam("service").require(true).max(128).desc("接口名（删除后恢复默认公开）")
        ));
        rules.put("rulesetapigroup", List.of(
                new ApiParam("apiGroup").require(true).desc("API 分组名"),
                new ApiParam("access").type("enum").require(true).range("public", "login", "groups").desc("访问级别：public 公开 / login 需登录 / groups 限指定权限组"),
                new ApiParam("allowGroups").type("array").desc("access=groups 时的权限组列表，逗号分隔")
        ));
        rules.put("ruledelapigroup", List.of(
                new ApiParam("apiGroup").require(true).desc("API 分组名（删除后组内接口恢复默认公开）")
        ));
        rules.put("sessionkick", List.of(
                new ApiParam("token").require(true).desc("要踢下线的会话 token")
        ));
        rules.put("tokenexpireset", List.of(
                new ApiParam("hours").type("int").require(true).min(1).max(8760).desc("token 有效期（小时，1~8760）")
        ));
        return rules;
    }

    // ---------------- 概览 ----------------

    @Title("权限概览")
    @Desc("用户/组/规则统计与在线会话数，/admin 管理页首页数据来源")
    @ReturnNote("users 用户数; groups 权限组数; apiGroups API分组数; serviceRules 接口规则数; apiGroupRules 分组规则数; online 在线会话数; tokenExpireHours token有效期(小时)")
    public Object overview() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("users", AuthManager.userInfos().size());
        data.put("groups", AuthManager.groupList().size());
        data.put("apiGroups", AuthManager.apiGroupList().size());
        data.put("serviceRules", AuthManager.serviceRuleList().size());
        data.put("apiGroupRules", AuthManager.apiGroupRuleList().size());
        data.put("online", AuthManager.sessionList().size());
        data.put("tokenExpireHours", AuthManager.tokenExpireHours());
        return data;
    }

    // ---------------- 权限组 ----------------

    @Title("权限组列表")
    @Desc("全部权限组（admin 为内置超级管理员组）")
    @ReturnNote("name 组名; desc 组说明")
    public Object groupList() {
        return AuthManager.groupList();
    }

    @Title("新建权限组")
    @Desc("创建一个权限组，之后可把用户归入该组并给接口授权")
    @ReturnNote("ok 创建成功")
    public Object groupAdd() {
        AuthManager.groupAdd(getString("name"), getString("desc"));
        return ok();
    }

    @Title("删除权限组")
    @Desc("删除权限组；组下仍有用户时拒绝，引用该组的授权会同步清理")
    @ReturnNote("ok 删除成功")
    public Object groupDel() {
        AuthManager.groupDel(getString("name"));
        return ok();
    }

    @Title("修改组说明")
    @Desc("更新权限组的说明文字")
    @ReturnNote("ok 修改成功")
    public Object groupSetDesc() {
        AuthManager.groupSetDesc(getString("name"), getString("desc"));
        return ok();
    }

    // ---------------- 用户 ----------------

    @Title("用户列表")
    @Desc("全部账号（不含密码）与所属权限组")
    @ReturnNote("username 用户名; group 所属权限组; createdAt 创建时间戳(秒)")
    public Object userList() {
        return AuthManager.userInfos();
    }

    @Title("新建用户")
    @Desc("创建账号并归入指定权限组")
    @ReturnNote("ok 创建成功")
    public Object userAdd() {
        AuthManager.userAdd(getString("username"), getString("password"), getString("group"));
        return ok();
    }

    @Title("删除用户")
    @Desc("删除账号并使其登录立即失效（内置 admin 不可删）")
    @ReturnNote("ok 删除成功")
    public Object userDel() {
        AuthManager.userDel(getString("username"));
        return ok();
    }

    @Title("调整用户权限组")
    @Desc("把用户移到另一个权限组，权限立即生效（无需重新登录）")
    @ReturnNote("ok 调整成功")
    public Object userSetGroup() {
        AuthManager.userSetGroup(getString("username"), getString("group"));
        return ok();
    }

    @Title("重置用户密码")
    @Desc("管理员直接设置新密码，该用户全部登录会话下线")
    @ReturnNote("ok 重置成功")
    public Object userResetPassword() {
        AuthManager.userResetPassword(getString("username"), getString("newPassword"));
        return ok();
    }

    // ---------------- API 分组 ----------------

    @Title("API 分组列表")
    @Desc("全部 API 分组及其包含的接口（支持 类.* 通配）")
    @ReturnNote("name 分组名; desc 说明; apis 接口模式列表")
    public Object apiGroupList() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AuthManager.ApiGroup g : AuthManager.apiGroupList()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", g.name);
            m.put("desc", g.desc);
            m.put("apis", g.apis);
            out.add(m);
        }
        return out;
    }

    @Title("新建 API 分组")
    @Desc("把一批接口归为一组，便于按分组批量授权")
    @ReturnNote("ok 创建成功")
    public Object apiGroupAdd() {
        AuthManager.apiGroupAdd(getString("name"), getString("desc"), getArray("apis"));
        return ok();
    }

    @Title("设置分组接口")
    @Desc("整体替换某 API 分组包含的接口列表")
    @ReturnNote("ok 设置成功")
    public Object apiGroupSetApis() {
        AuthManager.apiGroupSetApis(getString("name"), getArray("apis"));
        return ok();
    }

    @Title("删除 API 分组")
    @Desc("删除分组及其授权规则（不影响接口本身）")
    @ReturnNote("ok 删除成功")
    public Object apiGroupDel() {
        AuthManager.apiGroupDel(getString("name"));
        return ok();
    }

    // ---------------- 访问规则 ----------------

    @Title("规则列表")
    @Desc("全部接口级规则与 API 分组级规则")
    @ReturnNote("serviceRules 接口级规则; apiGroupRules 分组级规则; target 接口名或分组名; access 访问级别; allowGroups 允许的权限组")
    public Object ruleList() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("serviceRules", AuthManager.serviceRuleList());
        data.put("apiGroupRules", AuthManager.apiGroupRuleList());
        return data;
    }

    @Title("配置接口权限")
    @Desc("对单个接口配置访问级别（优先级最高，覆盖 API 分组规则），如 Demo.echo 仅限 组1")
    @ReturnNote("ok 配置成功")
    public Object ruleSetService() {
        AuthManager.ruleSetService(getString("service"), getString("access"), getArray("allowGroups"));
        return ok();
    }

    @Title("删除接口规则")
    @Desc("删除单个接口的规则，恢复默认公开（或回落到 API 分组规则）")
    @ReturnNote("ok 删除成功")
    public Object ruleDelService() {
        AuthManager.ruleDelService(getString("service"));
        return ok();
    }

    @Title("配置 API 分组权限")
    @Desc("对整个 API 分组批量配置访问级别（组内未配置接口级规则的接口生效）")
    @ReturnNote("ok 配置成功")
    public Object ruleSetApiGroup() {
        AuthManager.ruleSetApiGroup(getString("apiGroup"), getString("access"), getArray("allowGroups"));
        return ok();
    }

    @Title("删除 API 分组规则")
    @Desc("删除分组的授权规则，组内接口恢复默认公开")
    @ReturnNote("ok 删除成功")
    public Object ruleDelApiGroup() {
        AuthManager.ruleDelApiGroup(getString("apiGroup"));
        return ok();
    }

    // ---------------- 会话与配置 ----------------

    @Title("在线会话")
    @Desc("当前所有登录中的会话（已自动剔除过期）")
    @ReturnNote("token 会话凭证; username 用户名; group 所属组; loginAt 登录时间(秒); expireAt 过期时间(秒)")
    public Object sessionList() {
        return AuthManager.sessionList();
    }

    @Title("踢下线")
    @Desc("使指定 token 立即失效")
    @ReturnNote("ok 踢出成功")
    public Object sessionKick() {
        if (!AuthManager.sessionKick(getString("token"))) throw new ApiException("该 token 不存在或已失效");
        return ok();
    }

    @Title("设置 token 有效期")
    @Desc("调整登录 token 的有效期（小时），对之后的新登录生效")
    @ReturnNote("ok 设置成功")
    public Object tokenExpireSet() {
        AuthManager.setTokenExpireHours(getInt("hours"));
        return ok();
    }

    private static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }
}
