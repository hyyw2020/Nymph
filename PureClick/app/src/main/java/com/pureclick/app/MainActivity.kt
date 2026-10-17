package com.pureclick.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.util.Locale

class MainActivity : Activity() {

    companion object {
        private const val REQ_EXPORT = 11
        private const val REQ_IMPORT = 12
    }

    private val points = mutableListOf<Pair<Double, Double>>()
    private var exportScript: Script? = null

    private lateinit var tvA11y: TextView
    private lateinit var tvOverlay: TextView
    private lateinit var tvNotif: TextView
    private lateinit var tvBattery: TextView
    private lateinit var spType: Spinner
    private lateinit var tvPoints: TextView
    private lateinit var etInterval: EditText
    private lateinit var etHold: EditText
    private lateinit var etRepeat: EditText
    private lateinit var etRandom: EditText
    private lateinit var etJitter: EditText
    private lateinit var etScriptName: EditText
    private lateinit var llScripts: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        wireButtons()
        setupSpinner()
        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        consumePickResult()
        refreshScriptList()
        updatePointsText()
    }

    private fun bindViews() {
        tvA11y = findViewById(R.id.tvA11y)
        tvOverlay = findViewById(R.id.tvOverlay)
        tvNotif = findViewById(R.id.tvNotif)
        tvBattery = findViewById(R.id.tvBattery)
        spType = findViewById(R.id.spType)
        tvPoints = findViewById(R.id.tvPoints)
        etInterval = findViewById(R.id.etInterval)
        etHold = findViewById(R.id.etHold)
        etRepeat = findViewById(R.id.etRepeat)
        etRandom = findViewById(R.id.etRandom)
        etJitter = findViewById(R.id.etJitter)
        etScriptName = findViewById(R.id.etScriptName)
        llScripts = findViewById(R.id.llScripts)
    }

    private fun wireButtons() {
        findViewById<Button>(R.id.btnA11y).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btnOverlay).setOnClickListener {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + packageName)
                )
            )
        }
        findViewById<Button>(R.id.btnBattery).setOnClickListener {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + packageName)
                    )
                )
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        findViewById<Button>(R.id.btnPick).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                toast("请先授予悬浮窗权限")
                return@setOnClickListener
            }
            RunnerService.pick(this)
            moveTaskToBack(true)
        }
        findViewById<Button>(R.id.btnClearPoints).setOnClickListener {
            points.clear()
            updatePointsText()
        }
        findViewById<Button>(R.id.btnSaveScript).setOnClickListener {
            val script = buildScript() ?: return@setOnClickListener
            ScriptStore.save(this, script)
            toast("已保存脚本「" + script.name + "」")
            refreshScriptList()
        }
        findViewById<Button>(R.id.btnExport).setOnClickListener {
            val script = buildScript() ?: return@setOnClickListener
            exportScript = script
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            intent.addCategory(Intent.CATEGORY_OPENABLE)
            intent.type = "application/json"
            intent.putExtra(Intent.EXTRA_TITLE, ScriptStore.safeName(script.name) + ".json")
            startActivityForResult(intent, REQ_EXPORT)
        }
        findViewById<Button>(R.id.btnImport).setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            intent.addCategory(Intent.CATEGORY_OPENABLE)
            intent.type = "*/*"
            startActivityForResult(intent, REQ_IMPORT)
        }
        findViewById<Button>(R.id.btnStart).setOnClickListener {
            if (!AutoClickService.isEnabled(this)) {
                toast("请先开启无障碍服务")
                return@setOnClickListener
            }
            if (!Settings.canDrawOverlays(this)) {
                toast("请先授予悬浮窗权限")
                return@setOnClickListener
            }
            val script = buildScript() ?: return@setOnClickListener
            RunnerService.start(this, ScriptCodec.encode(script))
            moveTaskToBack(true)
        }
    }

    private fun setupSpinner() {
        val types = resources.getStringArray(R.array.gesture_types)
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, types.toList())
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spType.adapter = adapter
        spType.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == 3 && etHold.text.toString() == "40") {
                    etHold.setText("700")
                } else if (position != 3 && etHold.text.toString() == "700") {
                    etHold.setText("40")
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
            }
        }
    }

    private fun refreshStatus() {
        val a11y = AutoClickService.isEnabled(this)
        setStatus(tvA11y, a11y, if (a11y) "已开启" else "未开启")
        val overlay = Settings.canDrawOverlays(this)
        setStatus(tvOverlay, overlay, if (overlay) "已授权" else "未授权")
        val notif = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        setStatus(tvNotif, notif, if (notif) "已授权" else "未授权")
        val pm = getSystemService(PowerManager::class.java)
        val batt = pm?.isIgnoringBatteryOptimizations(packageName) ?: false
        setStatus(tvBattery, batt, if (batt) "已忽略" else "建议忽略")
    }

    private fun setStatus(tv: TextView, ok: Boolean, text: String) {
        tv.text = "● " + text
        tv.setTextColor(if (ok) 0xFF4ADE80.toInt() else 0xFFFBBF24.toInt())
    }

    private fun consumePickResult() {
        val prefs = getSharedPreferences(RunnerService.PREFS, MODE_PRIVATE)
        val raw = prefs.getString(RunnerService.KEY_PENDING_PICK, null) ?: return
        prefs.edit().remove(RunnerService.KEY_PENDING_PICK).apply()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val p = arr.getJSONArray(i)
                points.add(p.getDouble(0) to p.getDouble(1))
            }
            toast("已添加 " + arr.length() + " 个拾取点")
        } catch (e: Exception) {
        }
    }

    private fun updatePointsText() {
        if (points.isEmpty()) {
            tvPoints.text = "尚未拾取，点下方「拾取坐标」"
            return
        }
        val sb = StringBuilder()
        for (i in points.indices) {
            if (i > 0) sb.append('\n')
            sb.append(i + 1).append(". (")
                .append(String.format(Locale.US, "%.1f%%, %.1f%%", points[i].first, points[i].second))
                .append(')')
        }
        tvPoints.text = sb.toString()
    }

    private fun buildScript(): Script? {
        val frame = FrameProvider.current(this)
        if (frame == null) {
            toast("无法获取屏幕尺寸")
            return null
        }
        if (points.isEmpty()) {
            toast("请先拾取至少一个坐标点")
            return null
        }
        val interval = readLong(etInterval, 500L).coerceAtLeast(0L)
        val hold = readLong(etHold, 40L).coerceAtLeast(1L)
        val repeat = readLong(etRepeat, 0L).coerceAtLeast(0L).toInt()
        val random = readLong(etRandom, 0L).coerceAtLeast(0L)
        val jitter = readLong(etJitter, 0L).coerceAtLeast(0L).toInt()
        val typeIdx = spType.selectedItemPosition
        val actions = points.map { p ->
            when (typeIdx) {
                1 -> Action(
                    type = ActionType.MULTI_TAP, xPct = p.first, yPct = p.second,
                    durationMs = hold, gapMs = 80L, times = 2,
                    delayAfterMs = interval, randomAfterMs = random, jitterPx = jitter
                )
                2 -> Action(
                    type = ActionType.MULTI_TAP, xPct = p.first, yPct = p.second,
                    durationMs = hold, gapMs = 80L, times = 3,
                    delayAfterMs = interval, randomAfterMs = random, jitterPx = jitter
                )
                3 -> Action(
                    type = ActionType.LONG_PRESS, xPct = p.first, yPct = p.second,
                    durationMs = hold,
                    delayAfterMs = interval, randomAfterMs = random, jitterPx = jitter
                )
                else -> Action(
                    type = ActionType.TAP, xPct = p.first, yPct = p.second,
                    durationMs = hold,
                    delayAfterMs = interval, randomAfterMs = random, jitterPx = jitter
                )
            }
        }
        val name = etScriptName.text.toString().trim().ifEmpty { "快捷配置" }
        return Script(
            name = name,
            refWidth = frame.width,
            refHeight = frame.height,
            refRotation = frame.rotation,
            repeatCount = repeat,
            actions = actions
        )
    }

    private fun refreshScriptList() {
        llScripts.removeAllViews()
        val list = ScriptStore.list(this)
        if (list.isEmpty()) {
            val empty = TextView(this)
            empty.text = "暂无脚本"
            empty.textSize = 12f
            empty.setTextColor(0xFF6B7280.toInt())
            empty.setPadding(0, dp(6), 0, dp(6))
            llScripts.addView(empty)
            return
        }
        for (s in list) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(0, dp(6), 0, dp(6))

            val label = TextView(this)
            label.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            label.text = s.name + "\n" + s.actions.size + " 步 · " +
                (if (s.repeatCount == 0) "无限循环" else s.repeatCount.toString() + " 轮")
            label.textSize = 13f
            label.setTextColor(0xFFE5E7EB.toInt())

            val run = Button(this)
            run.text = "运行"
            run.textSize = 12f
            run.setAllCaps(false)
            run.setTextColor(0xFF0F1115.toInt())
            run.setBackgroundResource(R.drawable.bg_btn_primary)
            run.setPadding(dp(16), 0, dp(16), 0)
            run.minimumWidth = 0
            run.minWidth = 0
            run.minimumHeight = 0
            run.minHeight = 0
            run.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38))
            run.setOnClickListener {
                if (!AutoClickService.isEnabled(this)) {
                    toast("请先开启无障碍服务")
                    return@setOnClickListener
                }
                if (!Settings.canDrawOverlays(this)) {
                    toast("请先授予悬浮窗权限")
                    return@setOnClickListener
                }
                RunnerService.start(this, ScriptCodec.encode(s))
                moveTaskToBack(true)
            }

            val del = Button(this)
            del.text = "删"
            del.textSize = 12f
            del.setAllCaps(false)
            del.setTextColor(0xFFE5E7EB.toInt())
            del.setBackgroundResource(R.drawable.bg_btn)
            del.setPadding(dp(16), 0, dp(16), 0)
            del.minimumWidth = 0
            del.minWidth = 0
            del.minimumHeight = 0
            del.minHeight = 0
            val delLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38))
            delLp.marginStart = dp(8)
            del.layoutParams = delLp
            del.setOnClickListener {
                AlertDialog.Builder(this)
                    .setMessage("删除脚本「" + s.name + "」？")
                    .setPositiveButton("删除") { _, _ ->
                        ScriptStore.delete(this, s.name)
                        refreshScriptList()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }

            row.addView(label)
            row.addView(run)
            row.addView(del)
            llScripts.addView(row)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_EXPORT -> {
                val s = exportScript ?: return
                val uri = data.data ?: return
                try {
                    contentResolver.openOutputStream(uri)?.use { os ->
                        os.write(ScriptCodec.encode(s).toByteArray(Charsets.UTF_8))
                    }
                    toast("已导出 " + ScriptStore.safeName(s.name) + ".json")
                } catch (e: Exception) {
                    toast("导出失败：" + e.message)
                }
            }
            REQ_IMPORT -> {
                val uri = data.data ?: return
                try {
                    val raw = contentResolver.openInputStream(uri)?.use {
                        it.readBytes().toString(Charsets.UTF_8)
                    } ?: return
                    val result = ScriptImporter.import(raw)
                    if (result == null) {
                        toast("无法识别的脚本格式")
                        return
                    }
                    ScriptStore.save(this, result.script)
                    toast("已导入「" + result.script.name + "」" + result.note)
                    refreshScriptList()
                } catch (e: Exception) {
                    toast("导入失败：" + e.message)
                }
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun readLong(et: EditText, def: Long): Long {
        return et.text.toString().toLongOrNull() ?: def
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
