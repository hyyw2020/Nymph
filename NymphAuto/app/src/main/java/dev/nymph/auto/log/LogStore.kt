package dev.nymph.auto.log

import android.content.Context
import dev.nymph.auto.core.log.LogEntry
import dev.nymph.auto.core.log.RunLog
import java.io.File

/**
 * 日志持久化：把 [RunLog] 的每条记录追加到 filesDir/logs/nymphauto.log。
 *
 * - 单文件上限 512KB，超限滚动为 .1（只保留一份历史），防止长跑写满存储；
 * - 无网络权限，导出仅支持应用内查看与系统分享（ACTION_SEND）；
 * - 在 [dev.nymph.auto.NymphApp.onCreate] 初始化一次。
 */
object LogStore {

    private const val MAX_BYTES = 512 * 1024L
    private var file: File? = null

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val dir = File(context.filesDir, "logs")
        runCatching { dir.mkdirs() }
        val f = File(dir, "nymphauto.log")
        file = f
        RunLog.addListener { entry -> append(entry) }
    }

    private fun append(entry: LogEntry) {
        val f = file ?: return
        runCatching {
            if (f.length() > MAX_BYTES) {
                val old = File(f.parentFile, f.name + ".1")
                old.delete()
                f.renameTo(old)
                f.createNewFile()
            }
            f.appendText(entry.format() + "\n")
        }
    }

    /** 读取最近 [lines] 行（供日志页展示）。 */
    fun tail(lines: Int = 500): List<String> {
        val f = file ?: return RunLog.snapshot().map { it.format() }
        val all = runCatching { f.readLines() }.getOrDefault(emptyList())
        return if (all.size <= lines) all else all.takeLast(lines)
    }

    fun exportText(): String = tail(2000).joinToString("\n")

    fun clear() {
        RunLog.clear()
        runCatching { file?.writeText("") }
    }
}
