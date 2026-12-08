// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.runner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private typealias Level = AnnouncePolicy.Level

/**
 * 预告分级契约（v2.9.30；v3.4.1 P0 撤销窗口动作属性化）。
 *
 * 核心锁点（v3.4.1）：**非高风险动作一律零阻塞**，确认窗口是动作属性
 * （高风险 2s / 其余 0），不再由 firstRun / 新场景 / 未确认 / desc 推导。
 * 这条如果破了，7 步翻页脚本会因 ×6/×3/×2 各触发一次 FULL 而多花 3.6s。
 */
class AnnouncePolicyTest {

    private fun normal() = AnnouncePolicy.Fact(
        confirmWindowMs = AnnouncePolicy.confirmWindowMs(false),
    )

    private fun risky(confirmed: Boolean = false, since: Long = Long.MAX_VALUE) = AnnouncePolicy.Fact(
        highRisk = true,
        confirmWindowMs = AnnouncePolicy.confirmWindowMs(true),
        confirmed = confirmed,
        sinceLastFullMs = since,
    )

    @Test
    fun `非高风险动作一律FOLDED零阻塞`() {
        val d = AnnouncePolicy.decide(normal(), "连续翻页 ×6")
        assertEquals(Level.FOLDED, d.level)
        assertEquals(0L, d.undoWindowMs)
        assertTrue(d.nextLabel.isNotBlank())
        assertEquals("", d.announce)
    }

    @Test
    fun `首跑与新场景不再触发FULL`() {
        // v3.4.1：这两个字段退化为日志上下文，不再产生窗口。
        val d = AnnouncePolicy.decide(
            AnnouncePolicy.Fact(
                confirmWindowMs = 0L,
                firstRun = true,
                sceneFirstSeen = true,
                confirmed = false,
                sinceLastFullMs = Long.MAX_VALUE,
            ),
            "点击『确定』",
        )
        assertEquals(Level.FOLDED, d.level)
        assertEquals(0L, d.undoWindowMs)
        assertEquals("", d.announce)
    }

    @Test
    fun `未确认的非高风险动作也不阻塞`() {
        val d = AnnouncePolicy.decide(normal().copy(confirmed = false), "点击『购买』")
        assertEquals(Level.FOLDED, d.level)
        assertEquals(0L, d.undoWindowMs)
    }

    @Test
    fun `confirmWindowMs映射_非高风险0高风险2s`() {
        assertEquals(0L, AnnouncePolicy.confirmWindowMs(false))
        assertEquals(AnnouncePolicy.UNDO_RISK_MS, AnnouncePolicy.confirmWindowMs(true))
    }

    @Test
    fun `高风险首次FULL给2s`() {
        val d = AnnouncePolicy.decide(risky(confirmed = false), "点击『删除』")
        assertEquals(Level.FULL, d.level)
        assertEquals(AnnouncePolicy.UNDO_RISK_MS, d.undoWindowMs)
        assertTrue(d.announce.contains("删除"))
    }

    @Test
    fun `高风险按意图去重_已确认则降级FOLDED`() {
        val d = AnnouncePolicy.decide(risky(confirmed = true, since = 10L), "点击『删除』")
        assertEquals(Level.FOLDED, d.level)
        assertEquals(0L, d.undoWindowMs)
    }

    @Test
    fun `高风险首次不受合并窗口限制`() {
        val d = AnnouncePolicy.decide(risky(confirmed = false, since = 10L).copy(sceneFirstSeen = true), "点击『删除』")
        assertEquals(Level.FULL, d.level)
        assertEquals(AnnouncePolicy.UNDO_RISK_MS, d.undoWindowMs)
    }

    @Test
    fun `高风险过密且非新场景时合并为常驻`() {
        val d = AnnouncePolicy.decide(risky(confirmed = false, since = 200L), "点击『继续』")
        assertEquals(Level.FOLDED, d.level)
        assertEquals(0L, d.undoWindowMs)
        assertTrue(d.reason.contains("合并"))
    }

    @Test
    fun `无落点动作不预告`() {
        val d = AnnouncePolicy.decide(AnnouncePolicy.Fact(undoable = false), "等待 3 秒")
        assertEquals(Level.NONE, d.level)
        assertEquals(0L, d.undoWindowMs)
        assertEquals("", d.nextLabel)
        assertEquals("", d.announce)
    }

    @Test
    fun `空描述不编造文案`() {
        val d = AnnouncePolicy.decide(normal(), "")
        assertEquals(Level.FOLDED, d.level)
        assertEquals("下一步", d.nextLabel)
    }

    @Test
    fun `窗口时长有上界_不会无限放大`() {
        val values = listOf(
            AnnouncePolicy.UNDO_MS,
            AnnouncePolicy.UNDO_FIRST_MS,
            AnnouncePolicy.UNDO_RISK_MS,
        )
        assertTrue(values.all { it in 500L..3_000L })
    }

    @Test
    fun `blocks与窗口一致`() {
        assertTrue(AnnouncePolicy.blocks(Level.FULL))
        assertTrue(!AnnouncePolicy.blocks(Level.FOLDED))
        assertTrue(!AnnouncePolicy.blocks(Level.NONE))
    }

    @Test
    fun `撤销文案带动作描述`() {
        assertTrue(AnnouncePolicy.revokedNotice("点击『确定』").contains("点击『确定』"))
        assertEquals("已撤销，本步未执行", AnnouncePolicy.revokedNotice("  "))
    }
}
