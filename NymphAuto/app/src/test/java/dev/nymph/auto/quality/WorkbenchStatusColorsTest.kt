// SPDX-License-Identifier: MIT
package dev.nymph.auto.quality

import dev.nymph.auto.core.design.NymphDesignTokens as T
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * v3.3.1 · 场景工作台语义状态色对比度门禁（#2，P5）。
 *
 * 采用 WCAG 2.x 相对亮度对比度公式（与 core `NymphDesignTokens.contrast` 的
 * 亮度差口径不同，此处是标准 ratio）：
 *  - 普通文字（TEXT_PRIMARY / TEXT_ON_SURFACE_DIM 对 INK / SURFACE_0）：≥ 4.5:1；
 *  - 状态色（success / error / warning / candidate）：用于 11sp 标签文字 +
 *    2dp 边框，深色底上按大号文字/图形边界口径 ≥ 3:1；文字信息（分数/✓/✕）
 *    始终与颜色并存，颜色只作冗余编码。
 */
class WorkbenchStatusColorsTest {

    private fun linear(c: Double): Double =
        if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun luminance(argb: Long): Double {
        fun ch(v: Long) = ((argb shr v.toInt()) and 0xFF).toDouble() / 255.0
        return 0.2126 * linear(ch(16)) + 0.7152 * linear(ch(8)) + 0.0722 * linear(ch(0))
    }

    private fun contrast(fg: Long, bg: Long): Double {
        val l1 = luminance(fg); val l2 = luminance(bg)
        return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
    }

    @Test
    fun `正文与次文字对深色底满足 4_5`() {
        assertTrue(contrast(T.TEXT_PRIMARY, T.INK) >= 4.5)
        assertTrue(contrast(T.TEXT_PRIMARY, T.SURFACE_0) >= 4.5)
        assertTrue(contrast(T.TEXT_ON_SURFACE_DIM, T.SURFACE_0) >= 4.5)
    }

    @Test
    fun `状态色对深色底满足 3_0（大号文字与图形边界口径）`() {
        assertTrue("success 对画布底", contrast(T.ACCENT, T.INK) >= 3.0)
        assertTrue("error 对画布底", contrast(T.DANGER, T.INK) >= 3.0)
        assertTrue("warning 对画布底", contrast(T.WARNING, T.INK) >= 3.0)
        assertTrue("candidate 对画布底", contrast(T.TEXT_ON_SURFACE_DIM, T.INK) >= 3.0)
    }

    @Test
    fun `状态色语义可区分（success 绿主导、error 红主导）`() {
        // success（翡翠绿）绿通道显著高于红通道；error（暖红）反之。
        // 亮度对比对两个亮色不敏感，改用通道主导性做充分判据。
        fun gDominant(c: Long) = ((c shr 8) and 0xFF) > ((c shr 16) and 0xFF)
        assertTrue("success 应绿主导", gDominant(T.ACCENT))
        assertTrue("error 应红主导", !gDominant(T.DANGER))
    }
}
