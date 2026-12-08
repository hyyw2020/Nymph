// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui.sceneworkbench

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import dev.nymph.auto.ui.OverlayTheme
import kotlin.math.min

/**
 * 建档抓帧球（v3.4.0 恢复）：独立于运行球的悬浮控件，只服务场景建档抓帧。
 *
 * 语义单一：点击只触发 [onTap]（抓当前前台帧，走无障碍取屏链），
 * 不参与脚本启停、不展开任何控制面板、不持有运行状态。与 [dev.nymph.auto.ui.FloatBall]
 * 在进程内并存但互不引用——运行球仍按「点击启停、长按出面板」工作。
 *
 * 为什么必须恢复它：工作台页面内的抓帧按钮只能在 APK 前台抓到自己；要抓目标应用画面，
 * 悬浮球必须浮在目标应用之上。这是「在 APK 外截图」的唯一可行形态，与「删除悬浮编辑面板」
 * 不冲突——本类不承载任何编辑 UI。
 *
 * 视觉：深色底 + 强调绿描边环 + 取景框图标，与运行球（灰/状态色实心）一眼可分。
 */
class CaptureBallView(context: Context) : View(context) {

    /** 点击抓帧回调；由 [CaptureBallHost] 绑定。 */
    var onTap: (() -> Unit)? = null

    private val density = resources.displayMetrics.density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = OverlayTheme.PANEL_DARK
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = OverlayTheme.ACCENT
    }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = 0xFFFFFFFF.toInt()
    }
    private val lensPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = OverlayTheme.ACCENT
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - 2f * density
        if (r <= 0f) return
        canvas.drawCircle(cx, cy, r, fillPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)
        val hw = r * 0.44f
        val hh = r * 0.34f
        // 取景框：白色描边圆角矩形，中心强调色镜头点。
        canvas.drawRoundRect(cx - hw, cy - hh, cx + hw, cy + hh, 3f * density, 3f * density, bodyPaint)
        canvas.drawCircle(cx, cy, r * 0.15f, lensPaint)
        // 取景框顶部小凸起（相机快门），强化相机识别。
        canvas.drawRoundRect(
            cx - r * 0.16f, cy - hh - r * 0.12f, cx + r * 0.16f, cy - hh + r * 0.02f,
            1.5f * density, 1.5f * density, bodyPaint,
        )
    }
}
