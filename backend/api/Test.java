package api;

import framework.Api;
import framework.Title;

import java.util.LinkedHashMap;
import java.util.Map;

/** 临时测试类：验证 NaN/Infinity 序列化为 null，验证后删除 */
public class Test extends Api {

    @Title("NaN测试")
    public Object nan() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("nan", 0.0 / 0.0);        // NaN
        data.put("inf", 1.0 / 0.0);        // Infinity
        data.put("normal", 3.14);
        return data;
    }
}
