package dev.nymph.auto.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import dev.nymph.auto.R
import dev.nymph.auto.core.importer.Importer
import dev.nymph.auto.core.log.RunLog
import dev.nymph.auto.core.model.Script
import dev.nymph.auto.core.store.ScriptStore
import dev.nymph.auto.engine.AutoClickService
import dev.nymph.auto.log.LogStore
import dev.nymph.auto.service.RunnerService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 主界面：权限引导 + 脚本导入（自动入库）+ 脚本库列表 + 运行入口 + 日志入口。
 *
 * 持久化：导入的脚本经 [ScriptStore] 写入本机 filesDir/scripts/，
 * 下次打开 App 直接在列表中选择运行，无需重新导入。
 */
class MainActivity : Activity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvScriptName: TextView
    private lateinit var lvScripts: ListView
    private lateinit var tvEmpty: TextView

    private val store by lazy { ScriptStore(File(filesDir, "scripts")) }
    private var items: List<ScriptStore.Item> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        tvStatus = findViewById(R.id.tvStatus)
        tvScriptName = findViewById(R.id.tvScriptName)
        lvScripts = findViewById(R.id.lvScripts)
        tvEmpty = findViewById(R.id.tvScriptEmpty)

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
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_IMPORT)
        }
        findViewById<Button>(R.id.btnLog).setOnClickListener {
            startActivity(Intent(this, LogActivity::class.java))
        }
        checkLastCrash()
        refreshStatus()
    }

    /** 上次运行有未捕获崩溃 → 弹窗提示查看堆栈（日志不再是「废纸」）。 */
    private fun checkLastCrash() {
        if (!LogStore.hasCrash()) return
        AlertDialog.Builder(this)
            .setTitle("检测到上次崩溃")
            .setMessage("应用上次运行时发生了未捕获异常，完整堆栈已记录到本地日志。是否现在查看？")
            .setPositiveButton("查看日志") { _, _ ->
                startActivity(Intent(this, LogActivity::class.java))
            }
            .setNegativeButton("忽略") { _, _ -> LogStore.clearCrash() }
            .setCancelable(true)
            .show()
    }

    override fun onResume() {
        super.onResume()
        refreshScripts()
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

    private fun refreshScripts() {
        items = store.list()
        val adapter = object : ArrayAdapter<ScriptStore.Item>(this, R.layout.item_script, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = convertView ?: LayoutInflater.from(context)
                    .inflate(R.layout.item_script, parent, false)
                val item = items[position]
                val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                    .format(Date(item.savedAt))
                v.findViewById<TextView>(R.id.tvItemName).text = item.name
                v.findViewById<TextView>(R.id.tvItemMeta).text =
                    "${item.steps} 步 · 保存于 $time\n依赖：${item.deps.oneLine()}"
                v.findViewById<Button>(R.id.btnItemRun).setOnClickListener { runScript(item) }
                v.findViewById<Button>(R.id.btnItemDelete).setOnClickListener {
                    if (store.delete(item.name)) {
                        RunLog.i("Store", "删除脚本「${item.name}」")
                        toast("已删除「${item.name}」")
                        refreshScripts()
                    }
                }
                return v
            }
        }
        lvScripts.adapter = adapter
        tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        tvScriptName.text = if (items.isEmpty()) "尚未导入脚本" else "脚本库：${items.size} 个"
    }

    @Deprecated("SAF 回调用法保留")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK || data?.data == null) return
        runCatching {
            val bytes = contentResolver.openInputStream(data.data!!)?.use { it.readBytes() }
            bytes?.toString(Charsets.UTF_8) ?: ""
        }.onSuccess { raw ->
            val (res, fail) = Importer.import(raw, Script.SCHEMA_VERSION)
            if (res == null) {
                val reason = fail?.reason ?: "未知原因"
                RunLog.w("Import", "导入失败：$reason")
                toast("导入失败：$reason")
                return@onSuccess
            }
            val s = res.script
            runCatching { store.save(s) }
                .onSuccess {
                    RunLog.i("Import", "导入成功「${s.name}」${s.totalActionCount()} 步${res.note}")
                    toast("已导入并保存「${s.name}」${res.note}")
                }
                .onFailure {
                    RunLog.e("Import", "保存脚本失败：${it.message}")
                    toast("已导入「${s.name}」但保存失败：${it.message}")
                }
            refreshScripts()
        }.onFailure { e ->
            RunLog.e("Import", "读取文件失败：${e.message ?: e.javaClass.simpleName}")
            toast("读取文件失败：${e.message}")
        }
    }

    private fun runScript(item: ScriptStore.Item) {
        val s = store.load(item.name) ?: run {
            RunLog.e("Store", "读取脚本失败：${item.name}")
            toast("脚本读取失败（文件可能已损坏）")
            refreshScripts()
            return
        }
        startRun(s)
    }

    private fun startRun(s: Script) {
        if (!AutoClickService.isEnabled(this)) {
            toast("请先开启无障碍服务")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("请先授予悬浮窗权限")
            return
        }
        // 脚本先入库，服务端按名从本机加载（大脚本走 Intent 会触发 Binder 事务上限而崩溃）
        runCatching { store.save(s) }
            .onFailure { RunLog.w("Store", "重新入库失败：${it.message}") }
        RunLog.i("Main", "启动运行服务：「${s.name}」")
        runCatching { RunnerService.startByName(this, s.name) }
            .onFailure { e ->
                RunLog.e("Main", "启动服务失败：${e.javaClass.simpleName}: ${e.message}")
                toast("启动运行服务失败：${e.javaClass.simpleName}")
            }
        moveTaskToBack(true)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQ_IMPORT = 12
    }
}
