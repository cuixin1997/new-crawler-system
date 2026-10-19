package com.crawler.executor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 脚本包落盘：filesDir/scripts/<bizCode>/meta.json + <version>/...。
 * 云端有新版则整包覆盖写新目录，保留最近 KEEP_VERSIONS 版（供手动排查，运行恒用 meta 指向的版本）。
 */
class ScriptStore(context: Context) {

    private val root = File(context.filesDir, "scripts")
    private val sourceScope = Config.load(context.getSharedPreferences("config", Context.MODE_PRIVATE)).let {
        HookRegistry.digest(it.serverUrl + "\n" + it.username)
    }

    /** 本地当前版本（没有包返回 0，用于 Script.Pull 比对） */
    fun versionOf(bizCode: String): Int = meta(bizCode)?.optInt("version") ?: 0

    /** 脚本包身份；旧缓存没有 id 时返回 0，促使云端重新下发完整快照。 */
    fun scriptIdOf(bizCode: String): Long = meta(bizCode)?.optLong("id") ?: 0L

    fun meta(bizCode: String): JSONObject? {
        val f = metaFile(bizCode)
        if (!f.isFile) return null
        return runCatching { JSONObject(f.readText()) }
            .getOrNull()?.takeIf { it.optString("sourceScope") == sourceScope }
    }

    @Synchronized
    fun save(bizCode: String, script: JSONObject) {
        val version = script.getInt("version")
        val dir = versionDir(bizCode, version)
        val stage = File(dir.parentFile, "${version}.stage")
        stage.deleteRecursively()
        stage.mkdirs()
        val files = script.getJSONArray("files")
        val fingerprints = mutableListOf<Pair<String, String>>()
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            val path = f.getString("path")
            val content = f.getString("content")
            val out = File(stage, path)
            require(out.canonicalPath.startsWith(stage.canonicalPath + File.separator)) { "非法脚本路径：$path" }
            out.parentFile?.mkdirs()
            out.writeText(content, Charsets.UTF_8)
            fingerprints.add(path to sha256(content.toByteArray(Charsets.UTF_8)))
        }
        val manifest = fingerprints.sortedBy { it.first }.joinToString("") { (path, hash) -> "$path:$hash\n" }
        val actual = sha256(manifest.toByteArray(Charsets.UTF_8))
        require(actual == script.getString("sha256")) { "脚本包校验失败：$bizCode v$version" }
        dir.deleteRecursively()
        require(stage.renameTo(dir)) { "脚本包切换失败：$bizCode v$version" }
        metaFile(bizCode).writeText(
            JSONObject().apply {
                put("id", script.getLong("id"))
                put("sourceScope", sourceScope)
                put("version", version)
                put("entry", script.optString("entry", "main.py"))
                put("language", script.optString("language", "python"))
                put("name", script.optString("name", bizCode))
                put("sha256", script.optString("sha256", ""))
                put("capabilities", script.optJSONArray("capabilities") ?: JSONArray())
            }.toString(),
        )
        prune(bizCode, version)
        ExecutorState.log("脚本包已更新：$bizCode v$version（${files.length()} 个文件）")
    }

    private fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(data).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun scriptDir(bizCode: String): File = versionDir(bizCode, versionOf(bizCode))

    /** 脚本落盘根目录（Python 侧按它清理模块缓存：热更新换版本目录/跨业务同名模块都靠它） */
    fun rootDir(): File = root

    /**
     * 云端无新版但 meta 有变（管理页 meta-only 修改能力声明/入口）：只刷新 meta，不动文件。
     * Script.Pull 无更新响应里带 entry/language/capabilities。
     */
    @Synchronized
    fun refreshMeta(bizCode: String, resp: JSONObject) {
        val cur = meta(bizCode) ?: return
        val patched = JSONObject().apply {
            put("id", cur.optLong("id"))
            put("sourceScope", sourceScope)
            put("version", cur.optInt("version"))
            put("entry", resp.optString("entry", cur.optString("entry", "main.py")))
            put("language", resp.optString("language", cur.optString("language", "python")))
            put("name", cur.optString("name", bizCode))
            put("sha256", cur.optString("sha256", ""))
            put("capabilities", resp.optJSONArray("capabilities") ?: cur.optJSONArray("capabilities") ?: JSONArray())
        }
        if (patched.toString() != cur.toString()) {
            metaFile(bizCode).writeText(patched.toString())
            ExecutorState.log("脚本包配置已刷新：$bizCode v${patched.optInt("version")}"
                + " capabilities=${patched.optJSONArray("capabilities")}")
        }
    }

    /** 只保留最近 KEEP_VERSIONS 个版本 + 运行中指向的版本（回滚后可能是旧版本，必须保留） */
    private fun prune(bizCode: String, keepVersion: Int) {
        root.resolve(bizCode)
            .listFiles { f -> f.isDirectory && f.name.toIntOrNull() != null }
            ?.sortedByDescending { it.name.toInt() }
            ?.forEachIndexed { index, dir ->
                if (index >= KEEP_VERSIONS && dir.name.toInt() != keepVersion) {
                    dir.deleteRecursively()
                }
            }
    }

    private fun metaFile(bizCode: String) = root.resolve(bizCode).resolve("meta.json")
    private fun versionDir(bizCode: String, version: Int) = root.resolve(bizCode).resolve(version.toString())

    companion object {
        private const val KEEP_VERSIONS = 2
    }
}
