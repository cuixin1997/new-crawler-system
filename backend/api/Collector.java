package api;

import framework.*;
import java.util.*;

@Title("采集调度配置")
@Desc("RabbitMQ、目标APP限流和钉钉通知；所有方法在业务层强制仅admin，连接凭据不返回客户端")
public class Collector extends Api {
    @Override public Map<String,List<ApiParam>> getRules(){return Map.of(
        "save",List.of(new ApiParam("config").require(true).max(65536).desc("JSON对象：rabbit/ding/limits；空密码保留原值，clearPassword/clearSecret/clearWebhook显式清除")),
        "previewqueue",List.of(new ApiParam("sourceUrl").require(true).max(4096).desc("本条拦截HTTP(S)地址，仅域名和路径参与命名"),new ApiParam("queuePrefix").max(64).desc("可选队列前缀，不读取或修改已保存配置"),new ApiParam("targetApp").max(255).desc("可选目标APP包名，同时预览交换机；实际上传只读任务业务配置"))
    );}
    @Title("读取采集配置") @ReturnNote("rabbit、ding、limits；仅返回凭据存在标识")
    public Object get(){admin();return CollectorSettings.publicConfig();}
    @Title("待入库队列统计") @Desc("只读查询已保存虚拟主机的RabbitMQ队列数量，不取走消息、不创建或清空队列；数量不等于正文内业务记录数")
    @ReturnNote("items、totals、checkedAt；messages为总数，ready为待消费，unacknowledged为已投递未确认；checkedAt为Unix秒")
    public Object queues(){admin();return RabbitManagement.queues(CollectorSettings.object(CollectorSettings.snapshot().get("rabbit")));}
    @Title("保存采集配置") @ReturnNote("保存后新任务读取APP策略，既有计数不清零")
    public Object save(){admin();CollectorSettings.save(getString("config"));return Map.of("ok",true);}
    @Title("测试RabbitMQ连接") @Desc("认证、打开虚拟主机及发布确认通道，不发送测试数据；无法替代实际routingKey绑定验证")
    public Object testRabbit(){admin();CollectorDelivery.checkRabbit();return Map.of("ok",true,"published",false);}
    @Title("发送钉钉测试通知") @Desc("向已保存的机器人发送一条固定测试文本")
    public Object testDing(){admin();CollectorDelivery.testDing();return Map.of("ok",true);}
    @Title("预览拦截队列名称") @Desc("只计算名字，不连接RabbitMQ、不创建队列、不保存原始URL")
    public Object previewQueue(){admin();String app=getString("targetApp");return Map.of("queueName",QueueNames.name(getString("sourceUrl"),getString("queuePrefix")),"sourceEndpoint",QueueNames.endpoint(getString("sourceUrl")),"exchangeName",app==null||app.isEmpty()?"":QueueNames.exchange(app));}
    private void admin(){AuthManager.User u=AuthManager.findUser(getUsername());if(u==null)throw new ApiException(401,"登录已失效，请重新登录");if(!AuthManager.ADMIN_GROUP.equals(u.group))throw new ApiException(403,"采集配置仅admin组可用");}
}
