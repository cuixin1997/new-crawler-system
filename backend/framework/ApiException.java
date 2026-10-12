package framework;

/**
 * 业务异常：接口方法内随时抛出，框架会转成 {"ret":400, "msg":"..."} 返回给客户端。
 * <pre>throw new ApiException("余额不足");</pre>
 */
public class ApiException extends RuntimeException {

    public final int ret;

    public ApiException(String msg) {
        super(msg);
        this.ret = 400;
    }

    public ApiException(int ret, String msg) {
        super(msg);
        this.ret = ret;
    }
}
