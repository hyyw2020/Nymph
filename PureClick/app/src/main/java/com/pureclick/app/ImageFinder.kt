package com.pureclick.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlin.math.roundToInt
import kotlin.math.sqrt

object ImageFinder {

    fun decodeTemplate(base64: String): Bitmap? {
        return try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            if (bytes.isEmpty()) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            null
        }
    }

    fun match(
        screen: Bitmap,
        template: Bitmap,
        leftPct: Double, topPct: Double, rightPct: Double, bottomPct: Double,
        minSimilar: Int, refDpi: Double, curDensity: Double
    ): Boolean {
        val ratio = if (refDpi > 0.01) curDensity / refDpi else 1.0
        val scales = linkedSetOf(ratio, 1.0, ratio * 0.75, ratio * 1.25)
        for (s in scales) {
            if (s < 0.05 || s > 8.0) continue
            if (matchAtScale(screen, template, leftPct, topPct, rightPct, bottomPct, minSimilar, s)) return true
        }
        return false
    }

    private fun matchAtScale(
        screen: Bitmap, template: Bitmap,
        leftPct: Double, topPct: Double, rightPct: Double, bottomPct: Double,
        minSimilar: Int, scale: Double
    ): Boolean {
        val area = screen.width.toLong() * screen.height.toLong()
        var ds = when {
            area > 2_000_000L -> 4
            area > 400_000L -> 2
            else -> 1
        }
        while (ds <= 16) {
            val sw = screen.width / ds
            val sh = screen.height / ds
            val tw = (template.width * scale / ds).roundToInt()
            val th = (template.height * scale / ds).roundToInt()
            if (tw < 4 || th < 4 || tw > sw || th > sh) return false
            val positions = ((sw - tw).toLong() * (sh - th).toLong()).coerceAtLeast(1L)
            val cost = positions * tw.toLong() * th.toLong()
            if (cost <= 100_000_000L) {
                return matchCore(screen, template, sw, sh, tw, th, leftPct, topPct, rightPct, bottomPct, minSimilar)
            }
            ds *= 2
        }
        return false
    }

    private fun matchCore(
        screen: Bitmap, template: Bitmap,
        sw: Int, sh: Int, tw: Int, th: Int,
        leftPct: Double, topPct: Double, rightPct: Double, bottomPct: Double,
        minSimilar: Int
    ): Boolean {
        val grayScreen = grayOf(scaleBitmap(screen, sw, sh))
        val grayTpl = grayOf(scaleBitmap(template, tw, th))

        val s = (tw * th).toDouble()
        var sumT = 0.0
        for (v in grayTpl) sumT += v
        val meanT = sumT / s
        val t0 = DoubleArray(grayTpl.size) { grayTpl[it] - meanT }
        var sumSqT = 0.0
        for (v in t0) sumSqT += v * v
        val denomT = sqrt(sumSqT)
        if (denomT < 1e-9) return false

        val iw = sw + 1
        val integral = DoubleArray(iw * (sh + 1))
        val integralSq = DoubleArray(iw * (sh + 1))
        for (y in 0 until sh) {
            var rowSum = 0.0
            var rowSumSq = 0.0
            val rowOff = y * sw
            val intOff = (y + 1) * iw
            val prevOff = y * iw
            for (x in 0 until sw) {
                val g = grayScreen[rowOff + x]
                rowSum += g
                rowSumSq += g * g
                integral[intOff + x + 1] = integral[prevOff + x + 1] + rowSum
                integralSq[intOff + x + 1] = integralSq[prevOff + x + 1] + rowSumSq
            }
        }

        var rx0 = (leftPct / 100.0 * sw).toInt()
        var ry0 = (topPct / 100.0 * sh).toInt()
        var rx1 = kotlin.math.ceil(rightPct / 100.0 * sw).toInt()
        var ry1 = kotlin.math.ceil(bottomPct / 100.0 * sh).toInt()
        rx0 = rx0.coerceIn(0, sw - 1)
        ry0 = ry0.coerceIn(0, sh - 1)
        rx1 = rx1.coerceIn(rx0 + 1, sw)
        ry1 = ry1.coerceIn(ry0 + 1, sh)
        val xEnd = rx1 - tw
        val yEnd = ry1 - th
        if (xEnd < rx0 || yEnd < ry0) return false

        val threshold = minSimilar.coerceIn(1, 100) / 100.0
        for (wy in ry0..yEnd) {
            for (wx in rx0..xEnd) {
                val a = wy * iw
                val b = (wy + th) * iw
                val sum = integral[b + wx + tw] - integral[b + wx] - integral[a + wx + tw] + integral[a + wx]
                val sumSq = integralSq[b + wx + tw] - integralSq[b + wx] - integralSq[a + wx + tw] + integralSq[a + wx]
                val varW = sumSq - sum * sum / s
                if (varW <= 1e-6) continue
                val denomW = sqrt(varW)
                var num = 0.0
                for (j in 0 until th) {
                    val sOff = (wy + j) * sw + wx
                    val tOff = j * tw
                    for (i in 0 until tw) {
                        num += grayScreen[sOff + i] * t0[tOff + i]
                    }
                }
                if (num >= threshold * denomW * denomT) return true
            }
        }
        return false
    }

    private fun scaleBitmap(src: Bitmap, w: Int, h: Int): Bitmap {
        if (src.width == w && src.height == h) return src
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun grayOf(bmp: Bitmap): DoubleArray {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val out = DoubleArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            out[i] = r * 0.299 + g * 0.587 + b * 0.114
        }
        return out
    }
}
