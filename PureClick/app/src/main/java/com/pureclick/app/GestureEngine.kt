package com.pureclick.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

class GestureEngine(private val service: AccessibilityService) {

    class PlannedGesture internal constructor(
        val description: GestureDescription,
        val timeoutMs: Long
    )

    private val mutex = Mutex()

    suspend fun dispatch(planned: PlannedGesture): Boolean = mutex.withLock {
        val done = CompletableDeferred<Boolean>()
        val submitted = service.dispatchGesture(
            planned.description,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    done.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    done.complete(false)
                }
            },
            null
        )
        if (!submitted) return@withLock false
        try {
            withTimeout(planned.timeoutMs) { done.await() }
        } catch (e: TimeoutCancellationException) {
            false
        }
    }

    fun planTap(x: Int, y: Int, holdMs: Long): PlannedGesture {
        val hold = holdMs.coerceIn(MIN_TAP_MS, MAX_GESTURE_MS)
        val builder = GestureDescription.Builder()
        builder.addStroke(StrokeDescriptionHolder.point(x, y, 0L, hold))
        return PlannedGesture(builder.build(), hold + TIMEOUT_MARGIN_MS)
    }

    fun planLongPress(x: Int, y: Int, holdMs: Long): PlannedGesture =
        planTap(x, y, holdMs.coerceAtLeast(LONG_PRESS_MS))

    fun planMultiTap(x: Int, y: Int, holdMs: Long, gapMs: Long, times: Int): PlannedGesture? {
        if (times <= 0) return null
        val hold = holdMs.coerceIn(MIN_TAP_MS, MAX_GESTURE_MS)
        val gap = gapMs.coerceAtLeast(0L)
        if (times > MAX_STROKES) return null
        if (times * (hold + gap) > MAX_GESTURE_MS) return null
        val builder = GestureDescription.Builder()
        var t = 0L
        repeat(times) {
            builder.addStroke(StrokeDescriptionHolder.point(x, y, t, hold))
            t += hold + gap
        }
        return PlannedGesture(builder.build(), t + TIMEOUT_MARGIN_MS)
    }

    fun planSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): PlannedGesture {
        val duration = durationMs.coerceIn(MIN_SWIPE_MS, MAX_GESTURE_MS)
        val path = Path()
        path.moveTo(x1.toFloat(), y1.toFloat())
        path.lineTo(x2.toFloat(), y2.toFloat())
        val builder = GestureDescription.Builder()
        builder.addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
        return PlannedGesture(builder.build(), duration + TIMEOUT_MARGIN_MS)
    }

    fun planCurve(
        x1: Int, y1: Int,
        cx: Int, cy: Int,
        x2: Int, y2: Int,
        durationMs: Long
    ): PlannedGesture {
        val duration = durationMs.coerceIn(MIN_SWIPE_MS, MAX_GESTURE_MS)
        val path = Path()
        path.moveTo(x1.toFloat(), y1.toFloat())
        path.quadTo(cx.toFloat(), cy.toFloat(), x2.toFloat(), y2.toFloat())
        val builder = GestureDescription.Builder()
        builder.addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
        return PlannedGesture(builder.build(), duration + TIMEOUT_MARGIN_MS)
    }

    fun planReplay(points: List<Pair<Int, Int>>, durationMs: Long): PlannedGesture {
        val duration = durationMs.coerceIn(MIN_SWIPE_MS, MAX_GESTURE_MS)
        if (points.size < 2) {
            val p = points.firstOrNull() ?: Pair(0, 0)
            return planTap(p.first, p.second, duration)
        }
        val path = Path()
        path.moveTo(points[0].first.toFloat(), points[0].second.toFloat())
        for (i in 1 until points.size) {
            path.lineTo(points[i].first.toFloat(), points[i].second.toFloat())
        }
        val builder = GestureDescription.Builder()
        builder.addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
        return PlannedGesture(builder.build(), duration + TIMEOUT_MARGIN_MS)
    }

    fun planPinch(centerX: Int, centerY: Int, endX: Int, endY: Int, durationMs: Long, zoomIn: Boolean): PlannedGesture {
        val duration = durationMs.coerceIn(MIN_SWIPE_MS, MAX_GESTURE_MS)
        val mirrorX = 2 * centerX - endX
        val mirrorY = 2 * centerY - endY
        val f1 = Path()
        val f2 = Path()
        if (zoomIn) {
            f1.moveTo(endX.toFloat(), endY.toFloat())
            f1.lineTo(centerX.toFloat(), centerY.toFloat())
            f2.moveTo(mirrorX.toFloat(), mirrorY.toFloat())
            f2.lineTo(centerX.toFloat(), centerY.toFloat())
        } else {
            f1.moveTo(centerX.toFloat(), centerY.toFloat())
            f1.lineTo(endX.toFloat(), endY.toFloat())
            f2.moveTo(centerX.toFloat(), centerY.toFloat())
            f2.lineTo(mirrorX.toFloat(), mirrorY.toFloat())
        }
        val builder = GestureDescription.Builder()
        builder.addStroke(GestureDescription.StrokeDescription(f1, 0L, duration))
        builder.addStroke(GestureDescription.StrokeDescription(f2, 0L, duration))
        return PlannedGesture(builder.build(), duration + TIMEOUT_MARGIN_MS)
    }

    private object StrokeDescriptionHolder {
        fun point(x: Int, y: Int, startTime: Long, duration: Long): GestureDescription.StrokeDescription {
            val path = Path()
            path.moveTo(x.toFloat(), y.toFloat())
            path.lineTo(x.toFloat(), y.toFloat())
            return GestureDescription.StrokeDescription(path, startTime, duration)
        }
    }

    companion object {
        const val MAX_STROKES = 10
        const val MIN_TAP_MS = 1L
        const val LONG_PRESS_MS = 700L
        const val MIN_SWIPE_MS = 10L
        const val MAX_GESTURE_MS = 60_000L
        const val TIMEOUT_MARGIN_MS = 5_000L
    }
}
