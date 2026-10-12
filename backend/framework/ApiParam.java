package framework;

/**
 * 接口参数规则（对应 PhalApi 的 getRules 数组项），链式写法：
 * <pre>
 * new ApiParam("username").require(true).desc("用户名")
 * new ApiParam("times").type("int").def("1").min(1).max(10).desc("重复次数")
 * new ApiParam("sep").type("enum").def(",").range(",", "-", "|").desc("分隔符")
 * </pre>
 * 规则会同时用于：请求时自动校验 + /docs 文档自动展示
 */
public class ApiParam {

    /** 参数名 */
    public final String name;
    /** 类型：string / int / long / float / bool / enum / array */
    public String type = "string";
    /** 是否必填 */
    public boolean require = false;
    /** 默认值（字符串形式，框架按 type 自动转换） */
    public String def = null;
    /** 数值下限 / 字符串最小长度 */
    public int min = Integer.MIN_VALUE;
    /** 数值上限 / 字符串最大长度 */
    public int max = Integer.MAX_VALUE;
    /** enum 类型的可选值 */
    public String[] range = {};
    /** 参数说明（自动进接口文档） */
    public String desc = "";

    public ApiParam(String name) {
        this.name = name;
    }

    public ApiParam type(String type) {
        this.type = type;
        return this;
    }

    public ApiParam require(boolean require) {
        this.require = require;
        return this;
    }

    public ApiParam def(String def) {
        this.def = def;
        return this;
    }

    public ApiParam min(int min) {
        this.min = min;
        return this;
    }

    public ApiParam max(int max) {
        this.max = max;
        return this;
    }

    public ApiParam range(String... range) {
        this.range = range;
        return this;
    }

    public ApiParam desc(String desc) {
        this.desc = desc;
        return this;
    }
}
