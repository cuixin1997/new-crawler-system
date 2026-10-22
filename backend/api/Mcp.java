package api;

import framework.Api;
import framework.ApiException;
import framework.ApiParam;
import framework.AuthManager;
import framework.Desc;
import framework.McpAccess;
import framework.Title;
import java.util.List;
import java.util.Map;

/** Credential management belongs to the authenticated website, never to MCP tools. */
@Title("MCP 接入")
@Desc("每个账号一枚MCP通讯Token，直接继承账号权限；明文仅生成时返回一次，重新生成或改密后旧Token失效")
public class Mcp extends Api {
    @Override public Map<String, List<ApiParam>> getRules() {
        return Map.of("create", List.of(new ApiParam("expectedCredentialId").max(32).desc("当前Token编号；首次生成留空，重新生成时用于防并发覆盖")),
                "revoke", List.of(new ApiParam("credentialId").require(true).min(32).max(32)));
    }
    @Title("本账号通讯Token状态") public Object info() {
        synchronized (AuthManager.class) { requireInteractive(); return McpAccess.info(getUsername()); }
    }
    @Title("生成或重新生成MCP通讯Token") @Desc("请使用POST；secret仅本次返回，旧MCP Token立即失效，不改变网页或执行器登录")
    public Object create() {
        synchronized (AuthManager.class) {
            requireInteractive();
            return McpAccess.create(getUsername(), getString("expectedCredentialId"));
        }
    }
    @Title("撤销本账号MCP凭据") public Object revoke() {
        synchronized (AuthManager.class) {
            requireInteractive(); McpAccess.revoke(getUsername(), getString("credentialId")); return Map.of("ok", true);
        }
    }
    private void requireInteractive() {
        if (McpAccess.delegated()) throw new ApiException(403, "MCP 凭据只能在网页登录会话中管理");
        AuthManager.Session current = AuthManager.session(getToken());
        if (session == null || current == null || !current.username.equals(session.username))
            throw new ApiException(401, "网页登录已失效，请重新登录");
    }
}
