package dev.nymph.auto.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.nymph.auto.R
import dev.nymph.auto.core.importer.Importer
import dev.nymph.auto.core.importer.ScriptCodec
import dev.nymph.auto.core.model.Script
import dev.nymph.auto.engine.AutoClickService
import dev.nymph.auto.service.RunnerService

/**
 * 主界面骨架：权限引导 + 脚本导入（多方言）+ 运行入口。
 * 完整版应扩展为脚本列表/编辑器/录制器（见方案文档 M1-M4）。
 */
class MainActivity : Activity() {

    private lateinit var tvStatus: TextView
    private var pendingScript: Script? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        tvStatus = findViewById(R.id.tvStatus)
        findViewById<Button>(R.id.btnA11y).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btnOverlay).setOnClickListener {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
        }
        findViewById<Button>(R.id.btnImport).setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, REQ_IMPORT)
        }
        findViewById<Button>(R.id.btnRun).setOnClickListener { runPending() }
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val a11y = AutoClickService.isEnabled(this)
        val overlay = Settings.canDrawOverlays(this)
        val shot = Build.VERSION.SDK_INT >= 30
        tvStatus.text = buildString {
            append("无障碍：").append(if (a11y) "已开启" else "未开启").append('\n')
            append("悬浮窗：").append(if (overlay) "已授权" else "未授权").append('\n')
            append("截图通道：").append(if (shot) "无障碍截图（Android 11+）" else "不可用（用节点/文字动作）")
        }
    }

    @Deprecated("SAF 回调用法保留")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK || data?.data == null) return
        runCatching {
            val bytes = contentResolver.openInputStream(data.data!!)?.use { it.readBytes() }
            bytes?.toString(Charsets.UTF_8) ?: ""
        }.onSuccess { raw ->
            when (val r = Importer.importOrNull(raw)) {
                null -> toast("无法识别的脚本格式")
                else -> {
                    pendingScript = r.script
                    toast("已导入「${r.script.name}」${r.note}")
                    findViewById<TextView>(R.id.tvScriptName).text =
                        "${r.script.name} · ${r.script.actions.size} 步"
                }
            }
        }.onFailure { toast("导入失败：${it.message}") }
    }

    private fun runPending() {
        val s = pendingScript ?: run { toast("请先导入脚本"); return }
        if (!AutoClickService.isEnabled(this)) {
            toast("请先开启无障碍服务")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("请先授予悬浮窗权限")
            return
        }
        RunnerService.start(this, ScriptCodec.encode(s))
        moveTaskToBack(true)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQ_IMPORT = 12
    }
}
