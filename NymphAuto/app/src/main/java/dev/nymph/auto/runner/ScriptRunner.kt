package dev.nymph.auto.runner

import dev.nymph.auto.core.expr.ConditionEvaluator
import dev.nymph.auto.core.expr.ExprEngine
import dev.nymph.auto.core.model.Action
import dev.nymph.auto.core.model.ActionType
import dev.nymph.auto.core.model.CoordUnit
import dev.nymph.auto.core.model.Condition
import dev.nymph.auto.core.model.ListOrder
import dev.nymph.auto.core.model.Region
import dev.nymph.auto.core.model.Script
import dev.nymph.auto.core.log.RunLog
import dev.nymph.auto.core.runner.CapabilityMatrix
import dev.nymph.auto.core.runner.CapabilityTier
import dev.nymph.auto.core.runner.DriftTracker
import dev.nymph.auto.core.runner.FailReason
import dev.nymph.auto.core.runner.JitterSampler
import dev.nymph.auto.core.runner.WaitStatus
import dev.nymph.auto.engine.AutoClickService
import dev.nymph.auto.engine.Frame
import dev.nymph.auto.engine.GestureEngine
import dev.nymph.auto.engine.NodeFinder
import dev.nymph.auto.engine.VisionPipeline
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.random.Random
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * 脚本执行器：动作 / 条件 / 监听 / 变量 / 跳转 / 子脚本 的统一编排。
 *
 * 关键语义（对齐自动精灵）：
 *  - 每个动作前检查运行条件（不满足则等待 condFailWait 后跳过）
 *  - 条件可配置"重复检查直到满足"（间隔 + 上限）
 *  - 监听动作 10 个时机
 *  - 重复次数 0 = 无限；乱序/同时模式
 *  - goto 按 label 跳转；子脚本深度 ≤ 8
 *
 * 失败恢复（不"失去目标就罢工"）：
 *  - 点击类动作未命中时在 retryWindowMs 内轮询重试（默认 2s / 300ms 间隔）
 *  - 图片类重试耗尽时 dump 当前屏幕帧到 debugDumpDir 供事后排查
 *  - 命中统计 + 组级/整轮执行总结，替换无信息的"执行完毕"
 */
