package api;

import framework.*;
import java.util.*;

/** Account-authorized live device debugging; never routes arbitrary code or shell commands. */
@Title("在线设备调试")
@Desc("管理员读取页面、调试UI和APP；执行器仅连接/上报自己的设备。操作返回异步回执，需查询实际结果")
public class DeviceDebug extends Api {
    @Override public Map<String,List<ApiParam>> getRules() {
        Map<String,List<ApiParam>> rules=new LinkedHashMap<>();
        rules.put("capabilities",List.of(id()));
        rules.put("connectinfo",List.of(new ApiParam("device").require(true).min(1).max(64)));
        rules.put("command",List.of(id(),new ApiParam("operation").require(true).max(40),new ApiParam("arguments").def("{}").max(65536),new ApiParam("leaseId").def("").max(64),key()));
        rules.put("acquire",List.of(id(),new ApiParam("ttlSeconds").type("int").def("120").min(15).max(300),key()));
        rules.put("release",List.of(id(),new ApiParam("leaseId").require(true).min(32).max(32),key()));
        rules.put("operation",List.of(new ApiParam("operationId").require(true).min(32).max(32)));
        rules.put("artifact",List.of(new ApiParam("operationId").require(true).min(32).max(32),new ApiParam("artifactId").require(true).min(1).max(64)));
        rules.put("upload",List.of(new ApiParam("device").require(true).max(64),new ApiParam("requestId").require(true).min(32).max(32),new ApiParam("connectionEpoch").require(true).min(32).max(32),new ApiParam("nonce").require(true).min(32).max(32),new ApiParam("uploadToken").require(true).min(32).max(32),new ApiParam("result").require(true).max(DeviceControlBroker.MAX_RESULT_BYTES)));
        return rules;
    }
    private static ApiParam id(){return new ApiParam("deviceId").type("long").require(true).min(1);}
    private static ApiParam key(){return new ApiParam("idempotencyKey").require(true).min(8).max(128);}
    @Title("执行器控制通道连接信息") @Desc("已登录执行器读取自己已登记启用设备的控制端口，不注册设备")
    public Object connectInfo(){return DeviceControlBroker.connectInfo(getUsername(),getToken(),getString("device"));}
    @Title("在线设备能力与状态") public Object capabilities(){return DeviceControlBroker.capabilities(getUsername(),getToken(),getLong("deviceId"));}
    @Title("提交设备命令") @Desc("仅管理员；变更UI/APP需要有效调试租约，同一幂等键不重复执行")
    public Object command(){String operation=getString("operation");if("debug_acquire".equals(operation)||"debug_release".equals(operation))throw new ApiException(400,"请通过Acquire/Release申请和释放调试占用");return DeviceControlBroker.command(getUsername(),getToken(),getLong("deviceId"),operation,getString("arguments"),getString("leaseId"),getString("idempotencyKey"));}
    @Title("申请设备调试占用") @Desc("云端及设备原子检查没有运行任务；Task.Pause不会停止当前轮次")
    public Object acquire(){return DeviceControlBroker.command(getUsername(),getToken(),getLong("deviceId"),"debug_acquire",Json.write(Map.of("ttlSeconds",getInt("ttlSeconds"))),"",getString("idempotencyKey"));}
    @Title("释放设备调试占用") public Object release(){return DeviceControlBroker.command(getUsername(),getToken(),getLong("deviceId"),"debug_release","{}",getString("leaseId"),getString("idempotencyKey"));}
    @Title("查询设备操作结果") public Object operation(){return DeviceControlBroker.operation(getUsername(),getToken(),getString("operationId"));}
    @Title("读取设备截图") @Desc("仅发起账号读取短时图片缓存，返回有界Base64；不提供公开URL")
    public Object artifact(){return DeviceControlBroker.artifact(getUsername(),getToken(),getString("operationId"),getString("artifactId"));}
    @Title("执行器上传设备命令结果") @Desc("仅当前设备连接的执行器会话，校验请求身份、nonce、截止时间和一次性凭据")
    public Object upload(){return DeviceControlBroker.upload(getUsername(),getToken(),getString("device"),getString("requestId"),getString("connectionEpoch"),getString("nonce"),getString("uploadToken"),getString("result"));}
}
