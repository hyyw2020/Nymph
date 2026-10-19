package dev.nymph.auto.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import dev.nymph.auto.NymphApp
import dev.nymph.auto.R
import dev.nymph.auto.core.importer.ScriptCodec
import dev.nymph.auto.core.log.RunLog
import dev.nymph.auto.core.model.Script
import dev.nymph.auto.core.runner.CapabilityMatrix
import dev.nymph.auto.core.runner.CapabilityTier
import dev.nymph.auto.core.runner.EnvironmentSnapshot
import dev.nymph.auto.core.runner.Preflight
import dev.nymph.auto.core.runner.dependencies
import dev.nymph.auto.engine.AccessibilityScreenshotSource
import dev.nymph.auto.engine.AutoClickService
import dev.nymph.auto.engine.CapabilityProbe
import dev.nymph.auto.engine.GestureEngine
import dev.nymph.auto.engine.NodeFinder
import dev.nymph.auto.engine.ScreenSource
import dev.nymph.auto.engine.VisionPipeline
import dev.nymph.auto.core.store.ScriptStore
import dev.nymph.auto.log.LogStore
import dev.nymph.auto.runner.ScriptRunner
import dev.nymph.auto.ui.BallPanel
import dev.nymph.auto.ui.FloatBall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import java.io.File

/**
 * 运行编排服务：状态机 + 悬浮球 + 通知栏控制。
 *
 * 录屏兼容性：全程无 MediaProjection；前台通知与悬浮窗均不与录屏会话交互。
 */
class RunnerService : Service() {

    enum class State { IDLE, RUNNING, PAUSED }

