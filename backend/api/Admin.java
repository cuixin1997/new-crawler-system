package api;

import framework.Api;
import framework.ApiException;
import framework.ApiParam;
import framework.AuthManager;
import framework.Desc;
import framework.ReturnNote;
import framework.Title;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 权限管理接口（仅 admin 组可调用，由框架内置规则保证）。
 * 权限模型：权限组直接勾选接口（Admin.GroupSetApis）；前端管理后台 /ui/。
 */
@Title("权限管理")
@Desc("管理用户与权限组；每个权限组勾选可用的接口列表。全部接口仅 admin 组可用，需先 Auth.Login 获取 token")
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
        rules.put("groupsetapis", List.of(
                new ApiParam("name").require(true).desc("权限组名（admin 组无需配置）"),
                new ApiParam("apis").type("array").desc("勾选的接口列表，逗号分隔（类.方法 精确 / 类.* 整类 / * 全部）；不传=清空该组全部接口权限")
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
                new ApiParam("newPassword").require(true).min(6).max(64).desc("新密码，至少 6 位（该用户全部登录会下线，登录锁定一并解除）")
        ));
        rules.put("sessionkick", List.of(
                new ApiParam("sessionToken").require(true).desc("要踢下线的会话 token，与认证Header分开")
        ));
        rules.put("tokenexpireset", List.of(
                new ApiParam("hours").type("int").require(true).min(1).max(8760).desc("token 有效期（小时，1~8760）")
        ));
        return rules;
    }

    // ---------------- 概览 ----------------

    @Title("权限概览")
    @Desc("用户/组统计与在线会话数")
    @ReturnNote("users 用户数; groups 权限组数; online 在线会话数; tokenExpireHours token有效期(小时)")
    public Object overview() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("users", AuthManager.userInfos().size());
        data.put("groups", AuthManager.groupList().size());
        data.put("online", AuthManager.sessionList().size());
        data.put("tokenExpireHours", AuthManager.tokenExpireHours());
        return data;
    }

    // ---------------- 权限组 ----------------

    @Title("权限组列表")
    @Desc("全部权限组及其勾选的接口授权（admin 为内置超级管理员组，默认全部权限）")
    @ReturnNote("name 组名; desc 组说明; apis 勾选的接口列表")
    public Object groupList() {
        return AuthManager.groupList();
    }

    @Title("新建权限组")
    @Desc("创建一个权限组，然后在 GroupSetApis 里勾选该组可用的接口")
    @ReturnNote("ok 创建成功")
    public Object groupAdd() {
        AuthManager.groupAdd(getString("name"), getString("desc"));
        return ok();
    }

    @Title("删除权限组")
    @Desc("删除权限组；组下仍有用户时拒绝")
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

    @Title("设置组接口权限")
    @Desc("整体设置权限组勾选的接口列表（类.方法 / 类.* / *）；接口清单从 /apis 获取；未被任何组勾选的接口默认公开")
    @ReturnNote("ok 设置成功")
    public Object groupSetApis() {
        AuthManager.groupSetApis(getString("name"), getArray("apis"));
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
        if (!AuthManager.sessionKick(getString("sessionToken"))) throw new ApiException("该 token 不存在或已失效");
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
