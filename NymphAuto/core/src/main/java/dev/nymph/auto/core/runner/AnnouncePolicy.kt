// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.runner

/**
 * 预告分级策略（v2.9.30，core 纯 JVM 单一真源；v3.4.1 撤销窗口动作属性化）。
 *
 * ## 要解决的真矛盾
 *
 * 「注入前预告 + 撤销窗口」如果对每一步都生效，自动点击器的吞吐会掉一个数量级：
 * 一个 40ms 的动作被 1200ms 的窗口拖成 30 倍慢放，高频循环（例如每秒数次的
 * 状态轮询点击）直接失去意义。上一版把「预告」当成全局开关，只能在「够快」和
 * 「能反悔」之间二选一——这是拿延迟换安心，不是设计。
 *
 * ## 分级而不是开关
 *
 * 反悔的价值随「信息量」衰减：用户第一次看到某个动作时需要确认，看到第 20 次时
 * 只需要知道它还在按预案跑。据此分三级：
 *
 * - [Level.FULL]：逐动作预告 + 撤销窗口（阻塞）。**v3.4.1 起仅用于用户显式标记
 *   的高风险动作**，且按用户意图去重——同一意图在本次运行期只确认一次。
 * - [Level.FOLDED]：不阻塞，只在常驻位置更新「下一步」。用于**非高风险动作**
 *   （撤销窗口默认关）与**已确认的高风险重复意图**。保留它作为可观测性出口：
 *   用户仍能看到「下一步是什么」，只是不再被固定扣 1.2s。
 * - [Level.NONE]：连「下一步」都不必展示。用于没有落点的动作（等待、条件、
 *   全局动作），展示它只会制造噪音。
 *
 * ## v3.4.1 的动作属性化（P0）
 *
 * 撤销窗口不再是 `firstRun / sceneFirstSeen / confirmed / desc` 的推导产物，而是
 * 动作自身的属性：调用方用 [confirmWindowMs] 把「高风险→2s、其余→0」映射成窗口，
 * 本策略只消费该窗口并决定要不要阻塞。理由（真机 7 步翻页脚本实测）：
 *  - 非高风险动作（翻页/点击这类可逆低损动作）的撤销收益，远小于「首次固定阻塞
 *    1.2s」的吞吐代价；单步翻页本身就 2s，900ms 合并窗口必然拦不住。
 *  - 旧实现里 `desc="连续翻页 ×6/×3/×2"` 被当成三个不同动作，各触发一次 FULL，
 *    13.5s 中有 3.6s 是这种重复确认。动作属性化 + 意图去重后，非高风险 FULL = 0。
 *  - FOLDED 预告与 [COALESCE_MS] 保留，回归面最小；高风险「宁可慢不可错」不变。
 *
 * 纯函数：不读时钟（间隔由调用方测量后传入），不持状态。
 */
object AnnouncePolicy {

    /** 预告级别。 */
    enum class Level {
        /** 逐动作预告 + 撤销窗口（阻塞）。v3.4.1 起仅高风险动作。 */
        FULL,

        /** 常驻「下一步」，不阻塞。 */
        FOLDED,

        /** 不预告。 */
        NONE,
    }

    /**
     * 常规撤销窗口。v3.4.1 起 [decide] 不再据 firstRun/未确认产生此窗口；
     * 常量保留仅为兼容外部引用与历史脚本语义说明。
     */
    const val UNDO_MS = 1_200L

    /** 同上：首次运行窗口，v3.4.1 起不再自动生效。 */
    const val UNDO_FIRST_MS = 1_600L

    /** 用户标记的高风险动作撤销窗口；v3.4.1 起是唯一会阻塞的窗口。 */
    const val UNDO_RISK_MS = 2_000L

    /** 两次 FULL 的最小间隔；更密的后一次降级为 FOLDED（高风险首次仍受保护）。 */
    const val COALESCE_MS = 900L

    /**
     * v3.4.1：动作属性 → 确认窗口的**单一映射点**。
     *
     * 高风险动作（用户显式标记，本应用不猜应用类别）留 [UNDO_RISK_MS]；
     * 其余一律 0——撤销窗口默认关，但 FOLDED 常驻提示仍保留可观测性。
     * 调用方按此映射填 [Fact.confirmWindowMs]，本策略不再自行从描述/首见推导。
     */
    fun confirmWindowMs(highRisk: Boolean): Long = if (highRisk) UNDO_RISK_MS else 0L

    /**
     * 判定输入。
     *
     * @param undoable 该动作是否有可撤销的语义（有落点的手势为 true；等待、
     *   条件、全局动作、切应用为 false）。false 直接返回 [Level.NONE]。
     * @param highRisk 用户**显式**标记为高风险。本应用不猜应用类别、不做价值
     *   判断，这个值只能来自用户操作，默认 false。
     * @param confirmWindowMs 动作经 [confirmWindowMs] 映射出的确认窗口。0 =
     *   非高风险，撤销窗口默认关（走 FOLDED，不阻塞）；>0 = 高风险待确认。
     * @param firstRun 本脚本首次运行（v3.4.1 起仅作日志上下文，不再决定窗口）。
     * @param sceneFirstSeen 该场景在本次运行中首次触发（仅用于 COALESCE 例外）。
     * @param confirmed 该动作**按用户意图键**在本次运行中已成功执行过至少一次。
     * @param sinceLastFullMs 距上一次 FULL 预告结束的毫秒数；从未预告过传
     *   [Long.MAX_VALUE]。
     */
    data class Fact(
        val undoable: Boolean = true,
        val highRisk: Boolean = false,
        val confirmWindowMs: Long = 0L,
        val firstRun: Boolean = false,
        val sceneFirstSeen: Boolean = false,
        val confirmed: Boolean = false,
        val sinceLastFullMs: Long = Long.MAX_VALUE,
    )

