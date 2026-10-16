package api;

import framework.Api;
import framework.ApiException;
import framework.ApiParam;
import framework.AuthManager;
import framework.Desc;
import framework.ReturnNote;
import framework.ScriptManager;
import framework.Title;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 脚本仓库接口：执行器脚本包（多文件 OOP 工程）的管理与下发。
 * List/Info/File 需登录；Save/Enable/Rollback/Del 仅 admin 组（业务层校验）；
 * Pull 需登录（执行器按业务码比对版本拉最新包）。
 */
@Title("脚本仓库")
@Desc("执行器脚本包管理与下发：一业务一包（bizCode 唯一）、草稿编辑后发布完整快照（保留最近 10 版可回滚）。"
        + "脚本包=多文件 Python 工程（新项目推荐 app.py，旧接口默认 main.py；入口暴露 TaskClass）；"
        + "capabilities 声明包运行需要的能力（accessibility=无障碍 / hook=OkHttp HOOK），执行器领到任务后按声明启用服务")
public class Script extends Api {

    @Override
    public Map<String, List<ApiParam>> getRules() {
        Map<String, List<ApiParam>> rules = new HashMap<>();
        rules.put("info", List.of(
                new ApiParam("id").type("int").require(true).desc("脚本包 id"),
                new ApiParam("version").type("int").def("0").desc("版本号，0=最新")
        ));
        rules.put("file", List.of(
                new ApiParam("id").type("int").require(true).desc("脚本包 id"),
                new ApiParam("version").type("int").def("0").desc("版本号，0=最新"),
                new ApiParam("path").require(true).max(255).desc("包内路径，如 main.py")
        ));
        rules.put("save", List.of(
                new ApiParam("id").type("int").def("0").desc("脚本包 id：0=新建，>0=编辑并追加新版本"),
                new ApiParam("name").max(64).desc("包标识：2-64 位字母/数字/下划线/横线，唯一（更新时不传保留原值）"),
                new ApiParam("bizCode").max(64).desc("业务编码（须已存在；一业务一包，更新时不传保留原值）"),
                new ApiParam("language").max(16).desc("脚本语言，默认 python"),
                new ApiParam("entry").max(128).desc("入口文件，默认 main.py"),
                new ApiParam("capabilities").max(64).desc("能力声明，逗号分隔：accessibility,hook（不传保留原值，传 none 清空）"),
                new ApiParam("descr").max(255).desc("包说明"),
                new ApiParam("remark").max(255).desc("本次发布备注"),
                new ApiParam("zipB64").max(6_000_000).desc("整包 zip 的 base64（与 filesJson 二选一，推荐）"),
                new ApiParam("filesJson").max(6_000_000).desc("文件数组 JSON 串 [{path,content}]（与 zipB64 二选一）；入口或能力变化即使不带文件也会发新版")
        ));
        rules.put("enable", List.of(
                new ApiParam("id").type("int").require(true).desc("脚本包 id"),
                new ApiParam("enabled").type("int").require(true).min(0).max(1).desc("1=启用 0=停用")
        ));
        rules.put("rollback", List.of(
                new ApiParam("id").type("int").require(true).desc("脚本包 id"),
                new ApiParam("version").type("int").require(true).desc("回滚到的历史版本号")
        ));
        rules.put("del", List.of(
                new ApiParam("id").type("int").require(true).desc("脚本包 id（连同全部版本与文件删除）")
        ));
        rules.put("pull", List.of(
                new ApiParam("bizCode").require(true).max(64).desc("业务编码"),
                new ApiParam("version").type("int").def("0").desc("本地当前版本号，0=没有"),
                new ApiParam("scriptId").type("long").def("-1")
                        .desc("本地脚本包 id；新执行器应传入，0=本地未知；不传兼容旧执行器")
        ));
        rules.put("draftinfo", List.of(new ApiParam("id").type("int").require(true).desc("草稿 id")));
        rules.put("draftsave", List.of(
                new ApiParam("id").type("int").def("0").desc("草稿 id，0=新草稿"),
                new ApiParam("scriptId").type("int").def("0").desc("已发布项目 id，0=新项目"),
                new ApiParam("baseVersion").type("int").def("0").desc("草稿基于的已发布版本"),
                new ApiParam("name").require(true).max(64).desc("包标识"),
                new ApiParam("bizCode").require(true).max(64).desc("业务编码"),
                new ApiParam("entry").max(128).desc("入口文件，推荐 app.py"),
                new ApiParam("capabilities").max(64).desc("能力声明，逗号分隔；none=无"),
                new ApiParam("descr").max(255).desc("说明"),
                new ApiParam("filesJson").max(6_000_000).desc("完整文件快照 [{path,content}]，与 zipB64 二选一"),
                new ApiParam("zipB64").max(6_000_000).desc("整包 ZIP 的 base64，与 filesJson 二选一")
        ));
        rules.put("draftpublish", List.of(
                new ApiParam("id").type("int").require(true).desc("草稿 id"),
                new ApiParam("remark").max(255).desc("发布备注")));
        rules.put("draftdel", List.of(new ApiParam("id").type("int").require(true).desc("草稿 id")));
        return rules;
    }

