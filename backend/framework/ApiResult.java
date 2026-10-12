package framework;

/**
 * 统一返回结构 {"ret":200, "data":..., "msg":""}，与 PhalApi（π框架）完全一致。
 * <ul>
 *   <li>ret = 200 成功；400 参数或业务错误；404 接口不存在；500 服务器错误</li>
 *   <li>data = 接口返回的数据（成功时有值）</li>
 *   <li>msg = 出错时的提示信息</li>
 * </ul>
 */
public class ApiResult {

    public int ret;
    public Object data;
    public String msg;

    private ApiResult(int ret, Object data, String msg) {
        this.ret = ret;
        this.data = data;
        this.msg = msg;
    }

    /** 成功返回 */
    public static ApiResult ok(Object data) {
        return new ApiResult(200, data, "");
    }

    /** 失败返回（ret=400） */
    public static ApiResult fail(String msg) {
        return new ApiResult(400, null, msg);
    }

    /** 失败返回（自定义 ret） */
    public static ApiResult fail(int ret, String msg) {
        return new ApiResult(ret, null, msg);
    }

    public String toJson() {
        return Json.write(this);
    }
}
