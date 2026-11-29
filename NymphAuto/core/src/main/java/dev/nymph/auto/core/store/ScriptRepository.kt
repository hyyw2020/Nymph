package dev.nymph.auto.core.store

import dev.nymph.auto.core.importer.ScriptCodec
import dev.nymph.auto.core.importer.ScriptCompressor
import dev.nymph.auto.core.model.Script
import java.io.File

/**
 * 脚本仓库（v2.7.0，纯 JVM 可测）：版本/修订/回滚。
 *
 * ## 回应的不足
 *
 * 「无脚本引用/版本/ScriptRepository」——v2.6.0 只有 ScriptStore 的单文件覆盖写，
 * 误删一个动作、或自动覆盖一次录制结果就再也回不去。本类在保存时：
 *  1. 递增 [Script.revision]；
 *  2. 把**上一版**快照写进 `.history/<name>.r<N>.naz`（同样走压缩容器）；
 *  3. 只保留最近 [keepVersions] 份，自动清理更旧的。
 *
 * 历史目录是脚本目录下的子目录，`ScriptStore.list()` 用 `isFile` 过滤且
 * 不递归，故历史快照不会被误列成脚本。全部基于已有 File 抽象，不引入
 * 数据库、不新增权限、不联网。
 */
class ScriptRepository(
    private val store: ScriptStore,
    historyDir: File,
    private val keepVersions: Int = 8,
) {
    private val history = historyDir

    data class Version(
        val revision: Int,
        val savedAt: Long,
        val steps: Int,
        val file: File,
    )

    init {
        runCatching { history.mkdirs() }
        // v2.9.42（③）：历史快照写 .naz 也走 AtomicTextFile，崩溃残留是 .naz.tmp-<nano>-<tid>；
        // 此前 cleanupStale 只在脚本主目录调用，.history 的残留从未被清、持续堆积。这里补上。
        runCatching { AtomicTextFile.cleanupStale(history) }
    }

    /** 保存并返回带新修订号的脚本；旧版本自动进历史。 */
    fun save(script: Script): Script = synchronized(SAVE_LOCK) {
        val previous = store.load(script.name)
        if (previous != null) snapshot(previous)
        val next = script.copy(revision = (previous?.revision ?: 0) + 1)
        store.save(next)
        next
    }

    /** 某脚本的历史版本（新→旧），不含当前版本。 */
    fun versions(name: String): List<Version> {
        // v2.9.35：此前用 startsWith(safeName+".r")，脚本名互为前缀时（"a" 与
        // "a.r"）会把对方的历史文件也列进来、purge 时误删。改为完整锚定正则，
        // 精确匹配 <safeName>.r<数字>.naz。
        val versionRegex = versionRegexOf(name)
        return (history.listFiles() ?: emptyArray())
            .filter { it.isFile && versionRegex.matches(it.name) }
            .mapNotNull { f ->
                val rev = REV_REGEX.find(f.name)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                val s = ScriptCodec.decode(f.readText()) ?: return@mapNotNull null
                Version(rev, f.lastModified(), s.totalActionCount(), f)
            }
            .sortedByDescending { it.revision }
    }

    /** 读取某个历史版本的完整脚本（不写回；由 UI 决定是否再次 save）。 */
    fun restore(name: String, revision: Int): Script? {
        val f = File(history, "${prefixOf(name)}$revision$SUFFIX")
        if (!f.isFile) return null
        return ScriptCodec.decode(f.readText())
    }

    /** 删除脚本时一并清理其历史，避免残留文件无限增长。 */
    fun purge(name: String) {
        val versionRegex = versionRegexOf(name)
        (history.listFiles() ?: emptyArray())
            .filter { it.isFile && versionRegex.matches(it.name) }
            .forEach { runCatching { it.delete() } }
    }

    private fun snapshot(s: Script) {
        val rev = s.revision
        if (rev <= 0) return
        val f = File(history, "${prefixOf(s.name)}$rev$SUFFIX")
        // v2.9.0：历史快照同样原子写，回滚点不会是半截文件。
        // v3.2.4：此前忽略 write 返回值——磁盘满 / 目录不可写时快照静默丢失，
        // 主脚本却照常推进 revision，`versions()` 里出现空洞，回滚承诺失效。
        // 快照是保存事务的一部分：写不进去就让本次保存失败，旧版本仍在原处，数据不丢。
        if (!AtomicTextFile.write(f, ScriptCompressor.encode(s))) {
            throw java.io.IOException("历史版本备份失败：${f.name}（本次保存已中止）")
        }
        trim(s.name)
    }

    private fun trim(name: String) {
        val all = versions(name)
        if (all.size > keepVersions) {
            all.drop(keepVersions).forEach { runCatching { it.file.delete() } }
        }
    }

    /**
     * 历史文件名前缀（v3.2.4）：跟随 [ScriptStore.fileOf] 的**真实**文件名。
     * 净化撞名时主文件是 `<safeName>-<hash>.json`，历史也必须是同一前缀，
     * 否则 `versions()/restore()/purge()` 会指向另一个脚本的历史。
     */
    private fun prefixOf(name: String): String =
        store.fileOf(name).nameWithoutExtension + ".r"

    /** 完整锚定的历史版本文件名正则：^<实际文件前缀>.r<数字>.naz$。 */
    private fun versionRegexOf(name: String): Regex =
        Regex("^" + Regex.escape(store.fileOf(name).nameWithoutExtension) + """\.r(\d+)\.naz$""")

    companion object {
        private const val SUFFIX = ".naz"
        private val REV_REGEX = Regex("""\.r(\d+)\.naz$""")

        /**
         * 保存事务锁（v3.2.4）。`save()` 是「读旧版本 → 写快照 → 递增 revision →
         * 写新版本」四步，旧实现各步只依赖 ScriptStore 自己的小锁，两个线程同时
         * 保存同名脚本会读到同一个 revision，历史文件互相覆盖、版本号重复。
         * 仓库实例由 UI / 悬浮编辑器各自 new，实例锁挡不住，故用进程级锁；
         * 顺序固定为 SAVE_LOCK → store.lock，不会反向持锁。
         */
        private val SAVE_LOCK = Any()
    }
}
