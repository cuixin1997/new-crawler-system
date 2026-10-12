package api;

import framework.Api;
import framework.ApiException;
import framework.ApiParam;
import framework.Desc;
import framework.ReturnNote;
import framework.Title;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * 业务接口模板（复制本类、改类名，即可得到一组新接口）。
 *
 * 新增接口三步走：
 *   1. 写一个 public 方法，返回 Map/List 即接口数据（会放进 data 返回）
 *   2. 需要参数就在 getRules() 里按方法名声明规则（自动校验 + 自动进文档）
 *   3. 重启服务，打开 /docs 新接口自动出现
 *
 * 报错直接：throw new ApiException("提示信息"); 会转成 {"ret":400,"msg":"提示信息"}
 */
@Title("示例模板")
@Desc("照抄本类即可添加自己的接口")
public class Demo extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("echo", List.of(
                new ApiParam("msg").require(true).desc("要重复的内容"),
                new ApiParam("times").type("int").def("2").min(1).max(10).desc("重复次数(1-10)"),
                new ApiParam("sep").type("enum").def(",").range(",", "-", "|").desc("连接分隔符")
        ));
        return rules;
    }

    @Title("回声接口")
    @Desc("把 msg 重复 times 次、用 sep 连接后返回——完整演示必填/数值/枚举三种参数校验")
    @ReturnNote("msg 回声结果; times 实际重复次数")
    public Object echo() {
        int times = getInt("times");
        if (times <= 0) {
            throw new ApiException("times 必须大于 0"); // 业务报错示例（正常走不到这里，规则已限定 min=1）
        }
        StringJoiner sj = new StringJoiner(getString("sep"));
        for (int i = 0; i < times; i++) {
            sj.add(getString("msg"));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("msg", sj.toString());
        data.put("times", times);
        return data;
    }

    // ↓↓↓↓↓↓↓↓↓↓↓↓↓ 在下面照抄上面的样子，添加你自己的接口 ↓↓↓↓↓↓↓↓↓↓↓↓↓

    // @Title("我的新接口")
    // @Desc("接口功能说明，会显示在文档里")
    // @ReturnNote("foo 字段说明; bar 字段说明")
    // public Object myMethod() {
    //     String foo = getString("foo");   // 取字符串参数（未传为 null）
    //     int page  = getInt("page");      // 取整数参数（未传为 0）
    //     // ... 业务逻辑 ...
    //     Map<String, Object> data = new LinkedHashMap<>();
    //     data.put("foo", foo);
    //     data.put("page", page);
    //     return data;                     // 返回值即 data 字段
    // }
}
