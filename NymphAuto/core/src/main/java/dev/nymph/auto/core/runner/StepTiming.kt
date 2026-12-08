// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.runner

/**
 * 单步四维耗时打点（v3.4.1 P3，core 纯 JVM 可测）。
 *
 * ## 为什么需要四维而不是一个「总耗时」
 *
 * 排查执行吞吐偏低的问题时，一个总耗时无法区分到底是哪一层在拖：
 * 预告撤销窗口、动作前 wait、手势派发等待系统回调、步骤间调度间隙——四者的
 * 处置方式完全不同（前两者是策略、第三者受平台限制、后者是调度）。笼统记一个
 * 总数，定位只能靠猜，上一版那段 3.3s 就是「部分推断」。本结构把四类分开：
 *
 * - [waitMs]：动作体内由脚本显式配置的前置等待（[Action.waitMs] / randomWaitMs /
 *   conditionFailWaitMs）。属于「脚本这么写的」，不是执行器造成的。
 * - [announceMs]：分级预告撤销窗口的阻塞（[AnnouncePolicy]，FULL 才 > 0）。
 * - [gestureMs]：手势从提交到系统回调完成（或超时/让路）的耗时，含让路等待。
 * - [gapMs]：重复迭代之间的间隔（[Action.gapMs]），与 waitMs 语义不同——wait 是
 *   「动作前」，gap 是「两次之间」。必须分开，否则四维互相污染、对账又糊掉。
 *
 * 四个维度**只取时间戳差值**，不在打点处同步写日志（写日志本身有开销且会打乱
 * 被测量的时序）；由外层在步骤边界统一 emit。
 *
 * ## frameValid：别把「截图冻结」误判成「慢」
 *
 * 截图通道失败（熔断 / FLAG_SECURE / 单飞丢帧）导致场景判定 fail-closed 冻结时，
 * 表面耗时特征和「真慢」一模一样——都在等、都不推进。若不打标，四维对账会把
 * 这类停顿算进调度间隙而误归因。本标记取自 [VisionPipeline.lastFrameFailure]
 * 在打点时刻是否为空：false = 本步处于「截图失败冻结」态，应先排查截图通道，
 * 而不是去调 wait/gap。
 */
data class StepTiming(
    /** 顶层步号（1-based）；场景驱动轮次用负数编码，避免与顺序链混淆。 */
    val step: Int,
    /** 动作类型名，仅作日志标识。 */
    val type: String,
    /** 脚本显式配置的前置等待（动作前）。 */
    val waitMs: Long = 0L,
    /** 预告撤销窗口阻塞（FULL 级）。 */
    val announceMs: Long = 0L,
    /** 手势派发 + 系统回调等待（含让路）。 */
    val gestureMs: Long = 0L,
    /** 重复迭代间隔（两次之间），与 waitMs 分开。 */
    val gapMs: Long = 0L,
    /** 本步观测帧是否有效；false = 截图失败冻结，非「慢」。 */
    val frameValid: Boolean = true,
) {
    /** 四维之和（不含调度间隙）；与实测步间隔的差即调度开销。 */
    val accountedMs: Long get() = waitMs + announceMs + gestureMs + gapMs

    companion object {
        /** 调度间隙上限提醒阈值：超过它说明有未归类的等待来源，需补打点。 */
        const val RESIDUAL_WARN_MS = 250L
    }
}
