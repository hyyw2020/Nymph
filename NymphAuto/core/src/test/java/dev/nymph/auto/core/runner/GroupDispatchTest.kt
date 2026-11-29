// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.runner

import org.junit.Assert.*
import org.junit.Test

/**
 * v3.2.2 同组派发确定性单测（MockGestureExecutor 风格，纯 JVM）。
 *
 * 自我声明：验证「组命令 → 一个批次（一次 dispatch）、startTime 全等、finishMs 取最长、
 * 非组隔离、平台边界拒绝」，不证明真机 dispatchGesture 的 onCompleted/onCancelled。
 */
class GroupDispatchTest {

    private fun simultaneousCmd(i: Int, delay: Long = 0L, dur: Long = 40L) =
        GroupDispatch.PointerCommand(i, 100 + i, 200 + i, delay, dur, groupKey = 0)

    @Test
    fun `三点同组收齐后合成一个同时批次`() {
        val cmds = listOf(simultaneousCmd(0), simultaneousCmd(1), simultaneousCmd(2))
        val batches = GroupDispatch.plan(cmds)
        assertEquals(1, batches.size) // dispatch 次数 == 1
        assertTrue(batches[0].simultaneous)
        assertEquals(3, batches[0].commands.size)
        // startTime 全等 = 严格同时
        assertEquals(setOf(0L), batches[0].commands.map { it.delayMs }.toSet())
        assertEquals(GroupDispatch.Reject.NONE, GroupDispatch.validate(batches[0]))
    }

    @Test
    fun `放行时长由最长stroke决定而非第一个`() {
        val cmds = listOf(
            simultaneousCmd(0, 0L, 40L),
            simultaneousCmd(1, 0L, 700L), // 长按
            simultaneousCmd(2, 100L, 300L), // 错峰
        )
        val batch = GroupDispatch.plan(cmds).single()
        assertEquals(700L, batch.finishMs) // max(start+duration)
        assertEquals(400L, maxOf(cmds[0].delayMs + cmds[0].durationMs, cmds[2].delayMs + cmds[2].durationMs))
    }

    @Test
    fun `非组命令排在组之后且逐条独立`() {
        val cmds = listOf(
            GroupDispatch.PointerCommand(9, 1, 1, groupKey = -1),
            simultaneousCmd(0), simultaneousCmd(1),
            GroupDispatch.PointerCommand(10, 2, 2, groupKey = -1),
        )
        val batches = GroupDispatch.plan(cmds)
        assertEquals(3, batches.size) // 1 组 + 2 非组
        assertTrue(batches[0].simultaneous)
        assertFalse(batches[1].simultaneous)
        assertFalse(batches[2].simultaneous)
        assertEquals(9, batches[1].commands.single().pointIndex)
        assertEquals(10, batches[2].commands.single().pointIndex)
    }

    @Test
    fun `多组并存各自成批`() {
        val cmds = listOf(
            GroupDispatch.PointerCommand(0, 1, 1, groupKey = 0),
            GroupDispatch.PointerCommand(1, 2, 2, groupKey = 1),
            GroupDispatch.PointerCommand(2, 3, 3, groupKey = 0),
        )
        val batches = GroupDispatch.plan(cmds)
        assertEquals(2, batches.size)
        assertEquals(2, batches[0].commands.size) // group 0
        assertEquals(1, batches[1].commands.size) // group 1
    }

    @Test
    fun `平台边界超限拒绝不静默截断`() {
        val tooMany = (0..10).map { simultaneousCmd(it) }
        assertEquals(GroupDispatch.Reject.TOO_MANY_STROKES, GroupDispatch.validate(GroupDispatch.plan(tooMany).single()))
        val overflow = listOf(simultaneousCmd(0, 0L, GroupDispatch.MAX_GESTURE_MS + 1))
        assertEquals(GroupDispatch.Reject.DURATION_OVERFLOW, GroupDispatch.validate(GroupDispatch.plan(overflow).single()))
    }

    @Test
    fun `空输入不产生批次`() {
        assertTrue(GroupDispatch.plan(emptyList()).isEmpty())
        assertEquals(0L, GroupDispatch.finishMs(emptyList()))
    }
}
