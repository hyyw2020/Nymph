package com.pureclick.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.MotionEvent
import android.view.View
import java.util.Locale

class PickView(context: Context, private val frame: FrameProvider.Frame) : View(context) {

    private val density = resources.displayMetrics.density
    private val points = mutableListOf<Pair<Double, Double>>()
    private var crossX = -1f
    private var crossY = -1f

    private val scrimPaint = Paint().apply { color = Color.argb(70, 0, 0, 0) }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF4ADE80.toInt()
        strokeWidth = 1.5f * density
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFBBF24.toInt()
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * density
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }

    fun pointsPct(): List<Pair<Double, Double>> = points.toList()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                crossX = event.x
                crossY = event.y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                crossX = event.x
                crossY = event.y
                if (frame.width > 0 && frame.height > 0) {
                    val px = (event.x / frame.width * 100.0).coerceIn(0.0, 100.0)
                    val py = (event.y / frame.height * 100.0).coerceIn(0.0, 100.0)
                    points.add(px to py)
                    vibrate(20L)
                }
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        for (p in points) {
            val x = (p.first / 100.0 * frame.width).toFloat()
            val y = (p.second / 100.0 * frame.height).toFloat()
            canvas.drawCircle(x, y, 4f * density, dotPaint)
        }
        if (crossX >= 0f) {
            canvas.drawLine(0f, crossY, width.toFloat(), crossY, linePaint)
            canvas.drawLine(crossX, 0f, crossX, height.toFloat(), linePaint)
            canvas.drawCircle(crossX, crossY, 10f * density, linePaint)
        }
        val msg = if (points.isEmpty()) {
            "拖动准星到目标位置，松手拾取"
        } else {
            String.format(Locale.US, "已拾取 %d 个点，继续拖动可多选", points.size)
        }
        canvas.drawText(msg, 20f * density, 44f * density, textPaint)
    }

    private fun vibrate(ms: Long) {
        try {
            val vb = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                vb.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vb.vibrate(ms)
            }
        } catch (e: Exception) {
        }
    }
}
