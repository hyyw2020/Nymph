// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.runner

import org.junit.Assert.*
import org.junit.Test

/**
 * v3.2.3 同组派发的数值边界回归（纯 JVM）。
 *
 * 覆盖静态审计确认的溢出缺陷：`delayMs + durationMs` 在 Long 上溢成负数后被
 * `coerceAtLeast(0L)` 洗成 0，导致一条本该被拒绝的超长命令反而"0ms 完成"，
 * validate 放行、执行层提交非法 stroke。
 *
 * 自我声明：只锁纯函数边界，不证明真机 dispatchGesture 的接受/拒绝行为。
 */
class GroupDispatchOverflowTest {

    private fun cmd(delay: Long, dur: Long, key: Int = 0) =
        GroupDispatch.PointerCommand(0, 10, 20, delay, dur, groupKey = key)

    @Test
    fun `正常命令完成时间等于延迟加时长`() {
        assertEquals(150L, GroupDispatch.finishMs(listOf(cmd(100, 50))))
        assertEquals(400L, GroupDispatch.finishMs(listOf(cmd(0, 40), cmd(100, 300))))
    }

    @Test
    fun `延迟加时长溢出必须被拒绝而不是洗成零`() {
        val overflow = cmd(Long.MAX_VALUE, 100)
        assertEquals(Long.MAX_VALUE, GroupDispatch.finishMs(listOf(overflow)))
        val batch = GroupDispatch.Batch(listOf(overflow), simultaneous = true, finishMs = Long.MAX_VALUE)
        assertEquals(GroupDispatch.Reject.DURATION_OVERFLOW, GroupDispatch.validate(batch))
        // 关键：旧实现会得到 0 并返回 NONE
        assertNotEquals(0L, GroupDispatch.finishMs(listOf(overflow)))
    }

    @Test
    fun `负延迟与非正时长属于非法命令`() {
        assertEquals(Long.MAX_VALUE, GroupDispatch.finishMs(listOf(cmd(-1, 40))))
        assertEquals(Long.MAX_VALUE, GroupDispatch.finishMs(listOf(cmd(0, 0))))
        assertEquals(Long.MAX_VALUE, GroupDispatch.finishMs(listOf(cmd(0, -5))))
        val bad = GroupDispatch.Batch(listOf(cmd(-1, 40)), true, Long.MAX_VALUE)
        assertEquals(GroupDispatch.Reject.DURATION_OVERFLOW, GroupDispatch.validate(bad))
    }

    @Test
    fun `运行时上限可覆盖编译期常量`() {
        val three = GroupDispatch.Batch(
            listOf(cmd(0, 40), cmd(0, 40), cmd(0, 40)),
            simultaneous = true,
            finishMs = 40,
        )
        assertEquals(
            GroupDispatch.Reject.TOO_MANY_STROKES,
            GroupDispatch.validate(three, maxStrokes = 2),
        )
        val long = GroupDispatch.Batch(listOf(cmd(0, 500)), true, 500)
        assertEquals(
            GroupDispatch.Reject.DURATION_OVERFLOW,
            GroupDispatch.validate(long, maxGestureMs = 100),
        )
        assertEquals(GroupDispatch.Reject.NONE, GroupDispatch.validate(long, maxGestureMs = 60_000))
    }

    @Test
    fun `非同时批次不套用手势上限`() {
        val single = GroupDispatch.Batch(listOf(cmd(0, 999_999, key = -1)), false, 999_999)
        assertEquals(GroupDispatch.Reject.NONE, GroupDispatch.validate(single))
    }
}
