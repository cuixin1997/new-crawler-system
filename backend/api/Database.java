package api;

import framework.Api;
import framework.ApiParam;
import framework.Db;
import framework.Desc;
import framework.MySql;
import framework.ReturnNote;
import framework.Title;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据库管理接口（访问级别由框架内置：全部仅 admin 组可用，见 AuthManager）。
 * 连接配置：backend/data/db.json（模板 data/db.example.json，改完可调用 Reload 免重启生效）。
 */
@Title("数据库管理")
@Desc("MySQL 连接检测、表清单与 SQL 控制台；连接配置见 backend/data/db.json，全部接口仅 admin 组可用")
public class Database extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("query", List.of(
                new ApiParam("sql").require(true).max(8000).desc("单条 SQL，外部值一律用 ? 占位并配 params 绑定（防注入）"),
                new ApiParam("params").type("array").desc("? 占位参数，按顺序逗号分隔（如 10,abc,3.5；暂不支持含逗号的值）"),
                new ApiParam("limit").type("int").def("200").min(1).max(1000).desc("SELECT 结果最多返回行数，超出截断并标记 truncated")
        ));
        return rules;
    }

    @Title("连接检测")
    @Desc("检查数据库连通性，返回服务器版本、耗时与连接信息")
    @ReturnNote("ok; serverVersion MySQL 版本; latencyMs 耗时(毫秒); host; port; user; database")
    public Object ping() {
        return Db.ping();
    }

    @Title("表清单")
    @Desc("列出当前库全部表：近似行数、数据体积(KB)、表注释")
    @ReturnNote("name 表名; rowsApprox 近似行数(InnoDB 为估算); sizeKb 数据+索引体积KB; comment 表注释")
    public Object tables() {
        Object db = Db.info().get("database");
        return Db.query("SELECT TABLE_NAME AS name, TABLE_ROWS AS rowsApprox,"
                + " ROUND((DATA_LENGTH + INDEX_LENGTH) / 1024) AS sizeKb, TABLE_COMMENT AS comment"
                + " FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME", db);
    }

    @Title("SQL 控制台")
    @Desc("执行单条 SQL：SELECT/SHOW/DESC 返回结果集，INSERT/UPDATE/DELETE/DDL 返回 affectedRows 与 insertId")
    @ReturnNote("查询: columns 列名 / rows 行 / rowCount 总行数 / truncated 是否截断; 写操作: affectedRows 影响行数 / insertId 自增ID")
    public Object query() {
        String sql = getString("sql").trim();
        List<String> ps = getArray("params");
        int limit = getInt("limit");
        MySql.Result r = Db.run(sql, ps.isEmpty() ? new Object[0] : ps.toArray());
        Map<String, Object> data = new LinkedHashMap<>();
        if (r.isQuery()) {
            List<Map<String, Object>> all = r.maps();
            data.put("columns", r.columns());
            data.put("rowCount", all.size());
            data.put("truncated", all.size() > limit);
            data.put("rows", all.size() > limit ? all.subList(0, limit) : all);
        } else {
            data.put("affectedRows", r.affectedRows);
            data.put("insertId", r.insertId);
        }
        return data;
    }

    @Title("重载连接配置")
    @Desc("修改 data/db.json 后调用本接口立即生效（无需重启服务），并返回新配置的连接检测结果")
    @ReturnNote("同 Database.Ping")
    public Object reload() {
        Db.reload();
        return Db.ping();
    }
}