    companion object {
        const val ACTION_START = "dev.nymph.auto.action.START"
        const val ACTION_TOGGLE = "dev.nymph.auto.action.TOGGLE"
        const val ACTION_STOP = "dev.nymph.auto.action.STOP"
        const val EXTRA_SCRIPT_JSON = "script_json"
        const val EXTRA_SCRIPT_NAME = "script_name"
        const val PREFS = "nymphauto"

        /**
         * 按脚本名启动：脚本体经本机 ScriptStore 加载，不经 Intent 传输。
         *
         * 为什么不用 Intent extra 传整份脚本 JSON：含图片模板的脚本编码后
         * 常超 1MB，会触发 Android 12+ 的 Binder 事务上限
         * （TransactionTooLargeException）导致应用直接崩溃。
         */
        fun startByName(context: Context, name: String) {
            val intent = Intent(context, RunnerService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_SCRIPT_NAME, name)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var script: Script? = null
    private var runner: ScriptRunner? = null
    private var runnerJob: Job? = null
    private var state = State.IDLE
    private lateinit var wm: WindowManager
    private var ball: FloatBall? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var panel: BallPanel? = null
    private var panelParams: WindowManager.LayoutParams? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        RunLog.i("Runner", "服务已创建（SDK ${Build.VERSION.SDK_INT}）")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        RunLog.d("Runner", "onStartCommand action=${intent?.action}")
        when (intent?.action) {
            ACTION_START -> {
                val name = intent.getStringExtra(EXTRA_SCRIPT_NAME)
                val parsed = if (name != null) {
                    RunLog.i("Runner", "从脚本库加载「$name」")
                    ScriptStore(File(filesDir, "scripts")).load(name)
                } else {
                    // 回退通道：仅用于无图片模板的小脚本直传
                    intent.getStringExtra(EXTRA_SCRIPT_JSON)?.let { ScriptCodec.decode(it) }
                }
                if (parsed == null) {
                    RunLog.e("Runner", "脚本加载失败：name=$name（文件缺失或已损坏）")
                    toast("脚本加载失败")
                    stopAll()
                    return START_NOT_STICKY
                }
                script = parsed
                RunLog.i("Runner", "已加载脚本「${parsed.name}」${parsed.totalActionCount()} 步")
                showBall()
                toast("已就绪：${parsed.name}，点悬浮球展开控制面板")
            }
            ACTION_TOGGLE -> toggle()
            ACTION_STOP -> {
                stopAll()
                return START_NOT_STICKY
            }
        }
        refreshForeground()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun toggle() {
        val s = script ?: run { toast("没有可执行的脚本"); return }
        when (state) {
            State.IDLE -> {
                val svc = AutoClickService.live()
                if (svc == null) {
                    toast("无障碍服务未开启，请先到系统设置开启")
                    return
                }
                val f = svc.frame()
                if (f == null) {
                    RunLog.e("Runner", "无法获取屏幕尺寸，已取消执行（请检查无障碍服务是否正常连接）")
                    toast("无法获取屏幕尺寸，请重新开关无障碍服务")
                    return
                }
                // ---- 能力矩阵（裁定阶段 0）：先定档，档位决定能跑成什么样 ----
                val nodeFinder = NodeFinder()
                val screenSource: ScreenSource = AccessibilityScreenshotSource(svc)
                val cap = CapabilityProbe.snapshot(this, screenSource, nodeFinder)
                val tier = CapabilityMatrix.tierOf(cap)
                panel?.setTier(CapabilityMatrix.describe(tier))
                RunLog.i("Runner", "能力矩阵定档：${CapabilityMatrix.describe(tier)}")
                if (tier == CapabilityTier.UNAVAILABLE) {
                    // AAPM 开启或无无障碍：诚实告知，不做任何绕过（裁定：架构不可用）
                    val why = if (cap.aapmEnabled) {
                        "高级保护模式（AAPM）已开启，自动化工具无豁免，请关闭后重试"
                    } else {
                        "无障碍服务不可用"
                    }
                    RunLog.e("Runner", "能力矩阵判不可用：$why")
                    toast(why)
                    return
                }
                // ---- 预检（裁定阶段 3.1）：跑之前就知道缺什么，不匹配即拦截 ----
                val report = Preflight.check(
                    s,
                    EnvironmentSnapshot(
                        a11yOnline = cap.a11yOnline,
                        screenshotSupported = cap.screenshotSupported,
                        screenWidth = f.width,
                        screenHeight = f.height,
                        screenRotation = f.rotation,
                        installedPackages = launchablePackages(s),
                        aapmEnabled = cap.aapmEnabled,
                    ),
                )
                if (!report.ok) {
                    RunLog.e("Runner", "预检拦截：${report.explain()}")
                    toast(report.explain())
                    return
                }
                RunLog.i("Runner", "开始执行「${s.name}」（屏幕 ${f.width}x${f.height}，档位 $tier）")
                val gesture = GestureEngine()
                val vision = VisionPipeline(screenSource, nodeFinder)
                val js = dev.nymph.auto.runner.InMemoryEngine() // 接入 QuickJS 后替换为 QuickJsEngine
                val r = ScriptRunner(gesture, vision, nodeFinder, js) { msg -> RunLog.i("Script", msg) }
                // 失败恢复：点击类未命中轮询重试 2s（而非秒跳）；失败现场截图存 filesDir/debug
                r.retryWindowMs = 2000
                r.debugDumpDir = File(filesDir, "debug")
                r.capabilityTier = tier
                // 等待浮层（裁定阶段 3.5）：主界面只显示"正在等待 X Ns / Ms"
                r.onWaitStatus = { st -> panel?.setWait(st) }
                // 四类归因（裁定阶段 4）：按类给出对应动作，并定位到失败步
                r.onFail = { reason, msg, step ->
                    val where = if (step > 0) "第 $step 步 · " else ""
                    RunLog.e("Script", "[${reason.label}] $where$msg")
                    toast("$where${reason.label}：${reason.action}")
                }
                r.onAbnormal = { msg ->
                    RunLog.e("Script", msg)
                    toast(msg)
                }
                runner = r
                state = State.RUNNING
                runnerJob = scope.launch {
                    val ok = try {
                        r.run(s)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ScriptRunner.StopScript) {
                        RunLog.i("Script", "脚本被停止动作终止")
                        false
                    } catch (e: Exception) {
                        RunLog.e("Script", "执行异常：${e.message ?: e.javaClass.simpleName}")
                        toast("执行异常：${e.message}")
                        false
                    }
                    runner = null
                    runnerJob = null
                    state = State.IDLE
                    panel?.setWait(null)
                    RunLog.i("Runner", if (ok) "脚本执行完毕" else "脚本执行结束（未跑完）")
                    if (ok) toast("脚本执行完毕")
                    updateBall()
                    refreshForeground()
                }
            }
            State.RUNNING -> {
                runner?.paused?.value = true
                state = State.PAUSED
                RunLog.i("Runner", "已暂停")
            }
            State.PAUSED -> {
                runner?.paused?.value = false
                state = State.RUNNING
                RunLog.i("Runner", "已继续")
            }
        }
        vibrate(30L)
        updateBall()
        refreshForeground()
    }

    /**
     * 目标应用可启动性探测（包可见性过滤后仍准确：OPEN_APP 只需要能启动）。
     * 不可启动的包名（未安装/不可见）会在预检里被拦下并说明。
     */
    private fun launchablePackages(s: Script): Set<String> = runCatching {
        val pm = packageManager
        s.dependencies().packages.filter { pm.getLaunchIntentForPackage(it) != null }.toSet()
    }.getOrDefault(emptySet())

    // ------------------------------------------------------------ 前台通知

    private fun refreshForeground() {
        val open = PendingIntent.getActivity(
            this, 1,
            Intent(this, dev.nymph.auto.ui.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val toggle = PendingIntent.getService(
            this, 2,
            Intent(this, RunnerService::class.java).setAction(ACTION_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 3,
            Intent(this, RunnerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val s = script
        val text = when {
            state == State.RUNNING -> "执行中：${s?.name ?: ""}"
            state == State.PAUSED -> "已暂停：${s?.name ?: ""}"
            s != null -> "已就绪：${s.name} · 点悬浮球开始"
            else -> "NymphAuto"
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, NymphApp.CHANNEL_STATUS)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val n = builder
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("NymphAuto")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, if (state == State.RUNNING) "暂停" else "继续", toggle).build())
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, n)
        }
    }

    // ------------------------------------------------------------ 悬浮球 + 控制面板

    private fun showBall() {
        if (ball != null) return
        if (!Settings.canDrawOverlays(this)) {
            RunLog.e("Runner", "悬浮窗权限缺失，无法创建悬浮球")
            toast("缺少悬浮窗权限")
            return
        }
        RunLog.d("Runner", "创建悬浮球")
        val v = FloatBall(this)
        val p = WindowManager.LayoutParams().apply {
            type = overlayType()
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            width = dp(52)
            height = dp(52)
            gravity = Gravity.TOP or Gravity.START
            x = (resources.displayMetrics.widthPixels - dp(72)).coerceAtLeast(0)
            y = resources.displayMetrics.heightPixels / 3
        }
        attachBallTouch(v, p)
        runCatching { wm.addView(v, p) }.onFailure {
            RunLog.e("Runner", "悬浮球添加失败：${it.javaClass.simpleName}: ${it.message}")
            toast("悬浮窗创建失败")
            return
        }
        ball = v
        ballParams = p
        RunLog.i("Runner", "悬浮球已显示，点击展开控制面板")

        // 控制面板（默认隐藏，点球展开）
        val panel = BallPanel(this).apply {
            onToggle = { toggle() }
            onStop = { stopAll() }
            onCollapse = { hidePanel() }
            visibility = View.GONE
        }
        val pp = WindowManager.LayoutParams().apply {
            type = overlayType()
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            width = dp(112)
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.TOP or Gravity.START
        }
        runCatching { wm.addView(panel, pp) }.onFailure {
            runCatching { wm.removeView(v) }
            ball = null; ballParams = null
            toast("控制面板创建失败")
            return
        }
        this.panel = panel
        this.panelParams = pp
        layoutPanel(p.x, p.y)
        updateBall()
    }

    /** 面板贴在球下方（贴底则上方），并做边界收敛。 */
    private fun layoutPanel(ballX: Int, ballY: Int) {
        val p = panelParams ?: return
        val v = panel ?: return
        val dm = resources.displayMetrics
        // 高度含能力档位行与等待浮层行（5 行）
        val panelH = dp(200)
        p.x = ballX.coerceIn(0, (dm.widthPixels - p.width).coerceAtLeast(0))
        p.y = if (ballY + dp(56) + panelH <= dm.heightPixels) ballY + dp(56)
        else (ballY - panelH - dp(8)).coerceAtLeast(0)
        runCatching { wm.updateViewLayout(v, p) }
    }

    private fun hidePanel() {
        panel?.visibility = View.GONE
    }

    private fun togglePanel() {
        val p = panel ?: return
        p.visibility = if (p.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (p.visibility == View.VISIBLE) layoutPanel(ballParams?.x ?: 0, ballParams?.y ?: 0)
    }

    private fun attachBallTouch(v: FloatBall, p: WindowManager.LayoutParams) {
        var downRawX = 0f
        var downRawY = 0f
        var offX = 0f
        var offY = 0f
        var moved = false
        var longPressed = false
        val longPressRunnable = Runnable {
            longPressed = true
            vibrate(60L)
            RunLog.i("Runner", "长按悬浮球：停止并关闭")
            toast("已停止")
            stopAll()
        }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    offX = p.x - e.rawX
                    offY = p.y - e.rawY
                    moved = false
                    longPressed = false
                    v.postDelayed(longPressRunnable, 700L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - downRawX) > dp(8) || abs(e.rawY - downRawY) > dp(8)) {
                        moved = true
                        v.removeCallbacks(longPressRunnable)
                        p.x = (e.rawX + offX).toInt()
                        p.y = (e.rawY + offY).toInt()
                        runCatching { wm.updateViewLayout(v, p) }
                        layoutPanel(p.x, p.y)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed) togglePanel()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private fun updateBall() {
        ball?.setState(state)
        panel?.setState(state)
    }

    private fun stopAll() {
        RunLog.i("Runner", "停止运行并关闭悬浮球")
        runnerJob?.cancel()
        runnerJob = null
        runner = null
        state = State.IDLE
        panel?.let { runCatching { wm.removeView(it) } }
        panel = null
        panelParams = null
        ball?.let { v ->
            runCatching { wm.removeView(v) }
            ball = null
            ballParams = null
        }
        stopForegroundCompat()
        stopSelf()
    }

    /**
     * 停止前台服务的兼容写法：API 33+ 用 remove 语义，旧版用 boolean 重载
     * （避免 stopForeground(int) 在旧系统上 NoSuchMethodError）。
     */
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 33) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    @Suppress("DEPRECATION")
    private fun vibrate(ms: Long) {
        runCatching {
            val vb = if (Build.VERSION.SDK_INT >= 31) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                vb.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                vb.vibrate(ms)
            }
        }
    }

    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }
}
