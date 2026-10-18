package dev.nymph.auto.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import dev.nymph.auto.R
import dev.nymph.auto.core.log.LogLevel
import dev.nymph.auto.core.log.RunLog
import dev.nymph.auto.log.LogStore

/**
 * 运行日志页：展示导入/执行/异常的完整流水（本地滚动文件 + 内存缓冲）。
 * 支持分享导出（系统分享面板）与清空。无网络权限，日志不会外传。
 */
class LogActivity : Activity() {

    private lateinit var lv: ListView
    private lateinit var tvEmpty: TextView
    private var adapter: ArrayAdapter<String>? = null

    private val onEntry: (dev.nymph.auto.core.log.LogEntry) -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_log)
        lv = findViewById(R.id.lvLog)
        tvEmpty = findViewById(R.id.tvLogEmpty)
        findViewById<Button>(R.id.btnLogShare).setOnClickListener { share() }
        findViewById<Button>(R.id.btnLogClear).setOnClickListener {
            LogStore.clear()
            refresh()
        }
        refresh()
    }

    override fun onStart() {
        super.onStart()
        RunLog.addListener(onEntry)
    }

    override fun onStop() {
        RunLog.removeListener(onEntry)
        super.onStop()
    }

    private fun refresh() {
        val lines = LogStore.tail(500)
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, lines)
        lv.adapter = adapter
        tvEmpty.visibility = if (lines.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        if (lines.isNotEmpty()) lv.setSelection(lines.size - 1)
    }

    private fun share() {
        val text = buildString {
            appendLine("== NymphAuto 运行日志 ==")
            append(LogStore.exportText().ifEmpty { "（暂无日志）" })
        }
        startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "NymphAuto 运行日志")
                    putExtra(Intent.EXTRA_TEXT, text)
                },
                "分享日志",
            ),
        )
    }
}
