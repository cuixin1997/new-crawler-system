package framework;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 接口基类：业务接口类继承它，里面的 public 方法就是一个接口。
 * 需要请求参数时重写 {@link #getRules()} 声明规则（自动校验 + 自动进文档），
 * 方法体内用 getString()/getInt() 等取参，返回值（Map/List/对象）会作为 data 返回。
 */
public abstract class Api {

    /** 本次请求解析并校验后的参数（由框架注入，只读） */
    protected final Map<String, Object> params = new HashMap<>();
    /** 本次请求的登录 token（由框架注入：Header token / Authorization Bearer / 参数 token） */
    protected String token;
    /** 当前登录会话（token 无效时为 null；用户组以 AuthManager 实时数据为准） */
    protected AuthManager.Session session;

    /**
     * 参数规则：key 为方法名（全小写），value 为该方法的参数列表。
     * 无参数的接口类不用重写。
     */
    public Map<String, List<ApiParam>> getRules() {
        return Collections.emptyMap();
    }

    // ---------------- 登录状态辅助 ----------------

    /** 本次请求携带的 token（可能为 null） */
    public String getToken() {
        return token;
    }

    /** 当前登录用户名（未登录为 null）——接口需登录时由框架拦截保证非空 */
    public String getUsername() {
        return session == null ? null : session.username;
    }

    // ---------------- 取参辅助 ----------------

    /** 取字符串参数，未传返回 null */
    public String getString(String name) {
        Object v = params.get(name);
        return v == null ? null : String.valueOf(v);
    }

    /** 取整数参数，未传返回 0 */
    public int getInt(String name) {
        Object v = params.get(name);
        return v instanceof Number n ? n.intValue() : 0;
    }

    /** 取长整数参数，未传返回 0 */
    public long getLong(String name) {
        Object v = params.get(name);
        return v instanceof Number n ? n.longValue() : 0L;
    }

    /** 取小数参数，未传返回 0 */
    public double getFloat(String name) {
        Object v = params.get(name);
        return v instanceof Number n ? n.doubleValue() : 0.0;
    }

    /** 取布尔参数，未传返回 false */
    public boolean getBool(String name) {
        Object v = params.get(name);
        return v instanceof Boolean b && b;
    }

    /** 取数组参数（逗号分隔的多个值），未传返回空列表 */
    @SuppressWarnings("unchecked")
    public List<String> getArray(String name) {
        Object v = params.get(name);
        return v instanceof List<?> l ? (List<String>) l : Collections.emptyList();
    }
}
