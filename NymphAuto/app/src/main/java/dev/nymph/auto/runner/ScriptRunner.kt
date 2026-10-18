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

/**
 * 脚本执行器：动作 / 条件 / 监听 / 变量 / 跳转 / 子脚本 的统一编排。
 *
 * 关键语义（对齐自动精灵）：
 *  - 每个动作前检查运行条件（不满足则等待 condFailWait 后跳过）
 *  - 条件可配置"重复检查直到满足"（间隔 + 上限）
 *  - 监听动作 10 个时机
 *  - 重复次数 0 = 无限；乱序/同时模式
 *  - goto 按 label 跳转；子脚本深度 ≤ 8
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

    private val vars = VariableStore(js)
    private val evaluator = ConditionEvaluator(js)
    private val runCounts = mutableMapOf<String, Int>()
    private var frame: Frame? = null
    private var depth = 0

    suspend fun run(script: Script): Boolean {
        frame = AutoClickService.live()?.frame()
        if (frame == null) {
            onAbnormal?.invoke("无法获取屏幕尺寸（无障碍服务未连接或显示信息不可用）")
            return false
        }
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
        onLog("开始执行，共 ${actions.size} 组动作${if (script.repeatCount > 1) "，重复 ${script.repeatCount} 轮" else ""}")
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
                    if (script.repeatCount in 1..loops) return true
                    pc = 0
                    continue
                }
                val action = actions[pc]
                pc++
                when (action.type) {
                    ActionType.GOTO -> pc = labelIndex[action.label] ?: pc
                    else -> runAction(action, script)
                }
            }
        } catch (e: ScriptAbort) {
            // 致命错误（如屏幕尺寸不可用）：已由 onAbnormal 提示，中止并标记未完成
            return false
        }
    }

    // ------------------------------------------------------------ 单动作执行

    private suspend fun runAction(action: Action, script: Script, inListener: Boolean = false) {
        val desc = action.desc.takeIf { it.isNotEmpty() }?.let { "（$it）" } ?: ""
        val prefix = if (inListener) "[监听] " else ""
        if (action.disabled) {
            onLog("${prefix}跳过 ${action.type}$desc（已禁用）")
            return
        }
        onLog("${prefix}执行 ${action.type}$desc")
        runListeners(action.listeners.beforeAction)

        // 运行条件（含重复检查）
        val condOk = action.condition?.let { cond ->
            if (!evaluateCondition(cond)) {
                if (cond.repeatCheckUntilOk) repeatCheck(cond) else false
            } else true
        } ?: true

        if (condOk) {
            repeatActionBody(action, script)
            runCounts[action.desc] = (runCounts[action.desc] ?: 0) + 1
            runListeners(action.listeners.onActionOk)
        } else {
            onLog("${prefix}条件不满足，跳过 ${action.type}$desc")
            if (action.conditionFailWaitMs > 0) delay(action.conditionFailWaitMs)
            runListeners(action.listeners.onActionFail)
        }
        runListeners(action.listeners.afterAction)
    }

    private suspend fun repeatActionBody(action: Action, script: Script) {
        if (action.waitMs > 0 || action.randomWaitMs > 0) {
            delay(action.waitMs + if (action.randomWaitMs > 0) Random.nextLong(action.randomWaitMs + 1) else 0L)
        }
        var n = 0
        while (action.times == 0 || n < action.times) {
            currentCoroutineContext().ensureActive()
            awaitIfPaused()
            when (action.type) {
                ActionType.RUN_ACTIONS -> runChildren(action, script)
                ActionType.RUN_SCRIPT -> runSubScript(action)
                ActionType.RUN_JS -> {
                    val r = runCatching { js.run(action.jsCode, hashMapOf()) }
                    r.exceptionOrNull()?.let { onAbnormal?.invoke("JS 执行失败：${it.message}") }
                }
                else -> executeSingle(action)
            }
            if (action.gapMs > 0 && (action.times == 0 || n < action.times - 1)) delay(action.gapMs)
            n++
        }
    }

    private suspend fun runChildren(action: Action, script: Script) {
        val list = action.children.takeIf { it.isNotEmpty() } ?: return
        val effective = if (action.limitCount in 1..list.size) list.take(action.limitCount) else list
        val ordered = when (action.order) {
            ListOrder.RANDOM -> effective.shuffled()
            ListOrder.PARALLEL -> effective   // 手势层面串行近似（系统手势本身串行）
            ListOrder.SEQUENTIAL -> effective
        }
        onLog("展开 ${ordered.size} 个子动作${if (action.order != ListOrder.SEQUENTIAL) "（${action.order}）" else ""}")
        runListeners(action.listeners.beforeList)
        ordered.forEach { child -> if (child.type != ActionType.GOTO) runAction(child, script) }
        runListeners(action.listeners.afterList)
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

    /** 子脚本加载回调（app 层装配，避免 core/runner 直接依赖存储）。 */
    var subScriptLoader: (suspend (file: String, args: String) -> Unit)? = null

    // ------------------------------------------------------------ 条件判断

    private suspend fun evaluateCondition(cond: Condition): Boolean {
        // 视觉/节点类条件先在原生侧求值，结果注入 vars 再走表达式（组合条件）
        val native = when (cond.kind) {
            dev.nymph.auto.core.model.ConditionKind.APPEAR_IMAGE ->
                vision.imageExists(cond.imageData, cond.region, cond.imageSimilarity)
            dev.nymph.auto.core.model.ConditionKind.APPEAR_NODE ->
                vision.findNode(cond.nodeId, cond.nodeClass, cond.nodeText, cond.nodeDepthMin, cond.nodeDepthMax) != null
            // 文字/颜色找图找色：走视觉管线（对标自动精灵的文字与颜色条件）
            dev.nymph.auto.core.model.ConditionKind.APPEAR_TEXT ->
                vision.findTextNode(cond.text, cond.textRegex) != null
            dev.nymph.auto.core.model.ConditionKind.APPEAR_COLOR ->
                vision.findColor(cond.color, cond.colorSimilarity, cond.region) != null
            // 时间门：系统时间超过设定时刻才满足（对标 timeAfter）
            dev.nymph.auto.core.model.ConditionKind.AFTER_TIME ->
                cond.afterTimeMs > 0 && System.currentTimeMillis() >= cond.afterTimeMs
            else -> null
        }
        if (native != null) return native != cond.invert
        return evaluator.eval(cond, vars.snapshot()) { 0 } != cond.invert
    }

    private suspend fun repeatCheck(cond: Condition): Boolean {
        var tried = 0
        while (cond.repeatCheckMax == 0 || tried < cond.repeatCheckMax) {
            currentCoroutineContext().ensureActive()
            awaitIfPaused()
            if (evaluateCondition(cond)) return true
            delay(cond.repeatCheckIntervalMs.coerceAtLeast(50L))
            tried++
        }
        return false
    }

    // ------------------------------------------------------------ 单步动作派发

    private suspend fun executeSingle(action: Action) {
        val f = frame ?: run {
            onAbnormal?.invoke("无法获取屏幕尺寸（无障碍服务未连接或显示信息不可用），已中止")
            throw ScriptAbort("无法获取屏幕尺寸")
        }
        val (x, y) = resolveXY(action.x, action.y, action.unit, f)
        val (x2, y2) = resolveXY(action.x2, action.y2, action.unit, f)
        val jx = jitter(action.jitterPx, f.width)
        val jy = jitter(action.jitterPx, f.height)

        when (action.type) {
            ActionType.TAP -> dispatch(gesture.planTap(x + jx, y + jy, action.holdMs))
            ActionType.LONG_PRESS -> dispatch(gesture.planLongPress(x + jx, y + jy, action.holdMs))
            ActionType.MULTI_TAP -> {
                val planned = gesture.planMultiTap(x + jx, y + jy, action.holdMs, action.gapMs, action.times.coerceAtLeast(1))
                if (planned != null) dispatch(planned) else {
                    var ok = true
                    repeat(action.times.coerceAtLeast(1)) {
                        if (!gesture.dispatch(gesture.planTap(x + jx, y + jy, action.holdMs))) ok = false
                        if (action.gapMs > 0) delay(action.gapMs)
                    }
                    if (!ok) onAbnormal?.invoke("多击执行失败")
                }
            }
            ActionType.SWIPE -> dispatch(gesture.planSwipe(x + jx, y + jy, x2 + jx, y2 + jy, action.durationMs))
            ActionType.CURVE -> dispatch(
                gesture.planCurve(
                    x, y,
                    resolveCoord(action.cx, f.width, action.unit, scriptRefW),
                    resolveCoord(action.cy, f.height, action.unit, scriptRefH),
                    x2, y2, action.durationMs,
                ),
            )
            ActionType.PINCH_OUT, ActionType.PINCH_IN -> dispatch(
                gesture.planPinch(x, y, x2, y2, action.durationMs, action.type == ActionType.PINCH_IN),
            )
            ActionType.REPLAY -> {
                val pts = action.path.map { resolveXY(it.x, it.y, action.unit, f).let { (px, py) -> px + jx to py + jy } }
                if (!gesture.dispatch(gesture.planReplay(pts, action.durationMs))) onAbnormal?.invoke("手势回放失败")
            }
            ActionType.MULTI_FINGER -> {
                val fingers = action.fingers.map { finger ->
                    finger.startDelayMs to finger.points.map { resolveXY(it.x, it.y, action.unit, f).let { (px, py) -> px to py } }
                }
                val planned = gesture.planMultiFinger(fingers, action.durationMs)
                if (planned == null) onAbnormal?.invoke("多指手势超出系统限制") else dispatch(planned)
            }
            ActionType.CLICK_IMAGE -> {
                val hit = vision.findImage(action.imageData, action.region, action.imageSimilarity, 0.0, density().toDouble())
                if (hit == null) onAbnormal?.invoke("未找到目标图片") else
                    dispatch(gesture.planTap(hit.cx + action.offsetX, hit.cy + action.offsetY, action.holdMs))
            }
            ActionType.CLICK_TEXT -> {
                // 文字目标支持 /正则/ 字面量约定（与自动精灵一致）
                val regex = action.text.startsWith("/") && action.text.endsWith("/") && action.text.length > 2
                val hit = vision.findTextNode(action.text, regex)
                    ?: run { onAbnormal?.invoke("未找到目标文字"); null }
                if (hit != null) dispatch(gesture.planTap(hit.centerX + action.offsetX, hit.centerY + action.offsetY, action.holdMs))
            }
            ActionType.CLICK_COLOR -> {
                val hit = vision.findColor(action.color, action.colorSimilarity, action.region)
                if (hit == null) onAbnormal?.invoke("未找到目标颜色") else
                    dispatch(gesture.planTap(hit.first + action.offsetX, hit.second + action.offsetY, action.holdMs))
            }
            ActionType.CLICK_NODE -> {
                val hit = vision.findNode(action.nodeId, action.nodeClass, action.nodeText, action.nodeDepthMin, action.nodeDepthMax)
                if (hit == null) onAbnormal?.invoke("未找到目标节点") else
                    dispatch(gesture.planTap(hit.centerX + action.offsetX, hit.centerY + action.offsetY, action.holdMs))
            }
            ActionType.KEY -> KeyMapper.perform(action.keyName)
            ActionType.INPUT -> {
                val ok = nodeFinder.setText(action.text)
                if (!ok) onAbnormal?.invoke("未找到输入框")
            }
            ActionType.OPEN_APP, ActionType.CLOSE_APP -> AppLauncher.run(action.packageName, action.restart)
            ActionType.SET_VAR -> vars.set(action.varName, resolveVarValue(action))
            ActionType.CAPTURE_TO_VAR -> captureToVar(action)
            ActionType.WAIT -> delay(action.waitMs.coerceAtLeast(0L))
            ActionType.TOAST -> onLog("[提示] ${action.text}")
            ActionType.STOP -> { onAbnormal?.invoke("脚本已停止"); throw StopScript() }
            else -> Unit
        }
    }

    private suspend fun captureToVar(action: Action) {
        val value: Any? = when (action.varType) {
            dev.nymph.auto.core.model.VarType.COORD, dev.nymph.auto.core.model.VarType.REGION ->
                vision.findImage(action.imageData, action.region, action.imageSimilarity, 0.0, density().toDouble())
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

    private suspend fun dispatch(planned: GestureEngine.PlannedGesture) {
        if (!gesture.dispatch(planned)) onAbnormal?.invoke("手势执行失败，已中止")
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