    /** 判定结果。 */
    data class Decision(
        val level: Level,
        /** 需要阻塞的毫秒数；[Level.FOLDED] / [Level.NONE] 恒为 0。 */
        val undoWindowMs: Long,
        /** 常驻位置展示的「下一步」文案；[Level.NONE] 为空串。 */
        val nextLabel: String,
        /** 需要送达给用户的预告主文案；[Level.NONE] 为空串。 */
        val announce: String,
        /** 判定依据（日志用，不面向用户）。 */
        val reason: String,
    )

    /**
     * 分级。
     *
     * @param label 动作的可读描述（如「点击『确定』」）。为空时退化为「下一步」，
     *   不编造描述。
     */
    fun decide(fact: Fact, label: String): Decision {
        val text = label.trim()
        val shown = if (text.isEmpty()) "下一步" else "下一步：$text"

        if (!fact.undoable) {
            return Decision(Level.NONE, 0L, "", "", "无落点动作，不预告")
        }
        // v3.4.1 P0：撤销窗口是动作属性。非高风险默认 0 → FOLDED（可观测、零阻塞）。
        // 这是「默认关」的落点：不再因首次/新场景/未确认而扣 1.2s。
        if (fact.confirmWindowMs <= 0L) {
            return Decision(Level.FOLDED, 0L, shown, "", "非高风险动作，撤销窗口默认关闭")
        }
        // 高风险：按用户意图去重——同一意图已确认过则降级 FOLDED，不再重复阻塞。
        if (fact.confirmed) {
            return Decision(Level.FOLDED, 0L, shown, "", "高风险动作已按意图确认过")
        }
        // 合并窗口：刚预告过，再弹一次只是纯延迟。新场景首次不受合并限制。
        if (fact.sinceLastFullMs < COALESCE_MS && !fact.sceneFirstSeen) {
            return Decision(Level.FOLDED, 0L, shown, "", "距上次预告 ${fact.sinceLastFullMs}ms，合并为常驻提示")
        }
        val msg = if (text.isEmpty()) "即将执行（已标记为需确认）" else "即将执行：$text"
        return Decision(Level.FULL, fact.confirmWindowMs, shown, msg, "高风险动作首次确认")
    }

    /** 该级别是否需要阻塞。供调用方快速判定，避免误用 [Decision.undoWindowMs]。 */
    fun blocks(level: Level): Boolean = level == Level.FULL

    /** 该级别是否需要在常驻位置展示「下一步」。 */
    fun showsNext(level: Level): Boolean = level != Level.NONE

    /**
     * 该动作类型是否有可撤销的落点语义。
     *
     * 有落点才会「点错东西」，也就才值得预告；等待、条件、变量、全局动作没有
     * 落点，预告它们只是在刷屏。这里按动作语义判定，**不看目标应用是什么**——
     * 本应用不对目标应用做价值判断，只判断「这一步有没有可能点偏」。
     */
    fun isUndoable(type: dev.nymph.auto.core.model.ActionType): Boolean =
        when (type) {
            dev.nymph.auto.core.model.ActionType.TAP,
            dev.nymph.auto.core.model.ActionType.LONG_PRESS,
            dev.nymph.auto.core.model.ActionType.SWIPE,
            dev.nymph.auto.core.model.ActionType.CURVE,
            dev.nymph.auto.core.model.ActionType.MULTI_TAP,
            dev.nymph.auto.core.model.ActionType.MULTI_FINGER,
            dev.nymph.auto.core.model.ActionType.REPLAY,
            dev.nymph.auto.core.model.ActionType.PINCH_OUT,
            dev.nymph.auto.core.model.ActionType.PINCH_IN,
            dev.nymph.auto.core.model.ActionType.CLICK_IMAGE,
            dev.nymph.auto.core.model.ActionType.CLICK_TEXT,
            dev.nymph.auto.core.model.ActionType.CLICK_COLOR,
            dev.nymph.auto.core.model.ActionType.CLICK_NODE,
            dev.nymph.auto.core.model.ActionType.CLICK_AI,
            dev.nymph.auto.core.model.ActionType.KEY,
            dev.nymph.auto.core.model.ActionType.INPUT,
            -> true
            else -> false
        }

    /**
     * 撤销窗口内用户点了「撤销」时的处置文案。
     * 语义：本步不派发，停在原地，等用户决定继续或停止。
     */
    fun revokedNotice(label: String): String {
        val t = label.trim()
        return if (t.isEmpty()) "已撤销，本步未执行" else "已撤销，本步未执行：$t"
    }
}
