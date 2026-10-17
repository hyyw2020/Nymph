package com.pureclick.app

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
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import kotlin.math.abs

class RunnerService : Service() {

    enum class State { IDLE, RUNNING, PAUSED }

    companion object {
        const val ACTION_START = "com.pureclick.app.action.START"
        const val ACTION_PICK = "com.pureclick.app.action.PICK"
        const val ACTION_TOGGLE = "com.pureclick.app.action.TOGGLE"
        const val ACTION_STOP = "com.pureclick.app.action.STOP"
        const val EXTRA_SCRIPT_JSON = "script_json"
        const val PREFS = "pureclick"
        const val KEY_PENDING_PICK = "pending_pick"

        fun start(context: Context, scriptJson: String) {
            val intent = Intent(context, RunnerService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_SCRIPT_JSON, scriptJson)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun pick(context: Context) {
            val intent = Intent(context, RunnerService::class.java).setAction(ACTION_PICK)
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
    private var ball: BallView? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var pickRoot: View? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val raw = intent.getStringExtra(EXTRA_SCRIPT_JSON)
                val parsed = raw?.let { ScriptCodec.decode(it) }
                if (parsed == null) {
                    toast("脚本解析失败")
                    stopAll()
                    return START_NOT_STICKY
                }
                script = parsed
                showBall()
                toast("已就绪：" + parsed.name + "，点悬浮球开始")
            }
            ACTION_PICK -> showPick()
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
        val s = script
        if (s == null) {
            toast("没有可执行的脚本")
            return
        }
        when (state) {
            State.IDLE -> {
                val svc = AutoClickService.instance
                val eng = AutoClickService.engine
                if (svc == null || eng == null) {
                    toast("无障碍服务未开启，请先到系统设置开启")
                    return
                }
                val r = ScriptRunner(this, svc, eng)
                r.onAbnormal = { msg -> toast(msg) }
                runner = r
                state = State.RUNNING
                runnerJob = scope.launch {
                    val ok = try {
                        r.run(s)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        toast("执行异常：" + e.message)
                        false
                    }
                    runner = null
                    runnerJob = null
                    state = State.IDLE
                    if (ok) toast("脚本执行完毕")
                    updateBall()
                    refreshForeground()
                }
            }
            State.RUNNING -> {
                runner?.paused?.value = true
                state = State.PAUSED
            }
            State.PAUSED -> {
                runner?.paused?.value = false
                state = State.RUNNING
            }
        }
        vibrate(30L)
        updateBall()
        refreshForeground()
    }

    private fun refreshForeground() {
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val toggle = PendingIntent.getService(
            this, 2,
            Intent(this, RunnerService::class.java).setAction(ACTION_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 3,
            Intent(this, RunnerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val s = script
        val text = when {
            pickRoot != null -> "拾取坐标模式"
            state == State.RUNNING -> "执行中：" + (s?.name ?: "")
            state == State.PAUSED -> "已暂停：" + (s?.name ?: "")
            s != null -> "已就绪：" + s.name + " · 点悬浮球开始"
            else -> "纯点点击器"
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, App.CHANNEL_STATUS)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val n = builder
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("纯点点击器")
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

    private fun showBall() {
        if (ball != null) {
            updateBall()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("缺少悬浮窗权限")
            return
        }
        val frame = FrameProvider.current(this)
        val sw = frame?.width ?: resources.displayMetrics.widthPixels
        val sh = frame?.height ?: resources.displayMetrics.heightPixels
        val v = BallView(this)
        val p = WindowManager.LayoutParams().apply {
            type = overlayType()
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            width = dp(52)
            height = dp(52)
            gravity = Gravity.TOP or Gravity.START
            x = (sw - dp(72)).coerceAtLeast(0)
            y = (sh / 3).coerceAtLeast(0)
        }
        attachBallTouch(v, p)
        try {
            wm.addView(v, p)
        } catch (e: Exception) {
            toast("悬浮窗创建失败")
            return
        }
        ball = v
        ballParams = p
        updateBall()
    }

    private fun attachBallTouch(v: BallView, p: WindowManager.LayoutParams) {
        var downRawX = 0f
        var downRawY = 0f
        var offX = 0f
        var offY = 0f
        var moved = false
        var longPressed = false
        val longPressRunnable = Runnable {
            longPressed = true
            vibrate(60L)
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
                        try {
                            wm.updateViewLayout(v, p)
                        } catch (e2: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed) {
                        toggle()
                    } else if (moved) {
                        snapBallToEdge(v, p)
                    }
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

    private fun snapBallToEdge(v: BallView, p: WindowManager.LayoutParams) {
        val frame = FrameProvider.current(this) ?: return
        p.x = if (p.x + p.width / 2 < frame.width / 2) 0 else (frame.width - p.width).coerceAtLeast(0)
        try {
            wm.updateViewLayout(v, p)
        } catch (e: Exception) {
        }
    }

    private fun updateBall() {
        val v = ball ?: return
        val p = ballParams ?: return
        val size = if (state == State.RUNNING) dp(36) else dp(52)
        if (p.width != size) {
            p.width = size
            p.height = size
            try {
                wm.updateViewLayout(v, p)
            } catch (e: Exception) {
            }
        }
        v.setState(state)
    }

    private fun removeBall() {
        val v = ball
        ball = null
        ballParams = null
        if (v != null) {
            try {
                wm.removeView(v)
            } catch (e: Exception) {
            }
        }
    }

    private fun showPick() {
        if (pickRoot != null) return
        if (!Settings.canDrawOverlays(this)) {
            toast("缺少悬浮窗权限")
            stopAll()
            return
        }
        val frame = FrameProvider.current(this)
        if (frame == null) {
            toast("无法获取屏幕尺寸")
            stopAll()
            return
        }
        val root = FrameLayout(this)
        val pick = PickView(this, frame)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(20))
        }
        val done = Button(this).apply {
            text = "完成"
            textSize = 15f
            setTextColor(0xFF0F1115.toInt())
            setBackgroundResource(R.drawable.bg_btn_primary)
            setOnClickListener { finishPick(pick) }
        }
        val cancel = Button(this).apply {
            text = "取消"
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundResource(R.drawable.bg_btn_danger)
            setOnClickListener { stopAll() }
        }
        bar.addView(done, LinearLayout.LayoutParams(dp(130), dp(48)).apply { marginEnd = dp(10) })
        bar.addView(cancel, LinearLayout.LayoutParams(dp(130), dp(48)).apply { marginStart = dp(10) })
        root.addView(
            pick,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        root.addView(
            bar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        try {
            wm.addView(root, p)
        } catch (e: Exception) {
            toast("拾取层创建失败")
            stopAll()
            return
        }
        pickRoot = root
        refreshForeground()
    }

    private fun finishPick(pick: PickView) {
        val pts = pick.pointsPct()
        if (pts.isEmpty()) {
            toast("尚未拾取任何点")
            return
        }
        val arr = JSONArray()
        for (pt in pts) {
            arr.put(JSONArray().put(pt.first).put(pt.second))
        }
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_PICK, arr.toString())
            .apply()
        toast("已拾取 " + pts.size + " 个点，返回应用查看")
        stopAll()
    }

    private fun removePick() {
        val v = pickRoot
        pickRoot = null
        if (v != null) {
            try {
                wm.removeView(v)
            } catch (e: Exception) {
            }
        }
    }

    private fun stopAll() {
        runnerJob?.cancel()
        runnerJob = null
        runner = null
        state = State.IDLE
        removePick()
        removeBall()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun vibrate(ms: Long) {
        try {
            val vb = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                vb.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vb.vibrate(ms)
            }
        } catch (e: Exception) {
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