    @Title("脚本包列表")
    @Desc("全部脚本包与最新版本信息（文件数/大小/指纹/发布人）")
    @ReturnNote("数组：id/name/bizCode/language/entry/capabilities/latestVersion/enabled/descr/fileCount/size/sha256/remark/publishedBy/publishedAt/createdAt/updatedAt")
    public Object list() {
        return ScriptManager.scriptList();
    }

    @Title("脚本包详情")
    @Desc("包 meta + 指定版本（0=最新）的文件清单（路径/大小/指纹，不含内容）+ 历史版本号列表")
    @ReturnNote("包 meta; version 版本号; fileCount/size/sha256/remark/createdBy/publishedAt 版本信息; files 文件清单; versions 可回滚版本号")
    public Object info() {
        return ScriptManager.scriptInfo(getLong("id"), getLong("version"));
    }

    @Title("读脚本文件")
    @Desc("读取指定版本（0=最新）内单个文件的内容（在线查看/编辑用）")
    @ReturnNote("path/content/sha256/size/version")
    public Object file() {
        return ScriptManager.scriptFile(getLong("id"), getLong("version"), getString("path"));
    }

    @Title("保存脚本包")
    @Desc("兼容旧调用：新建或追加新版本（id=0 新建）。zipB64（整包 zip 的 base64）与 filesJson（[{path,content}]）二选一；"
            + "更新时仅名称和说明变化不发版；入口或能力变化会复制当前文件发版。管理页推荐使用 DraftSave/DraftPublish。")
    @ReturnNote("id 脚本包 id")
    public Object save() {
        requireAdmin();
        long id = ScriptManager.scriptSave(getUsername(), getLong("id"), getString("name"), getString("bizCode"),
                getString("language"), getString("entry"), getString("capabilities"), getString("descr"),
                getString("remark"), getString("zipB64"), getString("filesJson"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        return data;
    }

    @Title("启用/停用脚本包")
    @Desc("停用后 Script.Pull 拒绝下发（执行器把该业务任务判失败），已领取的设备不受影响")
    @ReturnNote("ok 已保存")
    public Object enable() {
        requireAdmin();
        ScriptManager.scriptEnable(getLong("id"), getInt("enabled") == 1);
        return ok();
    }

    @Title("版本回滚")
    @Desc("把当前版本指回历史版本（下次 Pull 起下发旧版）")
    @ReturnNote("ok 已回滚")
    public Object rollback() {
        requireAdmin();
        ScriptManager.scriptRollback(getLong("id"), getLong("version"));
        return ok();
    }

    @Title("删除脚本包")
    @Desc("删除脚本包及其全部版本与文件")
    @ReturnNote("ok 已删除")
    public Object del() {
        requireAdmin();
        ScriptManager.scriptDelete(getLong("id"));
        return ok();
    }

    @Title("拉取脚本包")
    @Desc("执行器按业务码、脚本包 id 与版本号比对；id 或版本变化时全量下发（含 capabilities 能力声明）")
    @ReturnNote("updated 是否有新版; script 新包(id/name/bizCode/language/entry/capabilities/version/sha256/files[{path,content}]); "
            + "无新版时 version 当前最新版本号")
    public Object pull() {
        return ScriptManager.scriptPull(getString("bizCode"), getLong("version"), getLong("scriptId"));
    }

    @Title("草稿列表")
    @Desc("查看所有未发布脚本项目草稿")
    @ReturnNote("数组：id/scriptId/baseVersion/name/bizCode/entry/capabilities/updatedAt")
    public Object draftList() {
        requireAdmin();
        return ScriptManager.draftList();
    }

    @Title("草稿详情")
    @Desc("读取草稿的完整文件快照")
    @ReturnNote("草稿元信息和 files 数组")
    public Object draftInfo() {
        requireAdmin();
        return ScriptManager.draftInfo(getLong("id"));
    }

    @Title("保存草稿")
    @Desc("完整替换草稿文件和元信息，不影响设备正在使用的版本")
    @ReturnNote("id 草稿 id")
    public Object draftSave() {
        requireAdmin();
        return Map.of("id", ScriptManager.draftSave(getUsername(), getLong("id"), getLong("scriptId"),
                getLong("baseVersion"), getString("name"), getString("bizCode"), getString("entry"),
                getString("capabilities"), getString("descr"), getString("filesJson"), getString("zipB64")));
    }

    @Title("发布草稿")
    @Desc("将草稿的完整文件快照发布成新版本，成功后移除草稿")
    @ReturnNote("id 已发布脚本包 id")
    public Object draftPublish() {
        requireAdmin();
        return Map.of("id", ScriptManager.draftPublish(getUsername(), getLong("id"), getString("remark")));
    }

    @Title("删除草稿")
    @Desc("只删除未发布草稿")
    @ReturnNote("ok")
    public Object draftDel() {
        requireAdmin();
        ScriptManager.draftDelete(getLong("id"));
        return ok();
    }

    private void requireAdmin() {
        AuthManager.User u = AuthManager.findUser(getUsername());
        if (u == null || !AuthManager.ADMIN_GROUP.equals(u.group)) {
            throw new ApiException(403, "脚本仓库管理操作仅 admin 组可用");
        }
    }

    private static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }
}
