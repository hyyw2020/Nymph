// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.vision

import kotlin.math.sqrt

/**
 * v3.2.2 关键点结构匹配的**分数归一化单一真源**（纯 JVM，无 Android/OpenCV 依赖）。
 *
 * 背景：NCC 输出的相似度是 0..1，阈值体系是 0..100 百分制；结构匹配（ORB+RANSAC）的
 * 原始输出是「匹配对数 / 内点数 / 关键点数」，语义不同。本对象把结构匹配折算到与 NCC
 * 同一把尺子（0..100），使其能走 [dev.nymph.auto.core.design.SceneBoard.applyThresholds]
 * 的同一阈值通道，`thresholdBand` 的干扰分校准语义也随之成立。
 *
 * 归一化公式（双因子几何平均）：
 *   inlierRatio = inliers / matches          —— 几何一致性：多少匹配经 RANSAC 验证为真
 *   coverage    = inliers / min(templateKp, queryKp)  —— 覆盖度：模板关键点被验证的比例
 *   score       = 100 × sqrt(inlierRatio × coverage)
 *
 * 为何不用「内点数 / min(关键点, 200)」：平坦区关键点少、分母小，少量内点即可得到高分，
 * 与「平坦区/纹理区可比」的目标冲突。双因子要求**既**几何一致率高、**又**覆盖充分，
 * 平坦区若只匹配到个别点，coverage 与 inlierRatio 至少有一项低，分数被压住。
 *
 * 自我声明：本对象只保证数学边界与单调性（单测覆盖），不证明真机识别率；真机阈值标定
 * 属环境边界，不得冒充实测。
 */
object StructScore {

    /**
     * v3.2.3：结构匹配的最小可信观测门控。
     *
     * 4 对匹配点就能**精确**拟合一个单应（自由度恰好用满），此时 inlierRatio = 1.0，
     * 公式会给出接近满分——但那是拟合噪声，不是识别。小模板（5 个关键点、4 个内点）
     * 曾会算出 ~89 分并跨过典型阈值。故要求：绝对匹配数 ≥ 12、内点 ≥ 8、内点率 ≥ 15%。
     * 三个门限都取保守值，宁可 fail-closed（判未命中）也不误点。
     */
    const val MIN_MATCHES = 12
    const val MIN_INLIERS = 8
    const val MIN_INLIER_RATIO = 0.15

    /** 观测是否达到可信门槛（不判阈值，只判"这次测量本身是否可用"）。 */
    fun gate(matches: Int, inliers: Int): Boolean {
        if (matches < MIN_MATCHES || inliers < MIN_INLIERS) return false
        return inliers.toDouble() / matches.toDouble() >= MIN_INLIER_RATIO
    }

    /**
     * 把结构匹配观测量折算为 0..100 百分制分数。
     * @param matches BFMatcher knn 比值测试后保留的候选匹配对数
     * @param inliers RANSAC 单应内点数（几何一致）
     * @param templateKp 模板关键点数
     * @param queryKp 查询帧关键点数
     * @return 0..100；任一输入非法（负数/零分母）时 fail-closed 返回 0.0
     */
    fun score(matches: Int, inliers: Int, templateKp: Int, queryKp: Int): Double {
        if (matches <= 0 || inliers <= 0 || templateKp <= 0 || queryKp <= 0) return 0.0
        if (inliers > matches) return 0.0
        val inlierRatio = inliers.toDouble() / matches.toDouble()
        val coverageBase = minOf(templateKp, queryKp).toDouble()
        val coverage = (inliers.toDouble() / coverageBase).coerceAtMost(1.0)
        val v = 100.0 * sqrt(inlierRatio * coverage)
        return if (v.isFinite()) v.coerceIn(0.0, 100.0) else 0.0
    }

    /**
     * 判定结构匹配是否命中：与 NCC 同一口径 `score >= 阈值`。
     * 0 关键点等无观测情形由 [score] 返回 0，天然 fail-closed（不误命中）。
     */
    fun passed(
        matches: Int, inliers: Int, templateKp: Int, queryKp: Int, similarity: Int,
    ): Boolean = score(matches, inliers, templateKp, queryKp) >= similarity.coerceIn(1, 100).toDouble()
}
