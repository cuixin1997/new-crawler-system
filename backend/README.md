# backend · π 风格接口服务

一个模仿 [PhalApi（π框架）](https://github.com/phalapi/phalapi) 开发体验的 **Java 极简接口后端**：
零依赖（只用 JDK 自带 HttpServer，不需要 Maven/第三方库）、`?s=类名.方法名` 路由、
`getRules()` 声明参数自动校验、**在线接口文档自动生成 + 在线调试**。

## 环境要求

- JDK 17 或更高（本机已安装 Temurin 17 即可，无需 Maven）

## 启动

双击 `run.bat`（或在本目录命令行执行它），看到下面的输出即成功：

```
=======================================================
  π 风格接口服务已启动（零依赖，只需 JDK）
  接口文档 : http://localhost:8080/docs
  接口首页 : http://localhost:8080/?s=Site.Index
  已发现接口类 : Demo, Site
=======================================================
```

- 接口文档（自动生成，可在线调试）：<http://localhost:8080/docs>
- 文档页每个接口都有**调用代码一键复制**：fetch / axios / curl / Python / Markdown 文档五种格式，复制给前端或同事直接用
- 换端口：改 `App.java` 里的 `PORT`，或命令行 `java -cp out App 9090`

## 目录结构

```
backend/
├── run.bat            一键编译 + 启动
├── stop.bat           停止服务（结束占用端口的进程）
├── App.java           启动入口（端口配置）
├── framework/         框架核心（一般不用动）
│   ├── ApiServer.java   HTTP 服务 + ?s=路由 + 参数校验 + 接口自动发现
│   ├── Api.java         接口基类（getString/getInt 等取参方法）
│   ├── ApiParam.java    参数规则（链式声明）
│   ├── ApiResult.java   统一返回 {ret, data, msg}
│   ├── ApiException.java 业务异常（throw 即报错）
│   ├── Json.java        极简 JSON 序列化
│   ├── DocsPage.java    /docs 文档页
│   └── Title/Desc/ReturnNote.java  接口元信息注解
└── api/               业务接口目录（以后在这里写）
    ├── Site.java        示例：欢迎接口、服务器时间
    └── Demo.java        模板：回声接口（含完整参数校验示例）
```

## 新增一个接口（三步）

以「获取用户信息」为例：

**第 1 步**：在 `api/` 目录新建 `User.java`（或加到现有类里）：

```java
package api;

import framework.*;
import java.util.*;

public class User extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("getInfo", List.of(
            new ApiParam("id").type("int").require(true).min(1).desc("用户ID"),
            new ApiParam("fields").type("array").desc("要返回的字段，逗号分隔")
        ));
        return rules;
    }

    @Title("获取用户信息")
    @Desc("按用户ID查询用户信息")
    @ReturnNote("id 用户ID; name 用户名")
    public Object getInfo() {
        int id = getInt("id");          // 已按规则校验：必填、>=1、必须是整数
        // ... 这里写业务逻辑（查库/调接口等）...
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("name", "张三");
        return data;                    // 返回值就是响应里的 data
    }
}
```

**第 2 步**：重启 `run.bat`。

**第 3 步**：打开 <http://localhost:8080/docs>，新接口 `User.getInfo` 自动出现，直接在线调试。

## 参数规则一览（ApiParam 链式方法）

| 方法 | 作用 | 示例 |
|---|---|---|
| `type(t)` | 类型：string/int/long/float/bool/enum/array | `.type("int")` |
| `require(b)` | 是否必填，默认 false | `.require(true)` |
| `def(v)` | 默认值（未传时使用） | `.def("1")` |
| `min(v)` / `max(v)` | 数值范围；string 时为长度范围 | `.min(1).max(100)` |
| `range(...)` | enum 类型的可选值 | `.range(",", "-")` |
| `desc(v)` | 参数说明（自动进文档） | `.desc("用户ID")` |

框架自动校验，出错返回如 `{"ret":400,"msg":"参数 id 必填"}`，无需手写校验代码。
业务中要主动报错：`throw new ApiException("余额不足");`

## 怎么调用接口

统一格式：`http://localhost:8080/?s=类名.方法名&参数=值`（也支持路径式 `/api/类名/方法名`）。

```
# GET 请求（浏览器直接打开也行）
http://localhost:8080/?s=Site.Index&username=张三
http://localhost:8080/?s=Demo.Echo&msg=你好&times=3&sep=-

# curl 示例
curl "http://localhost:8080/?s=Demo.Echo&msg=hi&times=3"
curl -X POST -d "msg=hi&times=2" "http://localhost:8080/?s=Demo.Echo"   # POST 表单

# 路径式写法（等价）
http://localhost:8080/api/Site/Time
```

统一返回格式（与 PhalApi 一致）：

```json
{ "ret": 200, "data": { "title": "Hello π" }, "msg": "" }
```

| ret | 含义 |
|---|---|
| 200 | 成功，数据在 data |
| 400 | 参数错误或业务错误（看 msg） |
| 404 | 接口类/方法不存在 |
| 500 | 服务器内部错误 |

## 常见问题

- **端口被占用**（启动时提示"端口 8080 已被占用"）：双击 `stop.bat` 结束旧进程后重新运行 `run.bat`；或关闭旧的命令行窗口；或换端口启动
- **改了代码不生效**：重启 `run.bat`（每次启动都会重新编译）
- **新增接口类不显示**：类必须继承 `framework.Api`、是 public 的、有无参构造，且放在 `api/` 目录
- **接口返回 NaN/Infinity**：JSON 标准不支持这两个值，框架会自动序列化为 `null`
- **控制台中文乱码**：不影响接口返回（接口永远是 UTF-8 JSON），只是显示问题

## 与 PhalApi（π框架）的对应关系

| PhalApi (PHP) | 本项目 (Java) |
|---|---|
| `?service=Class.Method` / `?s=` | `?s=类名.方法名`（一致） |
| `src/app/Api/` 目录 | `api/` 目录 |
| `getRules()` 数组规则 | `getRules()` + `ApiParam` 链式规则 |
| 注释 `@param/@return/@desc` | 注解 `@Title/@Desc/@ReturnNote` |
| `docs.php` 在线文档 | `/docs` 在线文档 |
| `{ret, data, msg}` | `{ret, data, msg}`（一致） |

后续要接数据库、登录鉴权、定时任务时再按需扩展，保持「接口，从简单开始」。
