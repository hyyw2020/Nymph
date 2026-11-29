// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.vision

import org.junit.Assert.*
import org.junit.Test

/**
 * v3.2.2 结构匹配归一化单测，纯 JVM。锁定数学边界与单调性，
 * 与 NCC 共用 0..100 尺子；不证明真机识别率（环境边界）。
 */
class StructScoreTest {

    @Test
    fun `全内点且覆盖满得满分`() {
        // 20 匹配全为内点，模板与查询各 20 关键点 → ratio=1 coverage=1
        assertEquals(100.0, StructScore.score(20, 20, 20, 20), 1e-9)
    }

    @Test
    fun `零内点与非法输入fail-closed为零`() {
        assertEquals(0.0, StructScore.score(20, 0, 20, 20), 1e-9)
        assertEquals(0.0, StructScore.score(0, 0, 20, 20), 1e-9)
        assertEquals(0.0, StructScore.score(-1, 5, 20, 20), 1e-9)
        assertEquals(0.0, StructScore.score(20, 21, 20, 20), 1e-9) // inliers>matches
        assertEquals(0.0, StructScore.score(20, 5, 0, 20), 1e-9)   // 零关键点
    }

    @Test
    fun `平坦区少量内点被双因子压制`() {
        // 平坦区：模板仅 4 关键点，命中 2；ratio=0.5(4匹配) coverage=0.5 → 100*sqrt(0.25)=50
        val flat = StructScore.score(4, 2, 4, 100)
        assertEquals(50.0, flat, 1e-9)
        // 纹理区：同样 2 内点但 100 匹配，ratio=0.02 coverage=0.02 → 低分
        val texture = StructScore.score(100, 2, 100, 100)
        assertTrue(texture < flat)
        assertTrue(texture < 10.0)
    }

    @Test
    fun `分数随内点数单调递增`() {
        val s5 = StructScore.score(20, 5, 20, 20)
        val s10 = StructScore.score(20, 10, 20, 20)
        val s15 = StructScore.score(20, 15, 20, 20)
        assertTrue(s5 < s10)
        assertTrue(s10 < s15)
    }

    @Test
    fun `passed与阈值同NCC口径且无观测不误命中`() {
        assertTrue(StructScore.passed(20, 20, 20, 20, 90))
        assertFalse(StructScore.passed(20, 2, 20, 20, 90))
        assertFalse(StructScore.passed(0, 0, 20, 20, 1)) // 无观测 fail-closed
    }
}
