package com.pureclick.app

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager

object FrameProvider {

    class Frame(val width: Int, val height: Int, val rotation: Int)

    fun current(context: Context): Frame? {
        return try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return null
            val dm = DisplayMetrics()
            val rotation: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val display = try {
                    context.display
                } catch (e: Exception) {
                    null
                } ?: @Suppress("DEPRECATION") wm.defaultDisplay ?: return null
                @Suppress("DEPRECATION")
                display.getRealMetrics(dm)
                rotation = display.rotation
            } else {
                @Suppress("DEPRECATION")
                val display = wm.defaultDisplay ?: return null
                @Suppress("DEPRECATION")
                display.getRealMetrics(dm)
                rotation = display.rotation
            }
            val w = dm.widthPixels
            val h = dm.heightPixels
            if (w <= 0 || h <= 0) return null
            Frame(w, h, rotation)
        } catch (e: Exception) {
            null
        }
    }

    fun toPx(pct: Double, size: Int): Int {
        if (size <= 1) return 0
        return (pct / 100.0 * (size - 1)).toInt().coerceIn(0, size - 1)
    }
}
