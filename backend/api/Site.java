package api;

import framework.Api;
import framework.ApiParam;
import framework.Desc;
import framework.ReturnNote;
import framework.Title;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 站点默认接口（示例）：演示最简单的无参与带参接口写法 */
public class Site extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("index", List.of(
                new ApiParam("username").desc("用户名，定制欢迎语")
        ));
        return rules;
    }

    @Title("默认接口")
    @Desc("接口服务欢迎页，可带 username 参数定制欢迎语")
    @ReturnNote("title 欢迎语; version 框架版本; time 服务器当前时间戳(秒)")
    public Object index() {
        String username = getString("username");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("title", "Hello " + (username == null || username.isEmpty() ? "π" : username));
        data.put("version", "1.0");
        data.put("time", System.currentTimeMillis() / 1000);
        return data;
    }

    @Title("获取服务器时间")
    @Desc("返回服务器当前时间戳与格式化时间")
    @ReturnNote("time 时间戳(秒); date 格式化时间 yyyy-MM-dd HH:mm:ss")
    public Object time() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("time", System.currentTimeMillis() / 1000);
        data.put("date", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
        return data;
    }
}
