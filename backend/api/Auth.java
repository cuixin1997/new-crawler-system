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
 * 登录与账号接口。框架对全部接口做登录/权限拦截（规则见 /admin 管理页），
 * 本类的访问级别由框架内置：Login/Logout/CheckCredentials 公开，Me/ChangePassword 需登录。
 */
@Title("登录鉴权")
@Desc("登录获取 token 后，请求任意接口时携带 token（Header token / Authorization Bearer / 参数 token）即处于登录状态")
public class Auth extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("login", List.of(
                new ApiParam("username").require(true).min(2).max(32).desc("用户名"),
                new ApiParam("password").require(true).min(1).max(64).desc("密码")
        ));
        rules.put("checkcredentials", rules.get("login"));
        rules.put("changepassword", List.of(
                new ApiParam("oldPassword").require(true).max(64).desc("旧密码"),
                new ApiParam("newPassword").require(true).min(6).max(64).desc("新密码，至少 6 位")
        ));
        return rules;
    }

    @Title("登录")
    @Desc("校验用户名密码，返回 token；同一账号重复登录会使旧 token 失效（单点在线）")
    @ReturnNote("token 登录凭证(随请求携带); username 用户名; group 所属权限组; loginAt 登录时间戳(秒); expireAt 过期时间戳(秒)")
    public Object login() {
        AuthManager.Session s = AuthManager.login(getString("username"), getString("password"));
        AuthManager.User u = AuthManager.findUser(s.username);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", s.token);
        data.put("username", s.username);
        data.put("group", u == null ? "" : u.group);
        data.put("loginAt", s.loginAt);
        data.put("expireAt", s.expireAt);
        return data;
    }

    @Title("验证连接账号")
    @Desc("校验账号密码并沿用登录失败锁定；不创建或撤销登录会话，密码必须通过POST请求体提交")
    @ReturnNote("ok 验证成功; username 用户名")
    public Object checkCredentials() {
        String username = AuthManager.checkCredentials(getString("username"), getString("password"));
        return Map.of("ok", true, "username", username);
    }

    @Title("登出")
    @Desc("注销当前 token（从 Header 或参数 token 中自动识别），登出后该 token 立即失效")
    @ReturnNote("ok 是否成功登出")
    public Object logout() {
        boolean ok = AuthManager.logout(getToken());
        if (!ok) throw new ApiException("当前 token 无效或已登出");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", true);
        return data;
    }

    @Title("当前登录信息")
    @Desc("返回当前 token 对应的登录用户与所属权限组（需登录）")
    @ReturnNote("username 用户名; group 所属权限组; loginAt 登录时间戳(秒); expireAt 过期时间戳(秒)")
    public Object me() {
        AuthManager.Session s = session;
        if (s == null) throw new ApiException(401, "未登录");
        AuthManager.User u = AuthManager.findUser(s.username);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("username", s.username);
        data.put("group", u == null ? "" : u.group);
        data.put("loginAt", s.loginAt);
        data.put("expireAt", s.expireAt);
        return data;
    }

    @Title("修改密码")
    @Desc("验证旧密码后设置新密码（需登录），新密码至少 6 位")
    @ReturnNote("ok 修改成功")
    public Object changePassword() {
        if (session == null) throw new ApiException(401, "未登录");
        AuthManager.userChangePassword(session.username, getString("oldPassword"), getString("newPassword"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", true);
        return data;
    }
}