class ScriptRunner(
    private val gesture: GestureEngine,
    private val vision: VisionPipeline,
    private val nodeFinder: NodeFinder,
    private val js: ExprEngine,
    private val onLog: (String) -> Unit = {},
) {
    val paused = MutableStateFlow(false)
    var onAbnormal: ((String) -> Unit)? = null

    /** 点击类动作未命中时的轮询重试窗口（毫秒）；0 = 不重试（保持旧秒跳行为）。 */
    var retryWindowMs: Long = 2000
    var retryIntervalMs: Long = 300

    /** 失败截图 dump 目录（null = 不存证）。 */
    var debugDumpDir: File? = null

    /**
     * 形态/时间随机（裁定阶段 3.2）：间隔对数正态扰动 + DOWN-UP 亚像素 MOVE。
     * 默认开；调试时置 false 可复现精确回放（同种子同序列）。
     */
    var jitterEnabled: Boolean = true
    var jitterSeed: Long = 0x5EEDL

    /** 能力矩阵档位（RunnerService 预检后注入）；受限档不跑检查点闭环（裁定：不承诺）。 */
    var capabilityTier: CapabilityTier = CapabilityTier.FULL

    /** 等待浮层回调（裁定阶段 3.5）："正在等待'确认'按钮 3.2s / 15s"；null=清除。 */
    var onWaitStatus: ((WaitStatus?) -> Unit)? = null

    /**
     * 失败四类归因回调（裁定阶段 4）：分类 + 人话说明 + 顶层步号（1-based，0=监听/子级上下文）。
     * UI 据此给出对应动作，并能一键定位到失败步（定点重拾取的第一步）。
     */
    var onFail: ((FailReason, String, Int) -> Unit)? = null

    /** 子脚本加载回调（app 层装配，避免 core/runner 直接依赖存储）。 */
    var subScriptLoader: (suspend (file: String, args: String) -> Unit)? = null

    private val vars = VariableStore(js)
    private val evaluator = ConditionEvaluator(js)
    private val runCounts = mutableMapOf<String, Int>()
    private var frame: Frame? = null
    private var depth = 0
    private val stats = RunStats()
    private var scriptStartAt = 0L

    // ---- 裁定阶段 3.4：检查点闭环 + 漂移预算 ----
    private var jitter: JitterSampler = JitterSampler()
    private val drift = DriftTracker()
    /** 锚点模板 → 上次命中位置（同模板连续命中位置差即漂移）。 */
    private val anchorLast = HashMap<String, Pair<Int, Int>>()

    /** 当前顶层步号（1-based；失败定位用，0=监听/子级上下文）。 */
    private var currentStep = 0

    suspend fun run(script: Script): Boolean {
        frame = AutoClickService.live()?.frame()
        if (frame == null) {
            onAbnormal?.invoke("无法获取屏幕尺寸（无障碍服务未连接或显示信息不可用）")
            return false
        }
        warnIfOrientationMismatch(script)
        scriptRefW = script.refWidth
        scriptRefH = script.refHeight
        script.variables.forEach { v ->
            vars.declare(v.name, v.type, v.expression, v.value)
        }
        val actions = script.actions
        if (actions.isEmpty()) {
            onAbnormal?.invoke("脚本为空，已中止")
            return false
        }
        stats.reset()
        scriptStartAt = android.os.SystemClock.elapsedRealtime()
        jitter = JitterSampler(jitterSeed)
        drift.reset()
        anchorLast.clear()
        onLog("开始执行，共 ${actions.size} 组动作${when {
            script.repeatCount == 0 -> "，无限循环（停止条件见控制执行动作）"
            script.repeatCount > 1 -> "，重复 ${script.repeatCount} 轮"
            else -> ""
        }}")
        runListeners(script.listeners.beforeScript)
        val labelIndex = actions.withIndex()
            .filter { it.value.label.isNotEmpty() }
            .associate { it.value.label to it.index }

        var loops = 0
        var pc = 0
        try {
            while (true) {
                kotlin.coroutines.coroutineContext.ensureActive()
                awaitIfPaused()
                // 旋转校验：参考方向不一致时中止（百分比坐标在旋转后会错位）
                frame?.let { f ->
                    if (script.refRotation != 0 && f.rotation != script.refRotation) {
                        onAbnormal?.invoke("屏幕方向与脚本不一致，已中止")
                        return false
                    }
                }
                if (pc >= actions.size) {
                    loops++
                    if (script.repeatCount > 1) {
                        onLog("第 $loops/${script.repeatCount} 轮完成：命中 ${stats.hit}、跳过 ${stats.skip}、失败 ${stats.miss + stats.fail}")
                    }
                    if (script.repeatCount in 1..loops) return true
                    pc = 0
                    continue
                }
                val action = actions[pc]
                pc++
                currentStep = pc
                when (action.type) {
                    ActionType.GOTO -> pc = labelIndex[action.label] ?: pc
                    else -> runAction(action, script)
                }
            }
        } catch (e: ScriptAbort) {
            // 致命错误（如屏幕尺寸不可用）：已由 onAbnormal 提示，中止并标记未完成
            return false
        } finally {
            onWaitStatus?.invoke(null) // 清除等待浮层
            runListeners(script.listeners.afterScript)
            if (script.repeatCount != 1 || pc > 0) {
                onLog(roundSummary(loops + 1, script.repeatCount, final = true))
            }
        }
    }

    /** 屏幕方向/比例与脚本参考差异大时预警（模板大量匹配失败的常见根因）。 */
    private fun warnIfOrientationMismatch(script: Script) {
        val f = frame ?: return
        if (script.refWidth <= 0 || script.refHeight <= 0) return
        val refPortrait = script.refHeight > script.refWidth
        val curPortrait = f.height > f.width
        val desc = "当前屏幕 ${f.width}x${f.height}（${if (curPortrait) "竖屏" else "横屏"}）"
        if (refPortrait != curPortrait) {
            onLog("⚠ 警告：$desc 与脚本参考 ${script.refWidth}x${script.refHeight}（${if (refPortrait) "竖屏" else "横屏"}）方向相反，图片模板匹配大概率失败")
            RunLog.w("Script", "屏幕方向与脚本参考相反：$desc vs ${script.refWidth}x${script.refHeight}")
            return
        }
        val refRatio = script.refWidth.toDouble() / script.refHeight
        val curRatio = f.width.toDouble() / f.height
        if (abs(refRatio - curRatio) / refRatio > 0.25) {
            onLog("⚠ 警告：$desc 与脚本参考 ${script.refWidth}x${script.refHeight} 宽高比差异较大（${"%.2f".format(refRatio)} vs ${"%.2f".format(curRatio)}），图片模板匹配可能失败")
        }
    }

    private fun roundSummary(round: Int, total: Int, final: Boolean = false): String {
        val secs = (android.os.SystemClock.elapsedRealtime() - scriptStartAt) / 1000.0
        val head = "执行总结"
        val tail = when {
            total == 0 -> "（无限循环，已跑 $round 轮）"
            total > 1 -> "（共 $total 轮）"
            else -> ""
        }
        return "$head$tail：命中 ${stats.hit}、跳过 ${stats.skip}、失败 ${stats.miss + stats.fail}，耗时 ${"%.1f".format(secs)}s"
    }

    /** 运行统计（命中/跳过/失败口径，供执行总结）。 */
    private class RunStats {
        var hit = 0
        var miss = 0
        var skip = 0
        var fail = 0
        var executed = 0
        fun reset() {
            hit = 0; miss = 0; skip = 0; fail = 0; executed = 0
        }
    }

    // ------------------------------------------------------------ 单动作执行

    /**
     * 单动作执行。@return true=动作体成功（条件满足且执行/断言通过）。
     *
     * 回调时机（对齐自动精灵 10 钩子中与本层相关的 7 个）：
     *  beforeAction → beforeConditionCheck → [条件] → 执行体 →
     *  成功: onActionOk / 失败: onActionFail；条件不满足: onConditionFail；
     *  最后 afterAction。
     */
    private suspend fun runAction(action: Action, script: Script, inListener: Boolean = false): Boolean {
        val desc = action.desc.takeIf { it.isNotEmpty() }?.let { "（$it）" } ?: ""
        val prefix = if (inListener) "[监听] " else ""
        if (action.disabled) {
            stats.skip++
            onLog("${prefix}跳过 ${action.type}$desc（已禁用）")
            return false
        }
        onLog("${prefix}执行 ${action.type}$desc")
        runListeners(action.listeners.beforeAction)

        // 运行条件（含重复检查）；beforeConditionCheck 在条件判断前触发
        val condOk = action.condition?.let { cond ->
            runListeners(action.listeners.beforeConditionCheck)
            if (!evaluateCondition(cond)) {
                if (cond.repeatCheckUntilOk) repeatCheck(cond) else false
            } else true
        } ?: true

        var ok = false
        if (condOk) {
            ok = repeatActionBody(action, script)
            runCounts[action.desc] = (runCounts[action.desc] ?: 0) + 1
            if (ok) {
                // 后置断言（裁定阶段 3.3）：坐标命中 ≠ 点击产生了正确结果。
                // 断言失败与坐标未命中是两类问题：前者是目标 App 界面逻辑变了，
                // 归因 ASSERT_FAIL（定点重拾取），后者才是 COORD_MISS。
                val post = action.postCondition
                if (post != null && !evaluateCondition(post)) {
                    ok = false
                    stats.fail++
                    val msg = "后置断言失败（坐标命中但结果不符）：${condDesc(post)}"
                    onLog("⚠ $msg")
                    onFail?.invoke(FailReason.ASSERT_FAIL, msg, currentStep)
                    onAbnormal?.invoke(msg)
                    runListeners(action.listeners.onActionFail)
                }
            }
            if (ok) runListeners(action.listeners.onActionOk)
            else if (action.postCondition == null) runListeners(action.listeners.onActionFail)
        } else {
            stats.skip++
            onLog("${prefix}条件不满足（${condDesc(action.condition!!)}），跳过 ${action.type}$desc")
            if (action.conditionFailWaitMs > 0) delay(action.conditionFailWaitMs)
            runListeners(action.listeners.onConditionFail)
        }
        runListeners(action.listeners.afterAction)
        return ok
    }

    /**
     * 重复执行动作体。@return 至少一次迭代成功则为 true。
     *
     * - timesExp：__vars 表达式控制重复次数（执行期求值）
     * - fastRepeatMode：跳过 repeat 间的 gapMs 延迟（对标自动精灵快速重复）
     * - 固定节奏的时间抖动（对数正态，可一键关闭复现精确回放）
     */
    private suspend fun repeatActionBody(action: Action, script: Script): Boolean {
        val times = if (action.timesExp.isNotEmpty()) {
            runCatching { js.eval(action.timesExp, vars.snapshot()) }.getOrNull()
                ?.toString()?.trim()?.toDoubleOrNull()?.toInt() ?: action.times
        } else action.times
        if (action.waitMs > 0 || action.randomWaitMs > 0) {
            val base = action.waitMs + if (action.randomWaitMs > 0) Random.nextLong(action.randomWaitMs + 1) else 0L
            delay(if (jitterEnabled) jitter.intervalMs(base) else base)
        }
        var anyOk = false
        var n = 0
        while (times == 0 || n < times) {
            currentCoroutineContext().ensureActive()
            awaitIfPaused()
            val ok = when (action.type) {
                ActionType.RUN_ACTIONS -> runChildren(action, script)
                ActionType.RUN_SCRIPT -> { runSubScript(action); true }
                ActionType.RUN_JS -> {
                    val r = runCatching { js.run(action.jsCode, hashMapOf()) }
                    r.exceptionOrNull()?.let { onAbnormal?.invoke("JS 执行失败：${it.message}") }
                    true
                }
                else -> executeSingle(action)
            }
            if (ok) anyOk = true
            val gap = if (action.fastRepeatMode) 0L else action.gapMs
            if (gap > 0 && (times == 0 || n < times - 1)) {
                delay(if (jitterEnabled) jitter.uniformDeltaMs(gap) else gap)
            }
            n++
        }
        return anyOk
    }

    private suspend fun runChildren(action: Action, script: Script): Boolean {
        val list = action.children.takeIf { it.isNotEmpty() } ?: return false
        val effective = if (action.limitCount in 1..list.size) list.take(action.limitCount) else list
        val ordered = when (action.order) {
            ListOrder.RANDOM -> effective.shuffled()
            ListOrder.PARALLEL -> effective   // 手势层面串行近似（系统手势本身串行）
            ListOrder.SEQUENTIAL -> effective
        }
        onLog("展开 ${ordered.size} 个子动作${if (action.order != ListOrder.SEQUENTIAL) "（${action.order}）" else ""}")
        val beforeHit = stats.hit; val beforeMiss = stats.miss; val beforeSkip = stats.skip
        runListeners(action.listeners.beforeList)
        var anyOk = false
        ordered.forEach { child -> if (child.type != ActionType.GOTO && runAction(child, script)) anyOk = true }
        runListeners(action.listeners.afterList)
        val gHit = stats.hit - beforeHit; val gMiss = stats.miss - beforeMiss; val gSkip = stats.skip - beforeSkip
        if (gHit == 0 && gMiss == 0) {
            onLog("本组 ${ordered.size} 个子动作全部跳过（无任何命中）")
        } else {
            onLog("本组 ${ordered.size} 个子动作完成：命中 $gHit、跳过 $gSkip、失败 $gMiss")
        }
        return anyOk
    }

    private suspend fun runSubScript(action: Action) {
        if (depth >= MAX_DEPTH) {
            onAbnormal?.invoke("子脚本运行路径过深（>$MAX_DEPTH 层），已中止")
            return
        }
        depth++
        try {
            // 子脚本由 ScriptStore 层加载后回调执行；此处经回调钩子解耦
            subScriptLoader?.invoke(action.scriptFile, action.runArgs)
        } finally {
            depth--
        }
    }

    // ------------------------------------------------------------ 条件判断

    private suspend fun evaluateCondition(cond: Condition): Boolean {
        // 组合条件：递归原生求值子条件。
        // （曾经让组合条件整体走纯表达式引擎，其原生兜底为 false，
        //  导致含图片/文字/颜色子条件的 COMBINE 永远不可能满足——
        //  "第一步就全部跳过"的重大嫌疑根因。）
        if (cond.kind == dev.nymph.auto.core.model.ConditionKind.COMBINE) {
            val results = cond.children.map { evaluateCondition(it) }
            val ok = when (cond.combine) {
                dev.nymph.auto.core.model.Combine.ALL -> results.all { it }
                dev.nymph.auto.core.model.Combine.ANY -> results.any { it }
                dev.nymph.auto.core.model.Combine.N -> results.count { it } >= cond.runCountLimit.coerceAtLeast(1)
            }
            return ok != cond.invert
        }
        // 视觉/节点类条件先在原生侧求值，结果注入 vars 再走表达式（组合条件）
        val native = when (cond.kind) {
            dev.nymph.auto.core.model.ConditionKind.APPEAR_IMAGE ->
                vision.imageExists(cond.imageData, cond.region, cond.imageSimilarity, cond.filters)
            dev.nymph.auto.core.model.ConditionKind.APPEAR_NODE ->
                vision.findNode(cond.nodeId, cond.nodeClass, cond.nodeText, cond.nodeDepthMin, cond.nodeDepthMax) != null
            // 文字/颜色找图找色：走视觉管线（对标自动精灵的文字与颜色条件）
            dev.nymph.auto.core.model.ConditionKind.APPEAR_TEXT ->
                vision.findTextNode(cond.text, cond.textRegex) != null
            dev.nymph.auto.core.model.ConditionKind.APPEAR_COLOR ->
                vision.findColor(cond.color, cond.colorSimilarity, cond.region, cond.coordX, cond.coordY) != null
            // 时间门：系统时间超过设定时刻才满足（对标 timeAfter）
            dev.nymph.auto.core.model.ConditionKind.AFTER_TIME ->
                cond.afterTimeMs > 0 && System.currentTimeMillis() >= cond.afterTimeMs
            else -> null
        }
        if (native != null) return native != cond.invert
        return evaluator.eval(cond, vars.snapshot()) { key -> runCounts[key] ?: 0 } != cond.invert
    }

    /** 条件类型的人话描述（失败日志用，直接告诉用户是哪类条件挂的）。 */
    private fun condDesc(cond: Condition): String = when (cond.kind) {
        dev.nymph.auto.core.model.ConditionKind.APPEAR_IMAGE -> "图片未出现"
        dev.nymph.auto.core.model.ConditionKind.APPEAR_TEXT -> "文字未出现"
        dev.nymph.auto.core.model.ConditionKind.APPEAR_COLOR -> "颜色未出现"
        dev.nymph.auto.core.model.ConditionKind.APPEAR_NODE -> "节点未出现"
        dev.nymph.auto.core.model.ConditionKind.AFTER_TIME -> "未到设定时间"
        dev.nymph.auto.core.model.ConditionKind.COMBINE ->
            "组合条件未满足（${cond.children.size} 个子条件）"
        dev.nymph.auto.core.model.ConditionKind.JS_EXPR -> "JS 表达式为假"
        dev.nymph.auto.core.model.ConditionKind.RANDOM -> "随机未中"
        dev.nymph.auto.core.model.ConditionKind.INTERVAL -> "间隔未到"
        dev.nymph.auto.core.model.ConditionKind.RUN_COUNT -> "运行次数条件未满足"
    }

    /** 条件重复检查（等待浮层数据源：上报"正在等待 X 已等待 Ns / 超时 Ms"）。 */
    private suspend fun repeatCheck(cond: Condition): Boolean {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val interval = cond.repeatCheckIntervalMs.coerceAtLeast(50L)
        val timeoutMs = if (cond.repeatCheckMax > 0) cond.repeatCheckMax * interval else 0L
        val desc = condDesc(cond)
        var tried = 0
        try {
            while (cond.repeatCheckMax == 0 || tried < cond.repeatCheckMax) {
                currentCoroutineContext().ensureActive()
                awaitIfPaused()
                onWaitStatus?.invoke(
                    WaitStatus(desc, android.os.SystemClock.elapsedRealtime() - t0, timeoutMs),
                )
                if (evaluateCondition(cond)) return true
                delay(interval)
                tried++
            }
            return false
        } finally {
            onWaitStatus?.invoke(null)
        }
    }

    // ------------------------------------------------------------ 单步动作派发

    /** 单步执行。@return true=成功（供 onActionOk/onActionFail 与组级判定）。 */
    private suspend fun executeSingle(action: Action): Boolean {
        val f = frame ?: run {
            onAbnormal?.invoke("无法获取屏幕尺寸（无障碍服务未连接或显示信息不可用），已中止")
            throw ScriptAbort("无法获取屏幕尺寸")
        }
        val (x, y) = resolveXY(action.x, action.y, action.unit, f)
        val (x2, y2) = resolveXY(action.x2, action.y2, action.unit, f)
        val jx = jitter(action.jitterPx, f.width)
        val jy = jitter(action.jitterPx, f.height)

        when (action.type) {
            ActionType.TAP -> return dispatch(gesture.planTap(x + jx, y + jy, action.holdMs))
            ActionType.LONG_PRESS -> return dispatch(gesture.planLongPress(x + jx, y + jy, action.holdMs))
            ActionType.MULTI_TAP -> {
                val planned = gesture.planMultiTap(x + jx, y + jy, action.holdMs, action.gapMs, action.times.coerceAtLeast(1))
                if (planned != null) return dispatch(planned)
                var ok = true
                repeat(action.times.coerceAtLeast(1)) {
                    if (!dispatch(gesture.planTap(x + jx, y + jy, action.holdMs))) ok = false
                    if (action.gapMs > 0) delay(action.gapMs)
                }
                if (!ok) onAbnormal?.invoke("多击执行失败")
                return ok
            }
            ActionType.SWIPE -> return dispatch(gesture.planSwipe(x + jx, y + jy, x2 + jx, y2 + jy, action.durationMs))
            ActionType.CURVE -> return dispatch(
                gesture.planCurve(
                    x, y,
                    resolveCoord(action.cx, f.width, action.unit, scriptRefW),
                    resolveCoord(action.cy, f.height, action.unit, scriptRefH),
                    x2, y2, action.durationMs,
                ),
            )
            ActionType.PINCH_OUT, ActionType.PINCH_IN -> return dispatch(
                gesture.planPinch(x, y, x2, y2, action.durationMs, action.type == ActionType.PINCH_IN),
            )
            ActionType.REPLAY -> {
                val pts = action.path.map { resolveXY(it.x, it.y, action.unit, f).let { (px, py) -> px + jx to py + jy } }
                val ok = gesture.dispatch(gesture.planReplay(pts, action.durationMs))
                if (!ok) onAbnormal?.invoke("手势回放失败")
                return ok
            }
            ActionType.MULTI_FINGER -> {
                val fingers = action.fingers.map { finger ->
                    finger.startDelayMs to finger.points.map { resolveXY(it.x, it.y, action.unit, f).let { (px, py) -> px to py } }
                }
                val planned = gesture.planMultiFinger(fingers, action.durationMs)
                if (planned == null) {
                    onAbnormal?.invoke("多指手势超出系统限制")
                    return false
                }
                return dispatch(planned)
            }
            ActionType.CLICK_IMAGE -> {
                val key = imageKey(action.imageData)
                val hit = withRetry(
                    target = "目标图片「$key」",
                    isImage = true,
                    find = { vision.findImage(action.imageData, action.region, action.imageSimilarity, 0.0, density().toDouble(), action.filters) },
                    diagnose = { vision.diagnoseImage(action.imageData, action.region, action.filters) },
                    threshold = action.imageSimilarity,
                )
                if (hit == null) {
                    onFail?.invoke(FailReason.COORD_MISS, "未找到目标图片：$key", currentStep)
                    onAbnormal?.invoke("未找到目标图片（已重试至超时）：$key")
                    return false
                }
                // 检查点闭环（裁定阶段 3.4）：同锚点命中位置漂移超预算 → 布局已变，
                // 直接失败引导定点重拾取，而不是悄悄挪 20px 继续点。
                // 受限档（secure/sensitive 页）不承诺闭环，跳过。
                if (CapabilityMatrix.closedLoopUsable(capabilityTier)) {
                    val last = anchorLast[key]
                    if (last != null) {
                        val dx = (hit.cx - last.first).toDouble()
                        val dy = (hit.cy - last.second).toDouble()
                        val d = kotlin.math.sqrt(dx * dx + dy * dy)
                        val over = drift.record(dx, dy)
                        if (over != null) {
                            val msg = "布局已变：$over（锚点「$key」）"
                            onLog("⚠ $msg")
                            onFail?.invoke(FailReason.COORD_MISS, msg, currentStep)
                            onAbnormal?.invoke(msg)
                            return false
                        }
                        if (d > 0.5) {
                            onLog("锚点「$key」漂移修正 ${"%.1f".format(d)}px（累计 ${"%.1f".format(drift.cumulative)}px）")
                        }
                    }
                    anchorLast[key] = hit.cx to hit.cy
                }
                return dispatch(gesture.planTap(hit.cx + action.offsetX, hit.cy + action.offsetY, action.holdMs))
            }
            ActionType.CLICK_TEXT -> {
                // 文字目标支持 /正则/ 字面量约定（与自动精灵一致）
                val regex = action.text.startsWith("/") && action.text.endsWith("/") && action.text.length > 2
                val hit = withRetry(
                    target = "目标文字「${action.text}」",
                    isImage = false,
                    find = { vision.findTextNode(action.text, regex) },
                )
                if (hit == null) {
                    onFail?.invoke(FailReason.COORD_MISS, "未找到目标文字：${action.text}", currentStep)
                    onAbnormal?.invoke("未找到目标文字（已重试至超时）：${action.text}")
                    return false
                }
                return dispatch(gesture.planTap(hit.centerX + action.offsetX, hit.centerY + action.offsetY, action.holdMs))
            }
            ActionType.CLICK_COLOR -> {
                val hit = withRetry(
                    target = "目标颜色 #%06X".format(action.color and 0xFFFFFF),
                    isImage = true,
                    find = { vision.findColor(action.color, action.colorSimilarity, action.region, action.coordX, action.coordY) },
                )
                if (hit == null) {
                    onFail?.invoke(FailReason.COORD_MISS, "未找到目标颜色 #%06X".format(action.color and 0xFFFFFF), currentStep)
                    onAbnormal?.invoke("未找到目标颜色（已重试至超时）")
                    return false
                }
                return dispatch(gesture.planTap(hit.first + action.offsetX, hit.second + action.offsetY, action.holdMs))
            }
            ActionType.CLICK_NODE -> {
                val hit = withRetry(
                    target = "目标节点 ${nodeDesc(action)}",
                    isImage = false,
                    find = { vision.findNode(action.nodeId, action.nodeClass, action.nodeText, action.nodeDepthMin, action.nodeDepthMax) },
                )
                if (hit == null) {
                    onFail?.invoke(FailReason.COORD_MISS, "未找到目标节点：${nodeDesc(action)}", currentStep)
                    onAbnormal?.invoke("未找到目标节点（已重试至超时）：${nodeDesc(action)}")
                    return false
                }
                return dispatch(gesture.planTap(hit.centerX + action.offsetX, hit.centerY + action.offsetY, action.holdMs))
            }
            ActionType.KEY -> return KeyMapper.perform(action.keyName)
            ActionType.INPUT -> {
                val ok = nodeFinder.setText(action.text)
                if (!ok) onAbnormal?.invoke("未找到输入框")
                return ok
            }
            ActionType.OPEN_APP, ActionType.CLOSE_APP -> return AppLauncher.run(action.packageName, action.restart)
            ActionType.SET_VAR -> { vars.set(action.varName, resolveVarValue(action)); return true }
            ActionType.CAPTURE_TO_VAR -> { captureToVar(action); return true }
            ActionType.WAIT -> { delay(action.waitMs.coerceAtLeast(0L)); return true }
            ActionType.TOAST -> { onLog("[提示] ${action.text}"); return true }
            ActionType.STOP -> { onAbnormal?.invoke("脚本已停止"); throw StopScript() }
            else -> return true
        }
    }

    private suspend fun captureToVar(action: Action) {
        val value: Any? = when (action.varType) {
            dev.nymph.auto.core.model.VarType.COORD, dev.nymph.auto.core.model.VarType.REGION ->
                vision.findImage(action.imageData, action.region, action.imageSimilarity, 0.0, density().toDouble(), action.filters)
                    ?.let { "${it.cx},${it.cy}" }
            dev.nymph.auto.core.model.VarType.NODE ->
                vision.findNode(action.nodeId, action.nodeClass, action.nodeText, action.nodeDepthMin, action.nodeDepthMax)
                    ?.let { mapOf("x" to it.centerX, "y" to it.centerY, "text" to it.text) }
            else -> null
        }
        vars.set(action.varName, value ?: "")
    }

    private fun resolveVarValue(action: Action): Any? {
        val expr = action.varValue.trim()
        return if (expr.startsWith("=")) {
            runCatching { js.eval(expr.drop(1), vars.snapshot()) }.getOrNull()
        } else expr
    }

    // ------------------------------------------------------------ 工具

    /** 模板标识：base64 太长，取长度 + 短 hash 供日志定位。 */
    private fun imageKey(b64: String): String =
        if (b64.isEmpty()) "（无模板数据）"
        else "${b64.length}B#${b64.hashCode().toUInt().toString(16).take(6)}"

    private fun nodeDesc(a: Action): String =
        listOf(
            a.nodeText.takeIf { it.isNotEmpty() }?.let { "文本=$it" },
            a.nodeId.takeIf { it.isNotEmpty() }?.let { "id=$it" },
            a.nodeClass.takeIf { it.isNotEmpty() }?.let { "class=$it" },
        ).filterNotNull().joinToString(" ").ifEmpty { "（无节点条件）" }

    /**
     * 点击类目标的轮询重试：首次未命中后在 retryWindowMs 内按 retryIntervalMs
     * 间隔重试，而不是"失去目标就罢工"秒跳。耗尽才记未命中 + dump 失败截图 +
     * 输出最佳匹配分数归因。
     */
    private suspend fun <T> withRetry(
        target: String,
        isImage: Boolean,
        find: suspend () -> T?,
        diagnose: (suspend () -> Double)? = null,
        threshold: Int = 0,
    ): T? {
        val t0 = android.os.SystemClock.elapsedRealtime()
        var attempt = 0
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                awaitIfPaused()
                val r = find()
                if (r != null) {
                    stats.hit++
                    if (attempt > 0) {
                        val ms = android.os.SystemClock.elapsedRealtime() - t0
                        onLog("$target 命中（第 ${attempt + 1} 次尝试，${ms}ms）")
                    }
                    return r
                }
                attempt++
                val elapsed = android.os.SystemClock.elapsedRealtime() - t0
                if (retryWindowMs <= 0 || elapsed >= retryWindowMs) {
                    stats.miss++
                    val sb = StringBuilder("$target 未命中（${attempt} 次尝试 / ${elapsed}ms，窗口 ${retryWindowMs}ms）")
                    if (isImage) {
                        dumpMissFrame(target)
                        val best = diagnose?.invoke() ?: -1.0
                        if (best >= 0) {
                            val th = threshold.coerceIn(1, 100) / 100.0
                            sb.append("；最佳 NCC ${"%.2f".format(best)} / 阈值 ${"%.2f".format(th)}")
                            sb.append(
                                when {
                                    best < 0.45 -> "（界面大概率没有该元素，或屏幕方向/分辨率与脚本错配）"
                                    best < th -> "（元素疑似在但匹配参数不佳：可重截模板或调低相似度）"
                                    else -> ""
                                },
                            )
                        }
                    }
                    onLog(sb.toString())
                    return null
                }
                // 等待浮层：上报"正在等待 X 已等待 Ns / 窗口 Mms"
                onWaitStatus?.invoke(WaitStatus(target, elapsed, retryWindowMs))
                delay(retryIntervalMs)
            }
        } finally {
            onWaitStatus?.invoke(null)
        }
    }

    /** 图片类重试耗尽：dump 当前屏幕帧到 debugDumpDir（限最近 5 张），返回路径或 null。 */
    private suspend fun dumpMissFrame(target: String): String? {
        val dir = debugDumpDir ?: return null
        val path = vision.dumpFrame(dir, target) ?: return null
        onLog("已保存失败现场截图：$path")
        RunLog.i("Script", "失败现场截图：$path")
        return path
    }

    private suspend fun dispatch(planned: GestureEngine.PlannedGesture): Boolean {
        if (!gesture.dispatch(planned)) {
            onAbnormal?.invoke("手势执行失败，已中止")
            return false
        }
        return true
    }

    private suspend fun runListeners(list: List<Action>) {
        list.forEach { l -> if (l.type != ActionType.GOTO) runAction(l, Script(), inListener = true) }
    }

    private suspend fun awaitIfPaused() {
        if (paused.value) paused.first { !it }
    }

    /** 坐标解析：% / dp / px + 参考分辨率映射（修复导入脚本换机错位）。 */
    private fun resolveXY(v: Double, v2: Double, unit: CoordUnit, f: Frame): Pair<Int, Int> {
        val x = resolveCoord(v, f.width, unit, scriptRefW)
        val y = resolveCoord(v2, f.height, unit, scriptRefH)
        return x to y
    }

    private var scriptRefW: Int = 0
    private var scriptRefH: Int = 0

    private fun resolveCoord(v: Double, size: Int, unit: CoordUnit, refSize: Int): Int {
        val raw = when (unit) {
            CoordUnit.PCT -> (v / 100.0 * (size - 1)).toInt()
            CoordUnit.PX -> {
                // 绝对像素：按参考分辨率等比映射到当前屏幕（无参考信息时直接用）
                if (refSize > 0) (v * size / refSize).toInt() else v.toInt()
            }
            CoordUnit.DP -> (v * density()).toInt()
        }
        return raw.coerceIn(0, size - 1)
    }

    private fun jitter(j: Int, size: Int): Int =
        if (j <= 0) 0 else Random.nextInt(-j, j + 1)

    private fun density(): Float =
        AutoClickService.live()?.resources?.displayMetrics?.density ?: 3f

    class StopScript : Exception()

    /** 致命错误：继续执行无意义（如屏幕尺寸不可用），中止整个脚本。 */
    class ScriptAbort(message: String) : Exception(message)

    companion object {
        const val MAX_DEPTH = 8
    }
}

/** 按键映射（IME 未启用时支持 7 个全局键；其余走 IME）。 */
object KeyMapper {
    fun perform(name: String): Boolean {
        val svc = AutoClickService.live() ?: return false
        val g = when (name) {
            "返回键" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
            "主页键" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
            "任务键" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
            "通知栏" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "电源键" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            else -> return false // 其余按键需 IME
        }
        return svc.global(g)
    }
}

/** 应用打开/关闭（显式 Intent + 包可见性已声明）。 */
object AppLauncher {
    fun run(pkg: String, restart: Boolean): Boolean {
        val ctx = AutoClickService.live() ?: return false
        return runCatching {
            val pm = ctx.packageManager
            val intent = pm.getLaunchIntentForPackage(pkg) ?: return false
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            if (restart) {
                val am = ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                am.killBackgroundProcesses(pkg)
            }
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
