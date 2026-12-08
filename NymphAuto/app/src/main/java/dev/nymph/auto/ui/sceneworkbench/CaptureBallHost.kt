// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui.sceneworkbench

import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import dev.nymph.auto.core.editor.OverlayBounds
import dev.nymph.auto.core.log.RunLog
import dev.nymph.auto.ui.OverlayWindowMetrics
import kotlin.math.abs

/**
 * 抓帧悬浮球的窗口宿主（v3.4.0）：负责把 [CaptureBallView] 挂到 `TYPE_APPLICATION_OVERLAY`
 * 窗口上，支持拖动、边界收敛、横竖屏重排。
 *
 * 生命周期契约（与「在 APK 外截图」直接相关）：
 * - 由 [SceneWorkbenchActivity] 在 `onCreate` 装配、`onDestroy` 释放；
 * - **`onStop` 不释放**——用户切到目标应用时工作台进入后台，球必须继续浮在目标应用上，
 *   否则又回到「只能在 APK 内截图」的老问题；
 * - 点击球时若工作台不在前台，`SceneCaptureManager` 会把帧暂存，回到工作台自动应用。
 *
 * 权限缺失（未授予 SYSTEM_ALERT_WINDOW）时 [show] 返回 false 并记录原因，由 UI 引导授权，
 * 绝不抛异常、绝不静默失败。
 */
class CaptureBallHost(private val context: Context) {

    private val wm: WindowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var view: CaptureBallView? = null
    private var params: WindowManager.LayoutParams? = null
    private var onCapture: (() -> Unit)? = null

    /** 是否已显示（供 UI 同步开关态）。 */
    val isShowing: Boolean get() = view != null

    /** 悬浮窗权限是否已授予。 */
    fun canOverlay(): Boolean = Settings.canDrawOverlays(context)

    /**
     * 显示抓帧球。返回 false 表示权限缺失或添加失败（[lastError] 给出原因）。
     * 重复调用幂等。
     */
    fun show(onCapture: () -> Unit): Boolean {
        this.onCapture = onCapture
        if (view != null) return true
        if (!canOverlay()) {
            lastError = "缺少悬浮窗权限，无法显示抓帧球。请在系统设置中授予「显示在其他应用上层」后重试。"
            RunLog.w("CaptureBall", lastError)
            return false
        }
        val size = OverlayWindowMetrics.screenSize(wm)
        val ballPx = dp(48)
        val v = CaptureBallView(context).apply {
            this.onTap = { this@CaptureBallHost.onCapture?.invoke() }
        }
        val p = WindowManager.LayoutParams().apply {
            type = overlayType()
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            width = ballPx
            height = ballPx
            gravity = Gravity.TOP or Gravity.START
            val (cx, cy) = OverlayBounds.clamp(
                size.width - dp(64), size.height / 2 - ballPx / 2,
                ballPx, ballPx, size,
            )
            x = cx
            y = cy
        }
        attachTouch(v, p)
        val ok = runCatching { wm.addView(v, p) }.onFailure {
            lastError = "抓帧球添加失败：${it.javaClass.simpleName}: ${it.message}"
            RunLog.e("CaptureBall", lastError)
        }.isSuccess
        if (!ok) return false
        view = v
        params = p
        lastError = ""
        RunLog.i("CaptureBall", "抓帧球已显示（${p.x},${p.y}）")
        return true
    }

    /** 隐藏并移除抓帧球。幂等。 */
    fun hide() {
        view?.let { v ->
            v.onTap = null
            runCatching { wm.removeView(v) }.onFailure {
                RunLog.w("CaptureBall", "移除抓帧球失败：${it.message}")
            }
        }
        view = null
        params = null
        onCapture = null
    }

    /** 横竖屏切换后把球重新收敛回可视区（Activity 不重建，需显式重排）。 */
    fun onConfigurationChanged(newConfig: Configuration) {
        val v = view ?: return
        val p = params ?: return
        val size = OverlayWindowMetrics.screenSize(wm)
        val (cx, cy) = OverlayBounds.clamp(p.x, p.y, p.width, p.height, size)
        p.width = dp(48)
        p.height = dp(48)
        p.x = cx
        p.y = cy
        runCatching { wm.updateViewLayout(v, p) }.onFailure {
            RunLog.w("CaptureBall", "旋转重排失败：${it.message}")
        }
    }

    /** 最近一次显示失败原因（UI 兜底展示）。 */
    var lastError: String = ""
        private set

    private fun overlayType(): Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun attachTouch(v: CaptureBallView, p: WindowManager.LayoutParams) {
        var downRawX = 0f
        var downRawY = 0f
        var offX = 0f
        var offY = 0f
        var moved = false
        var downAt = 0L
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    offX = p.x - e.rawX
                    offY = p.y - e.rawY
                    moved = false
                    downAt = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - downRawX) > dp(8) || abs(e.rawY - downRawY) > dp(8)) {
                        moved = true
                    }
                    if (moved) {
                        val size = OverlayWindowMetrics.screenSize(wm)
                        val (cx, cy) = OverlayBounds.clamp(
                            (e.rawX + offX).toInt(), (e.rawY + offY).toInt(),
                            p.width, p.height, size,
                        )
                        p.x = cx
                        p.y = cy
                        runCatching { wm.updateViewLayout(v, p) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    // 未拖动且按下时长合理才判为点击，避免拖动收尾误触抓帧。
                    if (!moved && System.currentTimeMillis() - downAt < 600L) {
                        v.performClick()
                        v.onTap?.invoke()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
