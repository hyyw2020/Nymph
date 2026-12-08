// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.runner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 四维耗时打点契约（v3.4.1 P3）。
 *
 * 锁点：① 四维各自独立，accountedMs 只做求和、不混淆 wait/gap；② frameValid
 * 单独承载「截图冻结」语义，即使四维全 0 也能被识别；③ 调度残差公式稳定，
 * 供真机对账「四维之和 vs 实测间隔」。
 */
class StepTimingTest {

    @Test
    fun `四维之和只求和不错位`() {
        val t = StepTiming(
            step = 1,
            type = "SWIPE",
            waitMs = 500L,
            announceMs = 0L,
            gestureMs = 2020L,
            gapMs = 840L,
        )
        assertEquals(500L + 0L + 2020L + 840L, t.accountedMs)
    }

    @Test
    fun `wait与gap语义独立_不互相污染`() {
        val onlyWait = StepTiming(step = 1, type = "TAP", waitMs = 500L)
        val onlyGap = StepTiming(step = 2, type = "SWIPE", gapMs = 500L)
        assertEquals(500L, onlyWait.accountedMs)
        assertEquals(0L, onlyWait.gapMs)
        assertEquals(500L, onlyGap.accountedMs)
        assertEquals(0L, onlyGap.waitMs)
    }

    @Test
    fun `P0生效后非高风险预告维度为0`() {
        val t = StepTiming(step = 1, type = "SWIPE", announceMs = 0L)
        assertEquals(0L, t.announceMs)
    }

    @Test
    fun `截图冻结时frameValid为false且四维可为0`() {
        val t = StepTiming(step = -1, type = "SCENE_WAIT", frameValid = false)
        assertFalse(t.frameValid)
        assertEquals(0L, t.accountedMs)
    }

    @Test
    fun `正常观测帧frameValid默认true`() {
        assertTrue(StepTiming(step = 1, type = "TAP").frameValid)
    }

    @Test
    fun `调度残差等于实测间隔减四维之和`() {
        val t = StepTiming(step = 1, type = "SWIPE", waitMs = 500, announceMs = 0, gestureMs = 2020, gapMs = 840)
        val measuredGapMs = 3_762L // 真机日志 ×6 首步实测间隔
        val residual = measuredGapMs - t.accountedMs
        // P0 前：预告 1200ms 也在 account 内时残差应更小；这里验证公式本身。
        assertEquals(3_762L - 3_360L, residual)
        assertTrue(residual >= 0L)
    }

    @Test
    fun `残差告警阈值为正且合理`() {
        assertTrue(StepTiming.RESIDUAL_WARN_MS in 1L..1_000L)
    }
}
