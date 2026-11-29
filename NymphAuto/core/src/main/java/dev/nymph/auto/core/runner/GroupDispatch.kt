// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.runner

/**
 * v3.2.2 同组点位「同时执行」的**确定性调度真源**（纯 JVM，无 Android/无障碍依赖）。
 *
 * 核心裁决（与执行层一致）：真同时不是「多个协程一起跑」，而是「多个 stroke 进同一个
 * GestureDescription、一次 dispatch」。本对象负责派发前的纯逻辑：
 *  - 到齐判定：调用方用本轮 Guard 命中的全部命令一次性喂入 [plan]，不靠毫秒窗口猜到齐；
 *  - 时序映射：stroke.startTime = delayMs，duration = durationMs；全 0 = 严格同时；
 *  - 隔离语义：只有 groupKey >= 0 的命令参与合并，groupKey < 0 的非组命令按序排在组之后；
 *  - 平台边界：stroke 数上限 [MAX_STROKES] 与单手势时长上限 [MAX_GESTURE_MS] 超限即拒绝，
 *    不静默截断；完成时间取 max(startTime + duration)，不按第一个回调放行。
 *
 * 自我声明：本对象只保证分组/时序/边界的确定性，不证明真机 dispatchGesture 行为；
 * 真机冒烟（onCompleted 而非 onCancelled）属环境边界，不得冒充实测。
 */
object GroupDispatch {

    const val MAX_STROKES = 10
    const val MAX_GESTURE_MS = 60_000L

    /** 非法命令（负延迟 / 非正时长 / 加法溢出）的完成时间哨兵，必被 [validate] 拒绝。 */
    private const val INVALID_FINISH_MS = Long.MAX_VALUE

    /** stroke 形态：点击 / 长按 / 滑动（同组可各自不同类型）。 */
    enum class Kind { TAP, LONG_PRESS, SWIPE }

    /** 一条待派发的指针命令。坐标均为原画像素（执行层已换算）。 */
    data class PointerCommand(
        val pointIndex: Int,
        val xPx: Int,
        val yPx: Int,
        /** 相对组起点的延迟（ms）；同组全 0 = 严格同时，错开 = 错峰。 */
        val delayMs: Long = 0L,
        /** 该 stroke 持续时长（ms）。 */
        val durationMs: Long = 40L,
        /** 分组键；-1 = 非组（走原串行路径）。 */
        val groupKey: Int = -1,
        /** stroke 形态，默认点击。 */
        val kind: Kind = Kind.TAP,
        /** 滑动终点（仅 SWIPE 用）。 */
        val x2Px: Int = 0,
        val y2Px: Int = 0,
    )

    /** 一个批次：要么是一次多指 dispatch（多 stroke），要么是可逐条派发的集合。 */
    data class Batch(
        val commands: List<PointerCommand>,
        val simultaneous: Boolean,
        /** 组完成时间 = max(startTime + duration)，执行层据此 await。 */
        val finishMs: Long,
    )

    /** 平台边界拒绝原因。 */
    enum class Reject { NONE, TOO_MANY_STROKES, DURATION_OVERFLOW }

    /**
     * 收齐命令后分组。分组键 >= 0 的命令按 key 聚合为一个 simultaneous 批次；
     * 分组键 < 0 的命令各自成为一个非同时批次，按输入顺序排在组批次之后；
     * 同组内保持输入顺序（stroke 顺序稳定）。
     */
    fun plan(commands: List<PointerCommand>): List<Batch> {
        val groups = LinkedHashMap<Int, MutableList<PointerCommand>>()
        val singles = mutableListOf<PointerCommand>()
        for (c in commands) {
            if (c.groupKey >= 0) groups.getOrPut(c.groupKey) { mutableListOf() } += c
            else singles += c
        }
        val batches = mutableListOf<Batch>()
        for ((_, cmds) in groups) {
            batches += Batch(cmds, true, finishMs(cmds))
        }
        for (c in singles) {
            batches += Batch(listOf(c), false, finishMs(listOf(c)))
        }
        return batches
    }

    /**
     * 完成时间 = max(delayMs + durationMs)。
     *
     * v3.2.3 修复两处溢出：
     *  - `delayMs + durationMs` 在 Long 上溢会变成负数，旧实现的 `coerceAtLeast(0L)`
     *    再把它洗成 0 —— 一条「本来超出系统手势上限」的命令反而被判定为 0ms，
     *    validate 放过、dispatchBatch 提交非法 stroke。
     *  - 负延迟 / 非正时长属非法命令，不再静默当 0，统一返回哨兵让 validate 拒绝。
     */
    fun finishMs(commands: List<PointerCommand>): Long {
        var max = 0L
        for (c in commands) {
            if (c.delayMs < 0L || c.durationMs <= 0L) return INVALID_FINISH_MS
            val sum = if (c.delayMs > Long.MAX_VALUE - c.durationMs) {
                Long.MAX_VALUE
            } else {
                c.delayMs + c.durationMs
            }
            if (sum > max) max = sum
        }
        return max
    }

    /**
     * 平台边界校验：超限不静默截断，由调用方据此降级。
     *
     * [maxStrokes] / [maxGestureMs] 允许调用方传入运行时实测值
     * （`GestureDescription.getMaxStrokeCount()` / `getMaxGestureDuration()`）；
     * 缺省常量供纯 JVM 场景与单测使用，core 层不引用 Android API。
     */
    fun validate(
        batch: Batch,
        maxStrokes: Int = MAX_STROKES,
        maxGestureMs: Long = MAX_GESTURE_MS,
    ): Reject {
        if (!batch.simultaneous) return Reject.NONE
        if (batch.commands.isEmpty() || batch.commands.size > maxStrokes) return Reject.TOO_MANY_STROKES
        if (finishMs(batch.commands) > maxGestureMs) return Reject.DURATION_OVERFLOW
        return Reject.NONE
    }
}
