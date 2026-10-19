package dev.nymph.auto.core.store

import dev.nymph.auto.core.importer.ScriptCodec
import dev.nymph.auto.core.model.Script
import dev.nymph.auto.core.runner.ScriptDeps
import dev.nymph.auto.core.runner.dependencies
import java.io.File

/**
 * 脚本库：导入的脚本持久化到本地目录（每个脚本一个 JSON 文件）。
 *
 * 设计约束：
 *  - 纯 JVM（File 抽象），core 单测用临时目录即可验证；
 *  - 编解码走 [ScriptCodec]（与 RunnerService 传输同一格式）；
 *  - 宽容：坏文件跳过不计入列表，绝不因单文件损坏影响整体；
 *  - 文件名净化：脚本名转安全文件名，重名覆盖（视为再次保存）。
 */
class ScriptStore(private val dir: File) {

    /** 列表项（轻量：不含动作体，供 UI 展示；含依赖清单一行摘要）。 */
    data class Item(
        val name: String,
        val steps: Int,
        val savedAt: Long,
        val file: File,
        val deps: ScriptDeps = ScriptDeps(),
    )

    private val lock = Any()
    private var lastSaveAt = 0L

    init {
        runCatching { dir.mkdirs() }
    }

    /** 全部脚本（按保存时间倒序；坏文件跳过）。 */
    fun list(): List<Item> = (dir.listFiles() ?: emptyArray())
        .filter { it.isFile && it.name.endsWith(SUFFIX) }
        .mapNotNull { f ->
            val s = runCatching { ScriptCodec.decode(f.readText()) }.getOrNull() ?: return@mapNotNull null
            Item(
                name = s.name.ifBlank { f.nameWithoutExtension },
                steps = s.totalActionCount(),
                savedAt = f.lastModified(),
                file = f,
                deps = s.dependencies(),
            )
        }
        .sortedByDescending { it.savedAt }

    /** 保存（写入/覆盖），返回文件。 */
    fun save(script: Script): File = synchronized(lock) {
        val f = File(dir, safeName(script.name) + SUFFIX)
        f.writeText(ScriptCodec.encode(script))
        // 同一毫秒内的连续保存会得到相同 mtime 导致排序不稳；这里单调递增兜底
        val bumped = maxOf(System.currentTimeMillis(), lastSaveAt + 1)
        runCatching { f.setLastModified(bumped) }
        lastSaveAt = bumped
        f
    }

    /** 按列表项名称删除（匹配 name 字段或文件名）。 */
    fun delete(name: String): Boolean {
        val target = list().firstOrNull { it.name == name }?.file
            ?: File(dir, safeName(name) + SUFFIX).takeIf { it.exists() }
            ?: return false
        return target.delete()
    }

    /** 按名称读取完整脚本。 */
    fun load(name: String): Script? {
        val f = list().firstOrNull { it.name == name }?.file
            ?: File(dir, safeName(name) + SUFFIX).takeIf { it.exists() }
            ?: return null
        return runCatching { ScriptCodec.decode(f.readText()) }.getOrNull()
    }

    companion object {
        const val SUFFIX = ".json"

        /** 脚本名 → 安全文件名（去路径分隔符与控制字符，限长 80）。 */
        fun safeName(raw: String): String {
            val s = raw.trim().ifEmpty { "script" }
            val cleaned = buildString {
                s.forEach { c ->
                    append(
                        when {
                            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "._-一-龥（）()【】" -> c
                            else -> '_'
                        },
                    )
                }
            }.trim('_').take(80)
            return cleaned.ifEmpty { "script" }
        }
    }
}
