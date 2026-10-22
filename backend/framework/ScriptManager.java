package framework;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 脚本仓库：执行器脚本包（多文件 OOP 工程）的云端存储、版本管理与下发。
 *
 * 一个业务绑定一个脚本包（biz_code 唯一）；草稿不下发，发布生成一个新版本（整包快照，历史版本保留
 * 最近 {@link #KEEP_VERSIONS} 个用于回滚）；执行器 Script.Pull 按业务码比对版本号拉最新包。
 *
 * 脚本包 = 多文件 Python 工程：新项目推荐 app.py，旧 API 默认 main.py；入口暴露 TaskClass，包内可自由多模块
 * （绝对导入）。capabilities 声明包运行需要的能力服务（accessibility=无障碍 / hook=OkHttp
 * HOOK 数据通道），随 Script.Pull 下发，执行器领到任务后按声明启用对应服务再执行。
 *
 * 上传两条路：zip_b64（本地打包 zip 的 base64）或 files_json（[{path,content}]，整包快照）。
 * 服务端统一做路径/类型/大小白名单校验。
 */
public final class ScriptManager {

    /** 脚本语言白名单（协议按语言无关设计，后续可加 nodejs） */
    public static final List<String> LANGUAGES = List.of("python");
    /** 能力声明白名单（与执行器 APP 的能力服务一一对应，逗号分隔存储） */
    public static final List<String> CAPABILITIES = List.of("accessibility", "hook");
    /** 单文件上限（字节） */
    public static final int FILE_MAX = 512 * 1024;
    /** 单包文件数上限 */
    public static final int FILES_MAX = 100;
    /** 单包总大小上限（字节） */
    public static final long PKG_MAX = 4L * 1024 * 1024;
    /** 每包保留的历史版本数（更早的版本连同文件一并清理） */
    private static final int KEEP_VERSIONS = 10;
    /** 包内路径白名单字符（含分隔符 /；盘符与反斜杠被 : 与 \\ 规则拦下） */
    private static final Pattern PATH_PAT = Pattern.compile("[A-Za-z0-9_\\-./]{1,255}");
    /** 包标识（英文，文件系统友好） */
    private static final Pattern NAME_PAT = Pattern.compile("[A-Za-z0-9_\\-]{2,64}");
    /** 允许的文本扩展名（无扩展名的文件也允许，如 LICENSE） */
    private static final Set<String> EXT_OK = Set.of(
            "py", "pyw", "json", "txt", "md", "cfg", "ini", "yaml", "yml", "csv", "xml", "html", "conf");

    private ScriptManager() {
    }

    /** App 启动时调用：建表（幂等，风格同 TaskManager.ensureTables） */
    public static synchronized void start() {
        ensureTables();
    }

    private static void ensureTables() {
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_script (id BIGINT PRIMARY KEY AUTO_INCREMENT,"
                + " name VARCHAR(64) NOT NULL UNIQUE, biz_code VARCHAR(64) NOT NULL UNIQUE,"
                + " language VARCHAR(16) NOT NULL DEFAULT 'python', entry VARCHAR(128) NOT NULL DEFAULT 'main.py',"
                + " capabilities VARCHAR(64) NOT NULL DEFAULT '', latest_version INT NOT NULL DEFAULT 0,"
                + " enabled TINYINT NOT NULL DEFAULT 1, descr VARCHAR(255) NOT NULL DEFAULT '',"
                + " created_at BIGINT NOT NULL DEFAULT 0, updated_at BIGINT NOT NULL DEFAULT 0)"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='执行器脚本包（一业务一包）'");
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_script_version (id BIGINT PRIMARY KEY AUTO_INCREMENT,"
                + " script_id BIGINT NOT NULL, version INT NOT NULL,"
                + " file_count INT NOT NULL DEFAULT 0, size BIGINT NOT NULL DEFAULT 0,"
                + " sha256 CHAR(64) NOT NULL DEFAULT '', remark VARCHAR(255) NOT NULL DEFAULT '',"
                + " created_by VARCHAR(32) NOT NULL DEFAULT '', created_at BIGINT NOT NULL DEFAULT 0,"
                + " UNIQUE KEY uq_sv (script_id, version), KEY idx_script (script_id))"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='脚本包版本（整包快照）'");
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_script_file (id BIGINT PRIMARY KEY AUTO_INCREMENT,"
                + " version_id BIGINT NOT NULL, path VARCHAR(255) NOT NULL, content MEDIUMTEXT NOT NULL,"
                + " sha256 CHAR(64) NOT NULL DEFAULT '', size INT NOT NULL DEFAULT 0,"
                + " KEY idx_ver (version_id))"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='脚本包版本内的文件'");
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_script_version_meta (version_id BIGINT PRIMARY KEY,"
                + " language VARCHAR(16) NOT NULL, entry VARCHAR(128) NOT NULL,"
                + " capabilities VARCHAR(64) NOT NULL DEFAULT '')"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='发布时的脚本入口与能力快照'");
        Db.execute("CREATE TABLE IF NOT EXISTS crawler_script_draft (id BIGINT PRIMARY KEY AUTO_INCREMENT,"
                + " script_id BIGINT NOT NULL DEFAULT 0, base_version INT NOT NULL DEFAULT 0,"
                + " name VARCHAR(64) NOT NULL, biz_code VARCHAR(64) NOT NULL,"
                + " entry VARCHAR(128) NOT NULL DEFAULT 'app.py', capabilities VARCHAR(64) NOT NULL DEFAULT '',"
                + " descr VARCHAR(255) NOT NULL DEFAULT '', files_json MEDIUMTEXT NOT NULL,"
                + " updated_by VARCHAR(32) NOT NULL DEFAULT '', updated_at BIGINT NOT NULL DEFAULT 0,"
                + " KEY idx_script (script_id))"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='脚本项目工作草稿'");
    }

    /** 草稿与已发布版本分离；文件始终以完整快照存储。 */
    public static List<Map<String, Object>> draftList() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : Db.query("SELECT id, script_id, base_version, name, biz_code,"
                + " entry, capabilities, descr, updated_by, updated_at FROM crawler_script_draft ORDER BY updated_at DESC, id DESC")) {
            out.add(draftRow(r, false));
        }
        return out;
    }

    public static Map<String, Object> draftInfo(long draftId) {
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_script_draft WHERE id = ?", draftId);
        if (rows.isEmpty()) throw new ApiException("草稿不存在：" + draftId);
        return draftRow(rows.get(0), true);
    }

    public static long draftSave(String username, long draftId, long scriptId, long baseVersion,
                                 String name, String bizCode, String entry, String capabilities,
                                 String descr, String filesJson, String zipB64) {
        String n = cut(name, 64).trim();
        String biz = cut(bizCode, 64).trim();
        String e = normPath(blank(entry) ? "app.py" : entry);
        String caps = normCaps(capabilities);
        if (!NAME_PAT.matcher(n).matches()) throw new ApiException("脚本包标识需为 2-64 位字母/数字/下划线/横线");
        if (!blank(filesJson) && !blank(zipB64)) throw new ApiException("filesJson 与 zipB64 只能二选一");
        List<String[]> files = !blank(zipB64) ? parseZip(zipB64) : parseFilesJson(filesJson);
        List<Map<String, Object>> snapshot = new ArrayList<>();
        for (String[] f : files) snapshot.add(Map.of("path", f[0], "content", f[1]));
        filesJson = Json.write(snapshot);
        synchronized (Db.class) {
            requireBizExists(biz);
            checkUnique(n, biz, scriptId);
            if (scriptId > 0) {
                Map<String, Object> s = requireScript(scriptId);
                if (asLong(s.get("latest_version")) != baseVersion) {
                    throw new ApiException("已发布版本发生变化，请重新载入后再编辑草稿");
                }
            } else if (baseVersion != 0) {
                throw new ApiException("新项目的基础版本必须为 0");
            }
            if (draftId > 0) {
                Map<String, Object> old = requireDraft(draftId);
                if (asLong(old.get("script_id")) != scriptId) throw new ApiException("草稿所属项目不可更改");
                Db.execute("UPDATE crawler_script_draft SET name=?, biz_code=?, entry=?, capabilities=?,"
                        + " descr=?, files_json=?, updated_by=?, updated_at=? WHERE id=?",
                        n, biz, e, caps, cut(descr, 255), filesJson, cut(username, 32), now(), draftId);
                return draftId;
            }
            if (scriptId > 0 && !Db.query("SELECT id FROM crawler_script_draft WHERE script_id = ?", scriptId).isEmpty()) {
                throw new ApiException("该项目已有草稿，请打开现有草稿");
            }
            Map<String, Object> created = Db.execute("INSERT INTO crawler_script_draft"
                    + " (script_id,base_version,name,biz_code,entry,capabilities,descr,files_json,updated_by,updated_at)"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?)", scriptId, baseVersion, n, biz, e, caps,
                    cut(descr, 255), filesJson, cut(username, 32), now());
            return asLong(created.get("insertId"));
        }
    }

    public static long draftPublish(String username, long draftId, String remark) {
        synchronized (Db.class) {
            Map<String, Object> d = requireDraft(draftId);
            long scriptId = asLong(d.get("script_id"));
            if (scriptId > 0 && asLong(requireScript(scriptId).get("latest_version")) != asLong(d.get("base_version"))) {
                throw new ApiException("草稿基础版本已变化，请重新载入后发布");
            }
            List<String[]> files = parseFilesJson(str(d.get("files_json")));
            validateEntry(files, str(d.get("entry")));
            long published = scriptSave(username, scriptId, str(d.get("name")), str(d.get("biz_code")),
                    "python", str(d.get("entry")), str(d.get("capabilities")), str(d.get("descr")),
                    remark, null, str(d.get("files_json")));
            Db.execute("DELETE FROM crawler_script_draft WHERE id = ?", draftId);
            return published;
        }
    }

    public static void draftDelete(long draftId) {
        if (asLong(Db.execute("DELETE FROM crawler_script_draft WHERE id = ?", draftId).get("affectedRows")) == 0) {
            throw new ApiException("草稿不存在：" + draftId);
        }
    }

    private static Map<String, Object> requireDraft(long id) {
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_script_draft WHERE id = ?", id);
        if (rows.isEmpty()) throw new ApiException("草稿不存在：" + id);
        return rows.get(0);
    }

    private static Map<String, Object> draftRow(Map<String, Object> r, boolean withFiles) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", asLong(r.get("id")));
        m.put("scriptId", asLong(r.get("script_id")));
        m.put("baseVersion", asLong(r.get("base_version")));
        m.put("name", str(r.get("name")));
        m.put("bizCode", str(r.get("biz_code")));
        m.put("entry", str(r.get("entry")));
        m.put("capabilities", capsList(str(r.get("capabilities"))));
        m.put("descr", str(r.get("descr")));
        m.put("updatedBy", str(r.get("updated_by")));
        m.put("updatedAt", asLong(r.get("updated_at")));
        if (withFiles) m.put("files", Json.read(str(r.get("files_json"))));
        return m;
    }

    private static void validateEntry(List<String[]> files, String entry) {
        if (!entry.endsWith(".py") || entry.contains("/")) throw new ApiException("入口必须是包根目录下的 .py 文件");
        for (String[] f : files) {
            if (f[0].equals(entry)) {
                if (!Pattern.compile("(?m)^\\s*TaskClass\\s*=").matcher(f[1]).find()
                        && !Pattern.compile("(?m)^\\s*class\\s+TaskClass\\b").matcher(f[1]).find()) {
                    throw new ApiException("入口文件须定义或导出 TaskClass");
                }
                return;
            }
        }
        throw new ApiException("草稿缺少入口文件：" + entry);
    }

    /** 兼容旧 Save 接口：只验证运行器必需的入口路径与文件，不限制导出 TaskClass 的写法。 */
    private static void validateEntryFile(List<String[]> files, String entry) {
        if (!entry.endsWith(".py") || entry.contains("/")) throw new ApiException("入口必须是包根目录下的 .py 文件");
        for (String[] file : files) {
            if (file[0].equals(entry)) return;
        }
        throw new ApiException("脚本包缺少入口文件：" + entry);
    }

    // ---------------- 供 api 层调用 ----------------

    /** 脚本包列表（附最新版本的文件数/大小/指纹） */
    public static List<Map<String, Object>> scriptList() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : Db.query(
                "SELECT s.*, v.file_count AS v_files, v.size AS v_size, v.sha256 AS v_sha,"
                        + " v.remark AS v_remark, v.created_by AS v_by, v.created_at AS v_at"
                        + " FROM crawler_script s LEFT JOIN crawler_script_version v"
                        + " ON v.script_id = s.id AND v.version = s.latest_version ORDER BY s.id")) {
            out.add(scriptRow(r, true));
        }
        return out;
    }

    /** 脚本包详情：meta + 指定版本（0=最新）的文件清单（不含内容） */
    public static Map<String, Object> scriptInfo(long id, long version) {
        synchronized (Db.class) {
            return scriptInfoLocked(id, version);
        }
    }

    private static Map<String, Object> scriptInfoLocked(long id, long version) {
        Map<String, Object> s = requireScript(id);
        Map<String, Object> m = scriptRow(s, false);
        long ver = version > 0 ? version : asLong(s.get("latest_version"));
        List<Map<String, Object>> vrows = Db.query(
                "SELECT * FROM crawler_script_version WHERE script_id = ? AND version = ?", id, ver);
        if (vrows.isEmpty()) throw new ApiException("版本不存在：v" + ver);
        Map<String, Object> v = vrows.get(0);
        List<Map<String, Object>> meta = Db.query("SELECT language, entry, capabilities FROM crawler_script_version_meta"
                + " WHERE version_id = ?", asLong(v.get("id")));
        m.put("metaSnapshot", !meta.isEmpty());
        if (!meta.isEmpty()) {
            m.put("language", str(meta.get(0).get("language")));
            m.put("entry", str(meta.get(0).get("entry")));
            m.put("capabilities", capsList(str(meta.get(0).get("capabilities"))));
        }
        m.put("version", ver);
        m.put("versionId", asLong(v.get("id")));
        m.put("fileCount", asInt(v.get("file_count")));
        m.put("size", asLong(v.get("size")));
        m.put("sha256", str(v.get("sha256")));
        m.put("remark", str(v.get("remark")));
        m.put("createdBy", str(v.get("created_by")));
        m.put("publishedAt", asLong(v.get("created_at")));
        List<Map<String, Object>> files = new ArrayList<>();
        for (Map<String, Object> f : Db.query(
                "SELECT path, sha256, size FROM crawler_script_file WHERE version_id = ? ORDER BY path", asLong(v.get("id")))) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("path", str(f.get("path")));
            fm.put("sha256", str(f.get("sha256")));
            fm.put("size", asInt(f.get("size")));
            files.add(fm);
        }
        m.put("files", files);
        // 历史版本号列表（回滚选择用）
        List<Long> versions = new ArrayList<>();
        for (Map<String, Object> r : Db.query(
                "SELECT version FROM crawler_script_version WHERE script_id = ? ORDER BY version DESC", id)) {
            versions.add(asLong(r.get("version")));
        }
        m.put("versions", versions);
        return m;
    }

    /** 读单个文件内容（在线查看/编辑用） */
    public static Map<String, Object> scriptFile(long id, long version, String path) {
        synchronized (Db.class) {
            return scriptFileLocked(id, version, path);
        }
    }

    private static Map<String, Object> scriptFileLocked(long id, long version, String path) {
        Map<String, Object> s = requireScript(id);
        long ver = version > 0 ? version : asLong(s.get("latest_version"));
        String p = normPath(path);
        List<Map<String, Object>> rows = Db.query(
                "SELECT f.path, f.content, f.sha256, f.size, v.version FROM crawler_script_file f"
                        + " JOIN crawler_script_version v ON v.id = f.version_id"
                        + " WHERE v.script_id = ? AND v.version = ? AND f.path = ?", id, ver, p);
        if (rows.isEmpty()) throw new ApiException("文件不存在：v" + ver + "/" + p);
        Map<String, Object> f = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", str(f.get("path")));
        m.put("content", str(f.get("content")));
        m.put("sha256", str(f.get("sha256")));
        m.put("size", asInt(f.get("size")));
        m.put("version", asLong(f.get("version")));
        return m;
    }

    /**
     * 保存脚本包（id=0 新建，&gt;0 追加新版本）。meta 参数不传时：新建用默认值，更新保留原值。
     * zipB64 与 filesJson 二选一；更新时两者都不传且仅改名称/说明则只改 meta，
     * 入口/能力/语言变化会复制当前文件生成新版本。返回脚本包 id。
     */
    public static long scriptSave(String username, long id, String name, String bizCode, String language,
                                  String entry, String capabilities, String descr, String remark,
                                  String zipB64, String filesJson) {
        boolean hasZip = zipB64 != null && !zipB64.isBlank();
        boolean hasJson = filesJson != null && !filesJson.isBlank();
        List<String[]> files = null;
        if (hasZip && hasJson) {
            throw new ApiException("zipB64 与 filesJson 只能二选一");
        } else if (hasZip) {
            files = parseZip(zipB64);
        } else if (hasJson) {
            files = parseFilesJson(filesJson);
        } else if (id <= 0) {
            throw new ApiException("新建脚本包须提供 zipB64 或 filesJson（更新时不传=仅改 meta 不发新版本）");
        }
        long now = now();
        synchronized (Db.class) {
            Db.txBegin();
            try {
                long scriptId;
                long version;
                if (id > 0) {
                    Map<String, Object> cur = requireScript(id);
                    String newName = blank(name) ? str(cur.get("name")) : cut(name, 64).trim();
                    String newBiz = blank(bizCode) ? str(cur.get("biz_code")) : cut(bizCode, 64).trim();
                    String lang = resolveLanguage(language, str(cur.get("language")));
                    String entryPath = normPath(blank(entry) ? str(cur.get("entry")) : entry);
                    String caps = capabilities == null ? str(cur.get("capabilities")) : normCaps(capabilities);
                    String newDescr = descr == null ? str(cur.get("descr")) : cut(descr, 255);
                    // 入口、语言、能力影响执行行为：即使没有上传文件，也复制当前文件生成新版本。
                    if (files == null && (!entryPath.equals(str(cur.get("entry")))
                            || !caps.equals(str(cur.get("capabilities")))
                            || !lang.equals(str(cur.get("language"))))) {
                        files = new ArrayList<>();
                        for (Map<String, Object> f : Db.query("SELECT f.path, f.content FROM crawler_script_file f"
                                + " JOIN crawler_script_version v ON v.id = f.version_id"
                                + " WHERE v.script_id = ? AND v.version = ? ORDER BY f.path",
                                id, asLong(cur.get("latest_version")))) {
                            files.add(new String[]{str(f.get("path")), str(f.get("content"))});
                        }
                    }
                    if (files != null) validateEntryFile(files, entryPath);
                    if (!NAME_PAT.matcher(newName).matches()) {
                        throw new ApiException("脚本包标识需为 2-64 位字母/数字/下划线/横线");
                    }
                    requireBizExists(newBiz);
                    checkUnique(newName, newBiz, id);
                    // 版本号取历史最大值+1（不能按 latest_version+1：回滚后 latest 停在旧版，
                    // 再发布会撞历史版本号唯一键）
                    version = asLong(Db.cell(
                            "SELECT COALESCE(MAX(version), 0) FROM crawler_script_version WHERE script_id = ?", id)) + 1;
                    Db.execute("UPDATE crawler_script SET name = ?, biz_code = ?, language = ?, entry = ?,"
                                    + " capabilities = ?, descr = ?, updated_at = ? WHERE id = ?",
                            newName, newBiz, lang, entryPath, caps, newDescr, now, id);
                    scriptId = id;
                } else {
                    String newName = cut(name, 64).trim();
                    String newBiz = cut(bizCode, 64).trim();
                    if (!NAME_PAT.matcher(newName).matches()) {
                        throw new ApiException("脚本包标识需为 2-64 位字母/数字/下划线/横线");
                    }
                    requireBizExists(newBiz);
                    checkUnique(newName, newBiz, 0);
                    String lang = resolveLanguage(language, "python");
                    String entryPath = normPath(blank(entry) ? "main.py" : entry);
                    String caps = normCaps(capabilities);
                    validateEntryFile(files, entryPath);
                    Map<String, Object> r = Db.execute(
                            "INSERT INTO crawler_script (name, biz_code, language, entry, capabilities,"
                                    + " latest_version, enabled, descr, created_at, updated_at)"
                                    + " VALUES (?, ?, ?, ?, ?, 0, 1, ?, ?, ?)",
                            newName, newBiz, lang, entryPath, caps, cut(descr, 255), now, now);
                    scriptId = asLong(r.get("insertId"));
                    version = 1;
                }
                if (files != null) insertVersion(scriptId, version, files, remark, username, now);
                Db.txCommit();
                return scriptId;
            } catch (RuntimeException e) {
                try {
                    Db.txRollback();
                } catch (RuntimeException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    /** 启用/停用脚本包（停用后 Script.Pull 拒绝下发，已领任务的设备不受影响） */
    public static void scriptEnable(long id, boolean enabled) {
        synchronized (Db.class) {
            requireScript(id);
            Db.execute("UPDATE crawler_script SET enabled = ?, updated_at = ? WHERE id = ?", enabled ? 1 : 0, now(), id);
        }
    }

    /** 版本切换：可选任一保留的历史版本（包括回滚后重新切回较新的版本）。 */
    public static void scriptRollback(long id, long version) {
        // Keep the existence check, version metadata and current pointer atomic with publication/pruning.
        synchronized (Db.class) {
            Db.txBegin();
            try {
                Map<String, Object> s = requireScript(id);
                long latest = asLong(s.get("latest_version"));
                if (version <= 0) throw new ApiException("版本号必须大于 0");
                if (version == latest) throw new ApiException("已是当前版本，无需回滚");
                Object ok = Db.cell("SELECT COUNT(*) FROM crawler_script_version WHERE script_id = ? AND version = ?", id, version);
                if (asLong(ok) == 0) throw new ApiException("版本不存在：v" + version);
                List<Map<String, Object>> meta = Db.query("SELECT m.language, m.entry, m.capabilities"
                        + " FROM crawler_script_version_meta m JOIN crawler_script_version v ON v.id = m.version_id"
                        + " WHERE v.script_id = ? AND v.version = ?", id, version);
                if (meta.isEmpty()) {
                    Db.execute("UPDATE crawler_script SET latest_version = ?, updated_at = ? WHERE id = ?", version, now(), id);
                } else {
                    Map<String, Object> vm = meta.get(0);
                    Db.execute("UPDATE crawler_script SET latest_version = ?, language = ?, entry = ?,"
                            + " capabilities = ?, updated_at = ? WHERE id = ?", version,
                            str(vm.get("language")), str(vm.get("entry")), str(vm.get("capabilities")), now(), id);
                }
                Db.txCommit();
            } catch (RuntimeException | Error failure) {
                try { Db.txRollback(); } catch (RuntimeException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        }
    }

    /** 删除脚本包（连同全部版本与文件） */
    public static void scriptDelete(long id) {
        synchronized (Db.class) {
            Db.txBegin();
            try {
                requireScript(id);
                Db.execute("DELETE FROM crawler_script_draft WHERE script_id = ?", id);
                Db.execute("DELETE FROM crawler_script_version_meta WHERE version_id IN"
                        + " (SELECT id FROM crawler_script_version WHERE script_id = ?)", id);
                Db.execute("DELETE FROM crawler_script_file WHERE version_id IN"
                        + " (SELECT id FROM crawler_script_version WHERE script_id = ?)", id);
                Db.execute("DELETE FROM crawler_script_version WHERE script_id = ?", id);
                Db.execute("DELETE FROM crawler_script WHERE id = ?", id);
                Db.txCommit();
            } catch (RuntimeException | Error failure) {
                try { Db.txRollback(); } catch (RuntimeException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        }
    }

    /**
     * 执行器拉取：比对包 id 与版本号。删除重建同业务包时，即使版本号相同也全量下发。
     * 旧执行器不传 scriptId（-1）时只按版本号比较，以兼容已有调用。
     * 有新版返回 {updated:true, script:{...含 files 全量}};
     * 无新版返回 {updated:false, version:latest}；未配置/已停用直接报错（执行器据此把任务判失败）。
     */
    public static Map<String, Object> scriptPull(String bizCode, long clientVersion, long clientScriptId) {
        // The package pointer and all files must come from the same publication/deletion state.
        synchronized (Db.class) {
            return scriptPullLocked(bizCode, clientVersion, clientScriptId);
        }
    }

    private static Map<String, Object> scriptPullLocked(String bizCode, long clientVersion, long clientScriptId) {
        bizCode = cut(bizCode, 64).trim();
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_script WHERE biz_code = ?", bizCode);
        if (rows.isEmpty()) throw new ApiException("业务「" + bizCode + "」没有配置脚本包");
        Map<String, Object> s = rows.get(0);
        if (asInt(s.get("enabled")) == 0) throw new ApiException("业务「" + bizCode + "」的脚本包已停用");
        long scriptId = asLong(s.get("id"));
        long latest = asLong(s.get("latest_version"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bizCode", bizCode);
        out.put("scriptId", scriptId);
        if (clientVersion == latest && (clientScriptId < 0 || clientScriptId == scriptId)) {
            // 版本相等才跳过（用 >= 的话，包被删建后版本号重置，设备端残留的更高本地版本会永远收不到新包）
            // 无新版也带 meta：管理页 meta-only 修改（能力声明/入口等）要能推到设备
            out.put("updated", false);
            out.put("version", latest);
            out.put("entry", str(s.get("entry")));
            out.put("language", str(s.get("language")));
            out.put("capabilities", capsList(str(s.get("capabilities"))));
            return out;
        }
        List<Map<String, Object>> vrows = Db.query(
                "SELECT * FROM crawler_script_version WHERE script_id = ? AND version = ?", scriptId, latest);
        if (vrows.isEmpty()) throw new ApiException("脚本包版本数据缺失：" + bizCode + " v" + latest);
        Map<String, Object> v = vrows.get(0);
        List<Map<String, Object>> files = new ArrayList<>();
        for (Map<String, Object> f : Db.query(
                "SELECT path, content FROM crawler_script_file WHERE version_id = ? ORDER BY path", asLong(v.get("id")))) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("path", str(f.get("path")));
            fm.put("content", str(f.get("content")));
            files.add(fm);
        }
        Map<String, Object> script = new LinkedHashMap<>();
        script.put("id", asLong(s.get("id")));
        script.put("name", str(s.get("name")));
        script.put("bizCode", bizCode);
        script.put("language", str(s.get("language")));
        script.put("entry", str(s.get("entry")));
        script.put("capabilities", capsList(str(s.get("capabilities"))));
        script.put("version", latest);
        script.put("sha256", str(v.get("sha256")));
        script.put("files", files);
        out.put("updated", true);
        out.put("script", script);
        return out;
    }

    // ---------------- 内部实现 ----------------

    /** 统一输出行（camelCase；capabilities 转数组） */
    private static Map<String, Object> scriptRow(Map<String, Object> r, boolean withVersionMeta) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", asLong(r.get("id")));
        m.put("name", str(r.get("name")));
        m.put("bizCode", str(r.get("biz_code")));
        m.put("language", str(r.get("language")));
        m.put("entry", str(r.get("entry")));
        m.put("capabilities", capsList(str(r.get("capabilities"))));
        m.put("latestVersion", asLong(r.get("latest_version")));
        m.put("enabled", asInt(r.get("enabled")) == 1);
        m.put("descr", str(r.get("descr")));
        m.put("createdAt", asLong(r.get("created_at")));
        m.put("updatedAt", asLong(r.get("updated_at")));
        if (withVersionMeta) {
            m.put("fileCount", asInt(r.get("v_files")));
            m.put("size", asLong(r.get("v_size")));
            m.put("sha256", str(r.get("v_sha")));
            m.put("remark", str(r.get("v_remark")));
            m.put("publishedBy", str(r.get("v_by")));
            m.put("publishedAt", asLong(r.get("v_at")));
        }
        return m;
    }

    /** 插入一个版本（文件批量入库）+ 更新 latest_version + 清理超出保留数的历史版本 */
    private static void insertVersion(long scriptId, long version, List<String[]> files, String remark,
                                      String by, long now) {
        if (files.size() > FILES_MAX) throw new ApiException("文件数超过 " + FILES_MAX + " 上限");
        List<String[]> rows = new ArrayList<>();
        for (String[] f : files) {
            byte[] data = f[1].getBytes(StandardCharsets.UTF_8);
            rows.add(new String[]{f[0], f[1], sha256Hex(data), String.valueOf(data.length)});
        }
        rows.sort(Comparator.comparing(a -> a[0]));
        StringBuilder fingerprint = new StringBuilder();
        long total = 0;
        for (String[] r : rows) {
            fingerprint.append(r[0]).append(':').append(r[2]).append('\n');
            total += Long.parseLong(r[3]);
        }
        Map<String, Object> r = Db.execute(
                "INSERT INTO crawler_script_version (script_id, version, file_count, size, sha256, remark, created_by, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                scriptId, version, rows.size(), total, sha256Hex(fingerprint.toString().getBytes(StandardCharsets.UTF_8)),
                cut(remark, 255), cut(by, 32), now);
        long versionId = asLong(r.get("insertId"));
        Map<String, Object> currentMeta = requireScript(scriptId);
        Db.execute("INSERT INTO crawler_script_version_meta (version_id,language,entry,capabilities)"
                        + " VALUES (?,?,?,?)", versionId, str(currentMeta.get("language")),
                str(currentMeta.get("entry")), str(currentMeta.get("capabilities")));
        List<Object> ps = new ArrayList<>();
        StringBuilder sql = new StringBuilder();
        int n = 0;
        for (String[] f : rows) {
            if (n == 0) sql = new StringBuilder(
                    "INSERT INTO crawler_script_file (version_id, path, content, sha256, size) VALUES ");
            else sql.append(',');
            sql.append("(?, ?, ?, ?, ?)");
            ps.add(versionId);
            ps.add(f[0]);
            ps.add(f[1]);
            ps.add(f[2]);
            ps.add(Long.parseLong(f[3]));
            if (++n >= 40) {
                Db.execute(sql.toString(), ps.toArray());
                ps = new ArrayList<>();
                n = 0;
            }
        }
        if (n > 0) Db.execute(sql.toString(), ps.toArray());
        Db.execute("UPDATE crawler_script SET latest_version = ?, updated_at = ? WHERE id = ?", version, now, scriptId);
        pruneVersions(scriptId);
    }

    /** 只保留最近 KEEP_VERSIONS 个版本（派生表绕过 MySQL 同表子查询限制） */
    private static void pruneVersions(long scriptId) {
        Object keep = Db.cell("SELECT version FROM (SELECT version FROM crawler_script_version"
                + " WHERE script_id = ? ORDER BY version DESC LIMIT 1 OFFSET ?) x", scriptId, KEEP_VERSIONS - 1);
        if (keep == null) return;
        long threshold = asLong(keep);
        Db.execute("DELETE FROM crawler_script_version_meta WHERE version_id IN"
                + " (SELECT id FROM crawler_script_version WHERE script_id = ? AND version < ?)", scriptId, threshold);
        Db.execute("DELETE FROM crawler_script_file WHERE version_id IN"
                + " (SELECT id FROM crawler_script_version WHERE script_id = ? AND version < ?)", scriptId, threshold);
        Db.execute("DELETE FROM crawler_script_version WHERE script_id = ? AND version < ?", scriptId, threshold);
    }

    /** zip 包解析：防 Zip Slip（..、绝对路径、盘符），限类型/大小/数量，内容按 UTF-8 文本读入 */
    private static List<String[]> parseZip(String zipB64) {
        byte[] zip;
        try {
            zip = Base64.getDecoder().decode(zipB64.trim());
        } catch (IllegalArgumentException e) {
            throw new ApiException("zipB64 不是合法的 base64");
        }
        if (zip.length > PKG_MAX) throw new ApiException("压缩包超过 " + (PKG_MAX / 1024 / 1024) + "MB 上限");
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        long total = 0;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                // 部分 Windows 打包工具的条目用反斜杠分隔：先归一为 / 再做安全校验
                // （..\\evil.py 归一成 ../evil.py 后照样被段检查拦下，盘符冒号规则也不受影响）
                String path = normPath(e.getName().replace('\\', '/'));
                checkExt(path);
                if (!seen.add(path)) throw new ApiException("包内存在重复路径：" + path);
                byte[] data = zis.readNBytes(FILE_MAX + 1);
                if (data.length > FILE_MAX) throw new ApiException("文件超过 512KB 上限：" + path);
                total += data.length;
                if (total > PKG_MAX) throw new ApiException("包总大小超过 " + (PKG_MAX / 1024 / 1024) + "MB 上限");
                if (out.size() >= FILES_MAX) throw new ApiException("文件数超过 " + FILES_MAX + " 上限");
                out.add(new String[]{path, new String(data, StandardCharsets.UTF_8)});
            }
        } catch (ApiException ae) {
            throw ae;
        } catch (IOException e) {
            throw new ApiException("压缩包解析失败：" + e.getMessage());
        }
        if (out.isEmpty()) throw new ApiException("压缩包里没有文件");
        checkPathConflicts(seen);
        return out;
    }

    /** files_json 解析：[{path, content}]，校验规则同 zip */
    private static List<String[]> parseFilesJson(String filesJson) {
        Object v;
        try {
            v = Json.read(filesJson);
        } catch (Exception e) {
            throw new ApiException("filesJson 不是合法 JSON");
        }
        if (!(v instanceof List<?> l) || l.isEmpty()) throw new ApiException("filesJson 须为非空 JSON 数组");
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        long total = 0;
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> m)) throw new ApiException("filesJson 数组项须为对象 {path, content}");
            String path = normPath(str(m.get("path")));
            checkExt(path);
            if (!seen.add(path)) throw new ApiException("filesJson 存在重复路径：" + path);
            String content = m.get("content") == null ? "" : String.valueOf(m.get("content"));
            byte[] data = content.getBytes(StandardCharsets.UTF_8);
            if (data.length > FILE_MAX) throw new ApiException("文件超过 512KB 上限：" + path);
            total += data.length;
            if (total > PKG_MAX) throw new ApiException("包总大小超过 " + (PKG_MAX / 1024 / 1024) + "MB 上限");
            if (out.size() >= FILES_MAX) throw new ApiException("文件数超过 " + FILES_MAX + " 上限");
            out.add(new String[]{path, content});
        }
        checkPathConflicts(seen);
        return out;
    }

    /** 文件不能同时充当目录；按每段祖先检查，不能只比较排序后相邻的路径。 */
    private static void checkPathConflicts(Set<String> paths) {
        for (String path : paths) {
            int slash = path.indexOf('/');
            while (slash >= 0) {
                String ancestor = path.substring(0, slash);
                if (paths.contains(ancestor)) {
                    throw new ApiException("文件与文件夹路径冲突：" + ancestor + " / " + path);
                }
                slash = path.indexOf('/', slash + 1);
            }
        }
    }

    /** 包内路径归一与安全校验（Zip Slip 防线），统一 / 分隔 */
    private static String normPath(String p) {
        p = p == null ? "" : p.trim();
        if (p.isEmpty()) throw new ApiException("包内文件路径不能为空");
        if (p.startsWith("/") || p.contains("\\") || p.contains(":")) {
            throw new ApiException("非法包内路径：" + p);
        }
        if (!PATH_PAT.matcher(p).matches()) {
            throw new ApiException("包内路径仅允许字母/数字/_ - . /（1-255 位）：" + p);
        }
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                throw new ApiException("非法包内路径：" + p);
            }
        }
        return p;
    }

    /** 扩展名白名单（无扩展名放行） */
    private static void checkExt(String path) {
        int dot = path.lastIndexOf('.');
        int slash = path.lastIndexOf('/');
        if (dot <= slash) return;
        String ext = path.substring(dot + 1).toLowerCase();
        if (!EXT_OK.contains(ext)) throw new ApiException("不允许的文件类型 ." + ext + "：" + path);
    }

    /**
     * 能力声明归一：逗号（中英文皆可）分隔，去空白去重，白名单校验。
     * 传 none / - 表示清空（框架把空串参数当作未传，无法用空串表达清空）。
     */
    private static String normCaps(String capabilities) {
        if (capabilities == null) return "";
        String trimmed = capabilities.trim();
        if (trimmed.isEmpty() || trimmed.equalsIgnoreCase("none") || trimmed.equals("-")) return "";
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String c : trimmed.split("[,，]")) {
            String t = c.trim();
            if (t.isEmpty()) continue;
            if (!CAPABILITIES.contains(t)) {
                throw new ApiException("未知能力声明：" + t + "（可选：" + String.join("/", CAPABILITIES) + "，清空传 none）");
            }
            out.add(t);
        }
        return String.join(",", out);
    }

    private static List<String> capsList(String capabilities) {
        List<String> out = new ArrayList<>();
        for (String c : capabilities.split(",")) {
            if (!c.isEmpty()) out.add(c);
        }
        return out;
    }

    /** 语言解析：未传用默认；传了须在白名单 */
    private static String resolveLanguage(String language, String def) {
        String lang = blank(language) ? def : language.trim();
        if (!LANGUAGES.contains(lang)) {
            throw new ApiException("不支持的语言：" + lang + "（当前支持：" + String.join("/", LANGUAGES) + "）");
        }
        return lang;
    }

    private static void requireBizExists(String bizCode) {
        if (Db.query("SELECT code FROM crawler_business WHERE code = ?", bizCode).isEmpty()) {
            throw new ApiException("业务不存在：" + bizCode + "（先在业务管理中创建）");
        }
    }

    /** 名称与业务码唯一性（编辑时排除自身） */
    private static void checkUnique(String name, String bizCode, long excludeId) {
        for (Map<String, Object> r : Db.query("SELECT id FROM crawler_script WHERE name = ? AND id <> ?", name, excludeId)) {
            throw new ApiException("脚本包标识已存在：" + name);
        }
        for (Map<String, Object> r : Db.query("SELECT id FROM crawler_script WHERE biz_code = ? AND id <> ?", bizCode, excludeId)) {
            throw new ApiException("业务「" + bizCode + "」已绑定其他脚本包（一个业务一个包，可编辑原包发新版本）");
        }
    }

    private static Map<String, Object> requireScript(long id) {
        List<Map<String, Object>> rows = Db.query("SELECT * FROM crawler_script WHERE id = ?", id);
        if (rows.isEmpty()) throw new ApiException("脚本包不存在：" + id);
        return rows.get(0);
    }

    private static String sha256Hex(byte[] data) {
        try {
            StringBuilder sb = new StringBuilder(64);
            for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static long now() {
        return System.currentTimeMillis() / 1000;
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static long asLong(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    private static int asInt(Object o) {
        return (int) asLong(o);
    }
}
