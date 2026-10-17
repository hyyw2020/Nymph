package com.pureclick.app

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

class ScriptRunner(
    private val context: Context,
    private val service: AutoClickService,
    private val engine: GestureEngine
) {

    val paused = MutableStateFlow(false)

    var onAbnormal: ((String) -> Unit)? = null

    private var cachedShot: Bitmap? = null
    private var cachedShotAt = 0L

    private suspend fun awaitIfPaused() {
        if (paused.value) {
            paused.first { !it }
        }
    }

    suspend fun run(script: Script): Boolean {
        if (script.actions.isEmpty()) {
            onAbnormal?.invoke("脚本为空，已中止")
            return false
        }
        var loops = 0
        while (true) {
            val frame = FrameProvider.current(context)
            if (frame == null) {
                onAbnormal?.invoke("无法获取屏幕尺寸，已中止")
                return false
            }
            if (script.refRotation != 0 && frame.rotation != script.refRotation) {
                onAbnormal?.invoke("屏幕方向与脚本不一致，已中止")
                return false
            }
            for (action in script.actions) {
                coroutineContext.ensureActive()
                awaitIfPaused()
                if (!executeAction(action, frame)) {
                    onAbnormal?.invoke("手势执行失败，已中止")
                    return false
                }
                val extra = action.delayAfterMs +
                    (if (action.randomAfterMs > 0) Random.nextLong(action.randomAfterMs + 1) else 0L)
                if (extra > 0) delay(extra)
            }
            loops++
            if (script.repeatCount > 0 && loops >= script.repeatCount) return true
        }
    }

    private suspend fun executeAction(a: Action, f: FrameProvider.Frame): Boolean {
        if (a.delayBeforeMs > 0) delay(a.delayBeforeMs)
        if (a.condImgData.isNotEmpty() && !checkCondition(a)) {
            if (a.condFailDelayMs > 0) delay(a.condFailDelayMs)
            return true
        }
        val x = jitterPx(resolvePx(a.xPct, f.width, a.absPx), a.jitterPx, f.width)
        val y = jitterPx(resolvePx(a.yPct, f.height, a.absPx), a.jitterPx, f.height)
        val x2 = jitterPx(resolvePx(a.x2Pct, f.width, a.absPx), a.jitterPx, f.width)
        val y2 = jitterPx(resolvePx(a.y2Pct, f.height, a.absPx), a.jitterPx, f.height)
        val cx = resolvePx(a.cxPct, f.width, a.absPx)
        val cy = resolvePx(a.cyPct, f.height, a.absPx)
        return when (a.type) {
            ActionType.TAP -> engine.dispatch(engine.planTap(x, y, a.durationMs))
            ActionType.LONG_PRESS -> engine.dispatch(engine.planLongPress(x, y, a.durationMs))
            ActionType.MULTI_TAP -> {
                val planned = engine.planMultiTap(x, y, a.durationMs, a.gapMs, a.times)
                if (planned != null) {
                    engine.dispatch(planned)
                } else {
                    var ok = true
                    var n = 0
                    while (n < a.times) {
                        coroutineContext.ensureActive()
                        awaitIfPaused()
                        if (!engine.dispatch(engine.planTap(x, y, a.durationMs))) ok = false
                        if (a.gapMs > 0 && n < a.times - 1) delay(a.gapMs)
                        n++
                    }
                    ok
                }
            }
            ActionType.SWIPE -> engine.dispatch(engine.planSwipe(x, y, x2, y2, a.durationMs))
            ActionType.CURVE -> engine.dispatch(engine.planCurve(x, y, cx, cy, x2, y2, a.durationMs))
            ActionType.PINCH_OUT -> engine.dispatch(engine.planPinch(x, y, x2, y2, a.durationMs, false))
            ActionType.PINCH_IN -> engine.dispatch(engine.planPinch(x, y, x2, y2, a.durationMs, true))
            ActionType.REPLAY -> executeReplay(a, f)
        }
    }

    private suspend fun executeReplay(a: Action, f: FrameProvider.Frame): Boolean {
        if (a.path.isEmpty()) return true
        val pts = a.path.map { p ->
            Pair(
                resolvePx(p.x, f.width, a.absPx),
                resolvePx(p.y, f.height, a.absPx)
            )
        }
        var ok = true
        var n = 0
        while (n < a.times) {
            coroutineContext.ensureActive()
            awaitIfPaused()
            if (!engine.dispatch(engine.planReplay(pts, a.durationMs))) ok = false
            if (a.gapMs > 0 && n < a.times - 1) delay(a.gapMs)
            n++
        }
        return ok
    }

    private suspend fun checkCondition(a: Action): Boolean {
        if (Build.VERSION.SDK_INT < 30) return true
        val now = SystemClock.elapsedRealtime()
        val cached = cachedShot
        val scr: Bitmap
        if (cached != null && now - cachedShotAt <= 500L) {
            scr = cached
        } else {
            val fresh = service.screenshotBitmap() ?: return false
            cachedShot = fresh
            cachedShotAt = now
            scr = fresh
        }
        val template = ImageFinder.decodeTemplate(a.condImgData) ?: return false
        val density = context.resources.displayMetrics.density.toDouble()
        val found = withContext(Dispatchers.Default) {
            ImageFinder.match(
                scr, template,
                a.condLeftPct, a.condTopPct, a.condRightPct, a.condBottomPct,
                a.condMinSimilar, a.condRefDpi, density
            )
        }
        template.recycle()
        return found
    }

    private fun resolvePx(v: Double, size: Int, abs: Boolean): Int {
        return if (abs) v.toInt().coerceIn(0, size - 1) else FrameProvider.toPx(v, size)
    }

    private fun jitterPx(v: Int, j: Int, size: Int): Int {
        if (j <= 0) return v
        return (v + Random.nextInt(-j, j + 1)).coerceIn(0, size - 1)
    }
}
