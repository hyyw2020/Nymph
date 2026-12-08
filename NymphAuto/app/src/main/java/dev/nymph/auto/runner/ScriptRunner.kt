package dev.nymph.auto.runner

import java.util.Locale
import dev.nymph.auto.core.editor.MismatchGuard
import dev.nymph.auto.core.editor.NodeFallback
import dev.nymph.auto.core.editor.SceneTrigger
import dev.nymph.auto.core.editor.SceneEvidence
import dev.nymph.auto.core.editor.SceneAssist
import dev.nymph.auto.core.model.TriggerMode
import dev.nymph.auto.core.expr.ConditionEvaluator
import dev.nymph.auto.core.expr.ExprEngine
import dev.nymph.auto.core.model.Action
import dev.nymph.auto.core.model.ActionType
import dev.nymph.auto.core.model.CoordUnit
import dev.nymph.auto.core.model.Combine
import dev.nymph.auto.core.model.Condition
import dev.nymph.auto.core.model.ConditionKind
import dev.nymph.auto.core.model.ListOrder
import dev.nymph.auto.core.model.LoopPolicy
import dev.nymph.auto.core.model.MatchEngine
import dev.nymph.auto.core.model.Region
import dev.nymph.auto.core.model.SceneClickResolution
import dev.nymph.auto.core.model.SceneFiringState
import dev.nymph.auto.core.model.SceneObservation
import dev.nymph.auto.core.model.SceneRule
import dev.nymph.auto.core.model.Script
import dev.nymph.auto.core.model.TargetPackages
import dev.nymph.auto.core.log.RunLog
import dev.nymph.auto.core.recorder.SceneGuard
import dev.nymph.auto.core.runner.CapabilityMatrix
import dev.nymph.auto.core.runner.CapabilityTier
import dev.nymph.auto.core.runner.DriftTracker
import dev.nymph.auto.core.runner.PollMode
import dev.nymph.auto.core.runner.AnnouncePolicy
import dev.nymph.auto.core.runner.HaltReport
import dev.nymph.auto.core.runner.RecognitionTuning
import dev.nymph.auto.core.runner.RestorePolicy
import dev.nymph.auto.core.runner.SceneFramePolicy
import dev.nymph.auto.core.runner.FailReason
import dev.nymph.auto.core.runner.JitterSampler
import dev.nymph.auto.core.runner.RunStats
import dev.nymph.auto.core.runner.StepTiming
import dev.nymph.auto.core.runner.WaitStatus
import dev.nymph.auto.core.visual.VisualConfig
import dev.nymph.auto.core.visual.VisualCue
import dev.nymph.auto.core.visual.VisualGeometry
import dev.nymph.auto.core.visual.VisualKind
import dev.nymph.auto.core.video.WaitGate
import dev.nymph.auto.core.vision.MotionPredictor
import dev.nymph.auto.core.vision.RoiExpr
import dev.nymph.auto.engine.AutoClickService
import dev.nymph.auto.engine.Frame
import dev.nymph.auto.engine.GestureEngine
import dev.nymph.auto.engine.NodeFinder
import dev.nymph.auto.engine.SceneDebugBox
import dev.nymph.auto.engine.TemplateSpec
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

// v3.0.0 fail-loud：面向用户的「不点击」原因节流参数。
private const val LOUD_SKIP_THROTTLE_MS = 2_000L
private const val LOUD_SKIP_MAX_KEYS = 64

// S3：画布编译产物的 Action.desc 前缀（值同编辑态画布产物的稳定 tag 常量）。
// 运行链按此前缀圈定「同一批编译产物」并按 actions 下标升序展开为 N 点位；
// 不在运行链引用任何画布模型符号，零引用断言保持成立。
private const val CANVAS_ACTION_TAG_LOCAL = "画布·"

/**
 * 脚本执行器：动作 / 条件 / 监听 / 变量 / 跳转 / 子脚本 的统一编排。
 *
 * 关键语义（对齐自动精灵）：
 *  - 每个动作前检查运行条件（不满足则等待 condFailWait 后跳过）
 *  - 条件可配置"重复检查直到满足"（间隔 + 上限）
 *  - 监听动作 10 个时机
 *  - 重复次数 0 = 无限；乱序/同时模式
 *  - goto 按 label 跳转；子脚本深度 ≤ 8
 *  - 中止条件（对标自动精灵 break）：每个动作前 / 组内子动作 / 重复迭代 /
 *    等待轮询处检查，载荷命中即刹停整个脚本（预期内中止，归因 ABORT_HIT）。
 *    已知平台限制：已注入系统的手势无法中途取消，中止在下一次检查点生效。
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

    /**
     * v3.0.0 fail-loud：把「本次不点击」从仅写日志升级为可见原因。
     *
     * 场景驱动是高频循环，同一原因可能每帧复现；这里按「原因键」做有界节流
     * （同一键 2 秒内只上报一次），既不刷屏，也保证无人值守时用户能看到
     * 「为什么没点」。onLog 仍逐帧记录，去重只针对面向用户的 onAbnormal 出口。
     */
    private val loudSkipLastAtMs = HashMap<String, Long>()

    /**
     * v3.2.3：同组派发的平台上限改用系统实测值。
     *
     * 旧实现写死 10 stroke / 60s；不同 OEM、折叠屏、车机的手势上限并不一致，
     * 写死值要么过于保守（能发的被降级），要么过于乐观（发出去被系统拒）。
     * getMax* 在异常环境退回编译期常量，保证行为不劣于旧版。
     */
    private fun maxStrokeCount(): Int = runCatching {
        android.accessibilityservice.GestureDescription.getMaxStrokeCount()
    }.getOrDefault(dev.nymph.auto.core.runner.GroupDispatch.MAX_STROKES)

    private fun maxGestureDurationMs(): Long = runCatching {
        android.accessibilityservice.GestureDescription.getMaxGestureDuration().toLong()
    }.getOrDefault(dev.nymph.auto.core.runner.GroupDispatch.MAX_GESTURE_MS)

    private fun failLoudSkip(key: String, msg: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        val last = loudSkipLastAtMs[key] ?: Long.MIN_VALUE
        if (now - last >= LOUD_SKIP_THROTTLE_MS) {
            loudSkipLastAtMs[key] = now
            onLog("⚠ $msg")
            onAbnormal?.invoke("⚠ $msg")
        }
        // 有界：超过上限清最旧的一半，避免长跑累积无界键。
        if (loudSkipLastAtMs.size > LOUD_SKIP_MAX_KEYS) {
            loudSkipLastAtMs.entries.sortedBy { it.value }.take(LOUD_SKIP_MAX_KEYS / 2)
                .forEach { loudSkipLastAtMs.remove(it.key) }
        }
    }

    // ---------------------------------------------------------------- v2.9.30 预告与终止
    //
    // 预告分级：只对「有落点」的动作生效，且已确认的重复循环零阻塞。
    // 这样高频循环的吞吐不被撤销窗口吃掉，而首次 / 新场景 / 高风险仍然逐步确认。
    // 详见 core.runner.AnnouncePolicy 的取值理由。

    /** 预告出口：需要阻塞的 FULL 级预告。null = 不预告（旧行为，零开销）。 */
    var onAnnounce: ((AnnouncePolicy.Decision, String) -> Unit)? = null

    /** 常驻「下一步」出口；空串表示清除。无阻塞，供悬浮面板常显。 */
    var onNext: ((String) -> Unit)? = null

    /** 本次是否为该脚本首次运行（决定首次预告窗口长度）。 */
    var firstRun: Boolean = false

    /** 从未完成处继续时的起始步（0-based）；用完即清零。 */
    var resumeFromPc: Int = 0

    /** 终止报告出口：说清为什么停、停在哪、能做什么。 */
    var onHalt: ((HaltReport.Report) -> Unit)? = null

    /** 撤销请求（由界面按钮置位）；每次 FULL 预告开始时清零。 */
    @Volatile
    var undoRequested: Boolean = false

    /** 用户显式标记为高风险的动作键（本进程内，不落盘、不改脚本格式）。 */
    val riskyActions: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private val confirmedActions = HashSet<String>()

    private val seenScenes = HashSet<Int>()

    private var lastFullEndAt = 0L

    /**
     * v2.9.1：执行前的**非阻断**界面风险提示（区别于 [onAbnormal] 的错误中止）。
     * 用户可继续运行，但必须被告知「同包名不等于同界面、被动录制无法还原页面」。
     * app 层接线为日志 + toast，确保告警真正送达而不是只写进脚本 description。
     */
    var onSceneNotice: ((String) -> Unit)? = null

    /**
     * v2.9.31：「疑似在场」持续未达阈值时升级为全局可见状态（面板 + 通知），
     * 不再静默轮询到用户手动停止。app 层复用通知三键，零新增权限。
     */
    var onSuspectedPresent: ((String) -> Unit)? = null

    /** 点击类动作未命中时的轮询重试窗口（毫秒）；0 = 不重试（保持旧秒跳行为）。 */
    var retryWindowMs: Long = 2000

    /**
     * v2.7.0 识别调度参数：默认 33ms 帧同步（旧版固定 300ms），可一键退回
     * [RecognitionTuning.LEGACY]。见 core.runner.RecognitionTuning 的能力边界（未验证项）说明。
     */
    var recognitionTuning: RecognitionTuning = RecognitionTuning()

    /** 旧字段保留兼容（RunnerService 历史接线），实际轮询间隔由 [recognitionTuning] 决定。 */
    var retryIntervalMs: Long = 300

    /** 每个模板目标独立跟踪运动，避免不同目标互相污染速度估计。 */
    private val motionByKey = HashMap<String, MotionPredictor>()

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

    // ---------------------------------------------------------------- v3.4.1 P3 四维打点
    //
    // 只取 SystemClock.elapsedRealtime() 差值，不在打点处写日志（避免打点开销污染
    // 被测时序）；每步在 runAction 边界 emit 一次给本回调，由外层决定是否记录。
    // 四维必须分开累计：wait=动作前、announce=预告阻塞、gesture=手势派发、gap=重复间隔。

    /** 单步四维耗时出口；null = 未接线（零开销，仅在边界仍做简单累加）。 */
    var onStepTiming: ((StepTiming) -> Unit)? = null

    private var stepNo = 0
    private var accWait = 0L
    private var accAnnounce = 0L
    private var accGesture = 0L
    private var accGap = 0L

    /** 进入一个新步骤：重置四维累加器。 */
    private fun beginStep(step: Int) {
        stepNo = step
        accWait = 0L
        accAnnounce = 0L
        accGesture = 0L
        accGap = 0L
    }

    /** 步骤边界 emit 一次。frameValid 取当前取帧状态，避免把截图冻结误判成慢。 */
    private fun emitStep(type: String) {
        val sink = onStepTiming ?: return
        sink(
            StepTiming(
                step = stepNo,
                type = type,
                waitMs = accWait,
                announceMs = accAnnounce,
                gestureMs = accGesture,
                gapMs = accGap,
                frameValid = vision.lastFrameFailure.isBlank(),
            ),
        )
    }

    /**
     * 动作失败且未配置 onActionFail 监听时是否暂停（对标自动精灵"失败即暂停"）。
     * 默认 false——我方策略是未命中年轮重试而非罢工；开启则复刻对方语义，
     * 且配置了失败监听时监听替代暂停（见 [handleActionFail]）。
     */
    var pauseOnFail: Boolean = false

    /**
     * 失败四类归因回调（裁定阶段 4）：分类 + 可读说明 + 顶层步号（1-based，0=监听/子级上下文）。
     * UI 据此给出对应动作，并能一键定位到失败步（定点重拾取的第一步）。
     */
    var onFail: ((FailReason, String, Int) -> Unit)? = null

    /** 子脚本加载回调（app 层装配，避免 core/runner 直接依赖存储）。 */
    var subScriptLoader: (suspend (file: String, args: String) -> Unit)? = null

    // ---- 动作可视化（v2.4.0）----
    // 数据来自本执行器即将派发的真实手势坐标，绝不从无障碍事件反推手指位置。
    // 两项默认值都保证「彻底关闭」：onVisualCue=null 时 visualize() 首行即返回，
    // 不产生任何回调、不增加任何延迟，与 v2.3.0 行为完全一致。
    /** 可视化配置提供者（由 RunnerService 从 SharedPreferences 注入，默认全关）。 */
    var visualConfigProvider: () -> VisualConfig = { VisualConfig() }

    /** 可视化 cue 出口；null = 未接线/关闭，所有可视化调用立即短路。 */
    var onVisualCue: ((VisualCue) -> Unit)? = null

    /**
     * v2.9.15 / A5：场景调试覆盖层出口。每轮每规则一个 [SceneDebugBox]（ROI 框 +
     * 命中颜色 + score + 落点 + 决策）。null = 调试开关关闭，短路零开销。
     * 由 RunnerService 从 SharedPreferences 的 debug 开关接线；关闭时不产生任何回调、
     * 不增加任何延迟，与 v2.9.14 行为一致。
     */
    var onSceneDebug: ((List<SceneDebugBox>) -> Unit)? = null

    /** 上一轮可观测摘要（用于 UI 日志节流：状态不变不重复刷屏）。 */
    private var lastSceneSummary: String = ""

    /** v2.9.28：本次场景监视累计判定帧数（心跳与收尾总结的证据口径）。 */
    private var sceneFrameCount = 0L

    /** 上次写出逐帧明细的时刻（elapsedRealtime），0 = 尚未写出。 */
    private var lastSceneLogAt = 0L

    /** 上次写出逐帧明细时的累计帧数，用于计算本周期实际判定帧数。 */
    private var lastSceneLogFrame = 0L

    /** 上次刷新等待浮层的时刻，避免逐帧更新界面文本。 */
    private var lastWaitStatusAt = 0L

    private var cueSeq = 0L
    private var totalSteps = 0

    /**
     * 进度心跳（elapsedRealtime）。每个顶层动作开始/结束时刷新，
     * 供 RunnerService 的看门狗区分「脚本在正常推进」与「协程已卡死」。
     * volatile：看门狗在另一条协程读，写入在脚本线程。
     */
    @Volatile
    var lastProgressAt: Long = android.os.SystemClock.elapsedRealtime()
        private set

    /** 当前步的可读描述（卡死时写进日志，便于定位是哪一步）。 */
    @Volatile
    var currentStepDesc: String = ""
        private set

    private fun pulse(desc: String = "") {
        lastProgressAt = android.os.SystemClock.elapsedRealtime()
        if (desc.isNotEmpty()) currentStepDesc = desc
    }

    /**
     * 变量表（JS API 与条件求值共用）。
     * 公开引用：RunnerZdjlApi 的 zdjl.vars / JS 读写都落在这一张表上。
     */
    val vars = VariableStore(js)
    private val evaluator = ConditionEvaluator(js)

    /**
     * v2.9.35：zdjl.check() 经由 runBlockingSync 在 Default 线程上调，若被查条件
     * 是 JS_EXPR，绝不能重入主 QuickJS runtime（同一 ptr 被两线程持有 = native 数据
     * 竞争/未定义行为）。此隔离求值器用纯 JVM 内存引擎求值，只服务 check 回调路径，
     * 与主 runtime 物理隔离；复杂 JS 会降级（SimpleExpr 能力内），换取 native 安全。
     */
    private val checkEvaluator = ConditionEvaluator(InMemoryEngine())
    private val runCounts = mutableMapOf<String, Int>()
    private var frame: Frame? = null
    private var depth = 0
    private val stats = RunStats()
    private var scriptStartAt = 0L

    /** 连续「重试窗口耗尽仍未命中」次数：无限循环里全失败时用于空转降频。 */
    private var consecutiveMiss = 0
    /** 同一失败目标本次运行已 dump 的现场张数（防止无限循环反复压缩写盘）。 */
    private val missDumpCounts = HashMap<String, Int>()

    /** 当前执行的脚本（zdjl.check 按动作描述查找条件用）。 */
    private var currentScript: Script? = null

    // ---- 裁定阶段 3.4：检查点闭环 + 漂移预算 ----
    private var jitter: JitterSampler = JitterSampler()
    private val drift = DriftTracker()
    /** 锚点模板 → 上次命中位置（同模板连续命中位置差即漂移）。 */
    private val anchorLast = HashMap<String, Pair<Int, Int>>()

    /** 当前顶层步号（1-based；失败定位用，0=监听/子级上下文）。 */
    private var currentStep = 0

    suspend fun run(script: Script): Boolean {
        // v2.9.14 范式分流：场景驱动脚本改走「场景命中 → 触发」事件循环，
        // 不再进入下面 pc++ 顺序推进的动作链。老脚本 sceneDriven=false 时
        // 这一行恒为 false，原有顺序执行语义逐字不变（391 单测零回归）。
        if (script.sceneDriven) return runSceneDriven(script)
        currentScript = script
        frame = AutoClickService.live()?.frame()
        if (frame == null) {
            onAbnormal?.invoke("无法获取屏幕尺寸（无障碍服务未连接或显示信息不可用）")
            return false
        }
        warnIfOrientationMismatch(script)
        if (!checkStartScene(script)) return false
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
        totalSteps = actions.size
        stats.reset()
        consecutiveMiss = 0
        missDumpCounts.clear()
        scriptStartAt = android.os.SystemClock.elapsedRealtime()
        jitter = JitterSampler(jitterSeed)
        drift.reset()
        anchorLast.clear()
        motionByKey.clear()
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
        // v2.9.30：从未完成处继续。步号越界时退回从头，宁可重跑也不越界。
        var pc = resumeFromPc.coerceIn(0, actions.size).also { resumeFromPc = 0 }
        try {
            while (true) {
                kotlin.coroutines.coroutineContext.ensureActive()
                awaitIfPaused()
                // v2.9.35：此前 frame 只在 run() 启动时取一次，顺序链全程复用过期帧——
                // 运行中旋转屏幕/显示尺寸变化时，PCT 坐标按旧宽高换算、模板尺度按旧
                // refDpi 比例，落点系统性错位。每轮刷新（与 runSceneDriven:532 一致），
                // 方向无关换算在 resolveXY/imageScale 内按当前帧实时进行。
                AutoClickService.live()?.frame()?.let { frame = it }
                if (pc >= actions.size) {
                    // v2.9.4：空脚本 + 无限循环曾在此处无限空转 —— pc 永远 >= 0、
                    // repeatCount=0 永远不满足结束条件，协程不结束、afterScript
                    // 不执行、通知常驻。空脚本没有可回放动作，直接正常收尾。
                    if (actions.isEmpty()) return true
                    loops++
                    if (script.repeatCount > 1) {
                        onLog("第 $loops/${script.repeatCount} 轮完成：已执行 ${stats.executed} 步，${stats.resultText()}")
                    }
                    // 负 repeatCount（手写 JSON）此前被 in 1..loops 判成无限循环；
                    // 统一交给 core LoopPolicy 归一，边界由 core 单测锁死。
                    if (LoopPolicy.isFinished(loops, script.repeatCount)) return true
                    pc = 0
                    continue
                }
                val action = actions[pc]
                pc++
                currentStep = pc
                // v2.9.1：顶层动作组计数。此前 stats 只在查找类命中/失败时自增，
                // 纯 SWIPE 脚本整轮跑完仍报「命中 0、跳过 0、失败 0」，用户误以为
                // 脚本没执行。executed 由主循环无条件自增，反映真实执行步数。
                stats.executed++
                beginStep(currentStep) // P3：进入新步骤，重置四维累加器
                pulse(action.desc.ifBlank { action.type.name })
                // 中止条件（对标自动精灵 break）：每个动作前检查，命中即刹停。
                // 含 GOTO（否则纯跳转循环永远等不到检查点）。
                script.abortCondition?.let { evaluateCondition(it, "") }
                when (action.type) {
                    ActionType.GOTO -> pc = labelIndex[action.label] ?: pc
                    else -> runAction(action, script)
                }
                emitStep(action.type.name) // P3：步骤边界统一 emit 一次
            }
        } catch (e: AbortHit) {
            // 中止条件命中（对标自动精灵 break）：预期内停止。
            // 已由 evaluateCondition 记日志 + onFail(ABORT_HIT) 归因，
            // 这里收尾（afterScript 监听与总结在 finally 执行）并标记未跑完。
            onLog(e.message ?: "中止条件命中，脚本中止")
            // v2.9.30：中止条件是用户设定的，停在哪一步要说清楚，并给「从这步继续」。
            emitHalt(HaltReport.Kind.USER_STOP, e.message ?: "中止条件命中")
            return false
        } catch (e: ScriptAbort) {
            // 致命错误（如屏幕尺寸不可用）：已由 onAbnormal 提示，中止并标记未完成
            // 脚本自身有错，继续只会重复失败，因此不给恢复入口。
            emitHalt(HaltReport.Kind.SCRIPT_ERROR, e.message ?: e.javaClass.simpleName)
            return false
        } finally {
            onWaitStatus?.invoke(null) // 清除等待浮层
            runListeners(script.listeners.afterScript)
            if (script.repeatCount != 1 || pc > 0) {
                onLog(roundSummary(loops + 1, script.repeatCount, final = true))
            }
        }
    }

    /**
     * v2.9.15 **场景驱动执行**（消除「步骤」概念的核心，回应「什么场景出现了，
     * 该触发某个高精度位置的点击或者动作」）。
     *
     * 与 [run] 的顺序链本质区别：这里没有 `pc++`，不按索引顺序推进动作。每轮
     * **一次抓帧共享给全部规则**（A6），每条规则用稳定局部锚点在搜索 ROI 内匹配，
     * 得到带分数/位置的观测；[SceneTrigger.planSceneFiringStateful] 用带状态调度
     * （三种 triggerMode / 迟滞 / cooldown / retryTimeout / 仲裁 / 同轮 K 上限）挑出
     * 该触发的规则；命中规则用**相对匹配坐标 + 二次校验**校正真实落点（A2）。
     *
     * ## v2.9.15 相对 v2.9.14 的四处修正
     *  - **A1 根因**：模板从「整块 ROI」换成「稳定局部锚点」，ROI 退回搜索范围 +
     *    动态掩码，切断「点击改变 ROI → 判消失 → 判再现 → 边沿再点火」自激振荡。
     *  - **A2 落点**：命中后不再用裸绝对坐标，改用匹配中心 + 相对偏移；偏离预期
     *    超阈值判「场景疑似错位」不点（相较无校验触发更安全）。
     *  - **A3 调度**：布尔边沿升级为带状态纯函数，retryTimeout 修「点击未使场景
     *    消失即持续停滞」P0，cooldown 抑制连点，K 上限限制单轮多弹窗触发次数。
     *  - **A4 fail-closed**：无可用画面模板时**不再回退 `pc++` 顺序链**（那恰恰变回
     *    用户最反对的「无画面校验的顺序触发」），改为该规则不触发 + 日志/状态显式提示，
     *    或整脚本无一条门控时明确中止。不误报等待状态。
     *
     * 只在 `Script.sceneDriven=true` 时进入；老脚本走 [run] 的 `pc++` 链，零回归。
     * v2.9.14 过渡格式（`sceneRule=null` 但仍带 APPEAR_IMAGE 门控）按兼容语义执行：
     * 用默认 `SceneRule()`（ON_APPEAR、无迟滞/冷却/重试）+ 绝对坐标，行为与旧版一致。
     */
    private suspend fun runSceneDriven(script: Script): Boolean {
        currentScript = script
        frame = AutoClickService.live()?.frame()
        if (frame == null) {
            onAbnormal?.invoke("无法获取屏幕尺寸（无障碍服务未连接或显示信息不可用）")
            return false
        }
        warnIfOrientationMismatch(script)
        if (!checkStartScene(script)) return false
        scriptRefW = script.refWidth
        scriptRefH = script.refHeight
        script.variables.forEach { v -> vars.declare(v.name, v.type, v.expression, v.value) }
        val actions = script.actions
        if (actions.isEmpty()) {
            onAbnormal?.invoke("脚本为空，已中止")
            return false
        }
        totalSteps = actions.size
        stats.reset()
        consecutiveMiss = 0
        missDumpCounts.clear()
        scriptStartAt = android.os.SystemClock.elapsedRealtime()
        jitter = JitterSampler(jitterSeed)
        drift.reset()
        anchorLast.clear()
        motionByKey.clear()

        // S3（ADR-074 确认 1/2）：规则槽位 = 挂了门控的 Action 子集。
        // - 单 APPEAR_IMAGE 门控：1 槽 → 1 spec（老行为逐字不变）。
        // - COMBINE 合取门控：1 槽 → m 条 spec（children 逐条展开，进同一次 findTemplates/同帧）。
        // - 无 condition 的 Action（画布 N−1 点位）：不进 rules/specs、不参与 planSceneFiringStateful，
        //   命中后由载体按 desc tag + 下标升序展开、共享载体同帧观测。
        // 关键：rules/observations/state 数组一律按「槽位」索引，槽位→Action 下标用 ruleActions 映射。
        // v3.0.3 S4：整图缩放 NCC 基线（脚本级 globalFingerprint = assets 里的整帧底图 key）。
        // 编辑态画布保存时写入；运行态只读脚本级字段与 assets，不读 script.canvas（零引用断言）。
        val wholeFrameBaselineB64 = script.globalFingerprint.takeIf { it.isNotBlank() }
            ?.let { script.assets[it] }.orEmpty()
        val (rd, cd) = imageScale()
        val ruleActions = ArrayList<Int>()                  // slot -> action index
        val rules = ArrayList<SceneRule>()                  // slot
        val evidence = ArrayList<SceneEvidence.Evidence>()  // slot
        val specs = ArrayList<TemplateSpec>()               // flat: 1 门控槽 -> m spec
        val ruleSpecStart = ArrayList<Int>()                // slot -> 首个 spec 下标
        val ruleSpecCount = ArrayList<Int>()                // slot -> spec 条数（1 或 m）
        val ruleCombines = ArrayList<Combine?>()            // slot -> 合取方式（null=单门控）
        val ruleMinCounts = ArrayList<Int>()                // slot -> N 组合阈值
        for (aIdx in actions.indices) {
            val a = actions[aIdx]
            val gate = SceneTrigger.sceneGateOf(a)
            val templates = SceneTrigger.gateTemplatesOf(a)
            // 无门控：画布 N−1 点位与其它 ungated Action 都不进规则集（S3 确认 3）。
            if (gate == null || templates.isEmpty()) continue
            val rule = a.sceneRule ?: SceneRule()   // 默认 = ON_APPEAR / 绝对坐标 / 无冷却重试
            // v2.9.31：装配期证据优先取 SceneRule 新字段；缺省时从 Action 的
            // color / colorSimilarity / region 回填（v2.9.21 起装配本就写过这三个
            // 字段），使存量脚本升级后同样进入同源判据，不必重新拾取。
            val evColor = if (rule.colorArgb != 0) rule.colorArgb else a.color.toInt()
            val evTol = if (rule.colorTolerance > 0) rule.colorTolerance
                else if (a.color != 0L) a.colorSimilarity else 0
            val evRoi = rule.convergedRoi ?: a.region.takeIf { !SceneAssist.isEmptyRoi(it) }
            val pick = SceneEvidence.recoverPickPoint(rule)
            val ev = SceneEvidence.Evidence(
                colorArgb = evColor,
                colorTolerance = evTol,
                convergedRoi = evRoi,
                srcW = rule.templateSrcW,
                srcH = rule.templateSrcH,
                streak = rule.evidenceStreak.coerceAtLeast(1),
            )
            val slot = rules.size
            ruleActions.add(aIdx)
            rules.add(rule)
            evidence.add(ev)
            ruleSpecStart.add(specs.size)
            val isCombine = gate.kind == ConditionKind.COMBINE
            templates.forEachIndexed { ti, t ->
                specs.add(
                    TemplateSpec(
                        templateB64 = t.imageData,
                        // 合取子模板各自用自己的 region / 阈值 / 滤镜（m 个独立特征框）；
                        // 单门控沿用原逻辑（有 sceneRule 时取 rule.searchRoi/similarity）。
                        region = if (isCombine) t.region
                                 else if (a.sceneRule != null) rule.searchRoi else RoiExpr.resolveRegion(t.region),
                        minSimilar = if (isCombine) t.imageSimilarity
                                     else if (a.sceneRule != null) rule.similarity else t.imageSimilarity,
                        filters = t.filters,
                        refDpi = rd, curDensity = cd,
                        maskRects = rule.maskRects,
                        templateSrcW = rule.templateSrcW,
                        templateSrcH = rule.templateSrcH,
                        pickXPct = pick.first,
                        pickYPct = pick.second,
                        colorArgb = evColor,
                        colorTolerance = evTol,
                        convergedRoi = evRoi,
                        evidenceStreak = ev.streak,
                        pickRotation = rule.pickRotation,
                        // v3.2.3：第 0 条是锚点（决定落点/几何基准），STRUCT 无位置
                        // → 锚点恒走 NCC；其余合取子特征按自身 matchEngine 判分。
                        matchEngine = if (isCombine && ti > 0) t.matchEngine else MatchEngine.NCC,
                    ),
                )
            }
            ruleSpecCount.add(templates.size)
            ruleCombines.add(if (isCombine) gate.combine else null)
            ruleMinCounts.add(if (isCombine) gate.runCountLimit else 1)
        }
        val gated = specs.count { it.templateB64.isNotBlank() }

        // A4 fail-closed：一条带画面门控的规则都没有 → 明确中止，不回退至无画面校验的顺序触发。
        if (gated == 0) {
            onLog("⚠ 场景驱动脚本没有任何可用画面模板（截图能力不可用 / 未拾取稳定锚点）：" +
                "已 fail-closed —— 不触发任何动作、不回退至无画面校验的顺序触发。请重新拾取坐标或检查无障碍截图")
            onAbnormal?.invoke("场景驱动缺画面模板，已停止（未回退至无画面校验的顺序触发）")
            onWaitStatus?.invoke(
                WaitStatus("场景画面模板缺失（fail-closed）", 0L, 0L),
            )
            return false
        }
        // S3：一条规则可挂 m 条 spec（合取），所以规则数用 rules.size、模板数用 gated。
        val conjunctionRules = ruleCombines.count { it != null }
        val canvasFollowers = actions.size - rules.size   // N−1 点位等 ungated：不进规则、由载体展开
        // v2.9.28：监视节拍绑定帧同步档位，不再复用 WaitGate 的慢场景常量。
        val frameIntervalMs = SceneFramePolicy.frameIntervalMs(
            recognitionTuning.pollMode, recognitionTuning.intervalMs,
        )
        onLog("开始监视 ${rules.size} 条场景触发规则（$gated 条模板、$conjunctionRules 条合取门控" +
            (if (canvasFollowers > 0) "，$canvasFollowers 条点位由载体按序展开、不独立触发" else "") + "）：" +
            "逐帧判定（${frameIntervalMs}ms 帧同步，每帧全判 ${rules.size} 条规则）· " +
            "一轮一帧共享 · 带状态触发（迟滞/冷却/重试/仲裁）· 同轮最多 ${script.sceneMaxFiringPerRound} 条 · " +
            "按场景出现触发对应高精度动作，不按步骤顺序；" +
            LoopPolicy.sceneDrivenNotice())
        RunLog.i("Runner", "场景驱动：rules=${rules.size} specs=$gated 合取=$conjunctionRules 跟随点位=$canvasFollowers " +
            "K=${script.sceneMaxFiringPerRound} 帧同步=${frameIntervalMs}ms 一轮一帧")
        runListeners(script.listeners.beforeScript)

        var state = SceneFiringState()
        lastSceneSummary = ""
        sceneFrameCount = 0L
        lastSceneLogAt = 0L
        lastSceneLogFrame = 0L
        lastWaitStatusAt = 0L
        var firedRounds = 0
        // S3：m 条合取子模板各自独立判据，故逐 spec 状态数组按 specs.size 索引；
        // 规则→spec 映射用 ruleSpecStart[slot]（合取取第 0 条子模板作锚，承载落点几何）。
        // v2.9.26：每条规则每次运行的 miss 现场帧只存第一张，避免常驻监视刷盘。
        val sceneMissDumped = BooleanArray(specs.size)
        // v2.9.20 重新发版：连续落点偏差按规则独立计数，为单次运行局部状态，不跨脚本实例保留。
        val mismatchTracker = MismatchGuard.Tracker()
        // v2.9.31 同源判据运行期状态（单次运行局部，不落盘）：
        // 连续疑似帧数 / 上次有效落点 / 是否已升级告警。
        val suspectStreak = IntArray(specs.size)
        val lastValid = arrayOfNulls<SceneObservation>(specs.size)
        val suspectedAlerted = BooleanArray(specs.size)
        // v2.9.44：本轮由无障碍节点 fallback 命中的规则槽位（落点走节点中心、免 NCC 相对校验）。
        val nodeFiredThisRound = BooleanArray(rules.size)

        /**
         * v2.9.44 节点 fallback：截图失败 / NCC 未命中且规则装配了语义节点时，
         * 零截图查无障碍节点树，命中即构造等价的「场景在场」观测与 NODE 判定。
         * 不改 NCC 成功路径；节点树读取异常一律 fail-closed（返回 null）。
         */
        fun tryNodeFallback(i: Int): Pair<SceneObservation, SceneEvidence.Verdict>? {
            val rule = rules[i]
            if (!NodeFallback.applicable(rule)) return null
            val hit = runCatching {
                nodeFinder.find(rule.nodeViewId, rule.nodeClass, rule.nodeText, 0, 0)
            }.getOrNull() ?: return null
            val fw = frame?.width ?: 0
            val fh = frame?.height ?: 0
            if (fw <= 0 || fh <= 0) return null
            val signal = NodeFallback.NodeSignal(
                hit.text, hit.viewId, hit.className, hit.centerX, hit.centerY,
            )
            if (!NodeFallback.matches(signal, rule)) return null
            val obs = NodeFallback.toObservation(signal, fw, fh)
            if (!obs.present) return null
            nodeFiredThisRound[i] = true
            val verdict = SceneEvidence.Verdict(
                true, obs.cxPx, obs.cyPx, SceneEvidence.Tier.NODE,
                "无障碍节点命中（截图通道不可用或 NCC 未命中）", false, false, false, false,
            )
            return obs to verdict
        }

        // 约 1.5s 的连续疑似帧数；按实际帧同步档位折算，最低 3 帧。
        val suspectAlertFrames = (1500L / frameIntervalMs.coerceAtLeast(1L)).toInt().coerceAtLeast(3)
        // v2.9.32 方向无关：监听方向变化并重标定，绝不因旋转中止。
        // 首帧方向未定时用 -1，第一帧只记录不重置；之后每次方向改变清掉跨帧瞬态证据，
        // 避免上一方向遗留的疑似连续帧 / 上次有效落点污染新方向的判定。
        var lastRotation = -1
        try {
            while (true) {
                kotlin.coroutines.coroutineContext.ensureActive()
                awaitIfPaused()
                // v2.9.32：刷新帧信息，使旋转检测与 resolveXY 的百分比→像素换算
                // 始终基于当前显示几何（frame 在启动时取一次，旋转后会过期）。
                AutoClickService.live()?.frame()?.let { frame = it }
                val nowRotation = frame?.rotation?.let {
                    dev.nymph.auto.core.runner.OrientationTransform.norm(it)
                } ?: -1
                if (lastRotation >= 0 && nowRotation >= 0 && nowRotation != lastRotation) {
                    suspectStreak.fill(0)
                    suspectedAlerted.fill(false)
                    for (i in lastValid.indices) lastValid[i] = null
                    val label = if (nowRotation == 1 || nowRotation == 3) "横屏" else "竖屏"
                    onLog("屏幕方向已切换至$label：按新方向重标定坐标，脚本继续执行")
                    RunLog.i("Runner", "方向变化 $lastRotation -> $nowRotation：已重置跨帧瞬态证据并继续")
                }
                if (nowRotation >= 0) lastRotation = nowRotation
                script.abortCondition?.let { evaluateCondition(it, "") }

                val nowMs = android.os.SystemClock.elapsedRealtime()
                val roundStartMs = nowMs
                nodeFiredThisRound.fill(false)
                sceneFrameCount++
                // A6 一轮一帧 + v2.9.28 逐帧：每轮强制抓新帧，N 条规则共享同一帧全判，
                // 不复用帧缓存里的旧画面，也不因固定休眠把短暂出现的场景整段跳过。
                val matches = vision.findTemplates(
                    specs, freshFrame = true, currentRotation = nowRotation.coerceAtLeast(0),
                    wholeFrameBaselineB64 = wholeFrameBaselineB64,
                    wholeFrameMethod = script.globalMethod,
                    wholeFrameSimilarity = script.globalVerifySimilarity,
                )
                val observations = ArrayList<SceneObservation>(rules.size)
                val verdicts = ArrayList<SceneEvidence.Verdict>(rules.size)
                // 单条子模板 → 一条原始观测（纯函数式，逐 spec 索引状态）。合取与单门控共用。
                fun assessSpec(specIdx: Int): Pair<SceneObservation, SceneEvidence.Verdict> {
                    val m = matches.getOrNull(specIdx)
                    val thr = specs[specIdx].minSimilar / 100.0
                    if (m == null) {
                        // 抓帧失败 / 模板解码失败：本子条件 fail-closed（A4），标 invalid 冻结状态机。
                        suspectStreak[specIdx] = 0
                        return SceneObservation(present = false, valid = false) to SceneEvidence.Verdict(
                            false, -1, -1, SceneEvidence.Tier.NONE,
                            "本轮无匹配结果", false, false, false, false,
                        )
                    }
                    val suspect = SceneEvidence.isSuspect(m.present, m.score, thr) && m.bestCxPx >= 0
                    suspectStreak[specIdx] = if (suspect) suspectStreak[specIdx] + 1 else 0
                    val v = SceneEvidence.assess(
                        evidence[specIdx],
                        SceneEvidence.Frame(
                            hit = m.present, score = m.score, cxPx = m.cxPx, cyPx = m.cyPx,
                            bestCxPx = m.bestCxPx, bestCyPx = m.bestCyPx,
                            frameW = m.frameW, frameH = m.frameH,
                            observedArgb = m.observedArgb,
                            suspectStreak = suspectStreak[specIdx], geometryOk = m.geometryOk,
                        ),
                        thr,
                    )
                    val obs = SceneObservation(
                        v.present, m.score, v.cxPx, v.cyPx, m.frameW, m.frameH,
                        valid = m.score >= 0.0,
                    )
                    return obs to v
                }

                for (r in rules.indices) {
                    val start = ruleSpecStart[r]
                    val count = ruleSpecCount[r]
                    val combine = ruleCombines[r]
                    val label = actions[ruleActions[r]].desc.ifBlank { "规则 ${r + 1}" }
                    if (combine != null && count > 1) {
                        // S3 合取：m 条子模板各自同帧求值（matches 已一次 findTemplates 产出），
                        // 再聚合为 1 条载体观测。frame() 全程恰好 1 次（确认 2）。
                        val children = ArrayList<SceneObservation>(count)
                        for (k in 0 until count) {
                            val (childObs, childVerdict) = assessSpec(start + k)
                            children.add(childObs)
                            verdicts.add(childVerdict)
                            // 逐子模板的疑似升级告警（条款 6）。
                            val si = start + k
                            if (suspectStreak[si] >= suspectAlertFrames && !suspectedAlerted[si]) {
                                suspectedAlerted[si] = true
                                val msg = "特征${k + 1}疑似失效：连续 ${suspectStreak[si]} 帧疑似在场但未达阈值"
                                onLog("⚠ $msg")
                                RunLog.w("Runner", msg)
                                onSuspectedPresent?.invoke(msg)
                            }
                        }
                        val agg = SceneTrigger.aggregateObservations(children, combine, ruleMinCounts[r])
                        // v2.9.44：合取整体未命中且锚规则装配了语义节点 → 节点 fallback。
                        val fb = if (!agg.present) tryNodeFallback(r) else null
                        if (fb != null) {
                            verdicts[verdicts.size - count] = fb.second
                            observations.add(fb.first)
                            RunLog.i("Runner", "场景「$label」合取未全中，改由无障碍节点判定：在场")
                        } else {
                            observations.add(agg)
                            if (agg.present && agg.cxPx >= 0) {
                                lastValid[start] = agg
                                suspectedAlerted[start] = false
                            }
                        }
                    } else {
                        // 单门控（含 N=1 的画布、老脚本）：沿用原逐规则逻辑，逐字同旧版。
                        val (obs, v) = assessSpec(start)
                        val fb = if (!obs.present) tryNodeFallback(r) else null
                        if (fb != null) {
                            verdicts.add(fb.second)
                            observations.add(fb.first)
                            RunLog.i("Runner", "场景 ${r + 1} NCC 未命中，改由无障碍节点判定：在场")
                        } else {
                            verdicts.add(v)
                            observations.add(obs)
                            if (obs.present && obs.cxPx >= 0) {
                                lastValid[start] = obs
                                suspectedAlerted[start] = false
                            }
                        }
                        if (suspectStreak[start] >= suspectAlertFrames && !suspectedAlerted[start]) {
                            suspectedAlerted[start] = true
                            val msg = "模板可能已失效：连续 ${suspectStreak[start]} 帧目标疑似在场但未达阈值，建议重新拾取锚点"
                            onLog("⚠ $msg")
                            RunLog.w("Runner", msg)
                            onSuspectedPresent?.invoke(msg)
                        }
                    }
                }
                // A3 带状态调度：迟滞 / cooldown / retryTimeout / 仲裁 / K 上限 / 三种 mode
                val decision = SceneTrigger.planSceneFiringStateful(
                    observations, rules, state, nowMs, script.sceneMaxFiringPerRound,
                )
                state = decision.next

                // A5 可观测性：每轮每规则日志（规则名/present/score/loc/决策）+ 调试覆盖层框。
                emitSceneObservability(actions, specs, ruleActions, ruleSpecStart, ruleCombines,
                    observations, decision, matches, verdicts, nowMs)

                // v2.9.26 场景 miss 存证：每条规则每次运行只存一张现场帧（顺序找图路径
                // 早有 dumpMissFrame，场景驱动此前没接 —— 现场调试包里出现「明明出现过
                // 却判未出现」时，拿不到当轮画面就无法区分是移出搜索窗、外观变化、
                // 掩码覆盖还是尺度问题）。帧来自本轮缓存，不额外截屏。
                for (r in rules.indices) {
                    val anchorSpec = ruleSpecStart[r]
                    val m = matches.getOrNull(anchorSpec)
                    if (m != null && !m.present && specs[anchorSpec].templateB64.isNotBlank() && !sceneMissDumped[anchorSpec]) {
                        sceneMissDumped[anchorSpec] = true
                        dumpMissFrame("场景${ruleActions[r] + 1}")
                    }
                }

                if (decision.fire.isEmpty()) {
                    // v2.9.20 重新发版：本轮无触发意图不打断连续偏差计数。
                    // 锚点失配的成因不因场景离场而消除，显式登记保持态。
                    mismatchTracker.onIdle()
                    // v2.9.28：判定逐帧执行，界面文本按状态刷新间隔节流，不随帧率更新。
                    if (SceneFramePolicy.due(nowMs, lastWaitStatusAt, SceneFramePolicy.STATUS_MS)) {
                        lastWaitStatusAt = nowMs
                        // v3.4.0：把取帧失败原因带到等待浮层——用户不再只看到「等待场景出现」
                        // 却永远等不到（截图通道已熔断/被 FLAG_SECURE 挡住时也必须可见）。
                        val fail = vision.lastFrameFailure
                        val statusText = if (fail.isBlank()) "等待场景出现" else "截图异常：$fail"
                        onWaitStatus?.invoke(
                            WaitStatus(statusText, nowMs - scriptStartAt, 0L),
                        )
                        // P3：场景等待轮次复用 STATUS_MS 节流 emit 一条打点，frameValid
                        // 明确标记「截图冻结（false）」还是「正常等待（true）」——两者耗时
                        // 特征一样，不打标会被四维对账误归因为调度间隙。
                        onStepTiming?.invoke(
                            StepTiming(step = -firedRounds - 1, type = "SCENE_WAIT", frameValid = vision.lastFrameFailure.isBlank()),
                        )
                    }
                    pulse("等待场景出现")
                    paceFrame(roundStartMs, frameIntervalMs)
                    continue
                }
                // 从「等待场景出现」切换到触发：清除浮层一次，不逐帧重复下发 null。
                if (lastWaitStatusAt != 0L) {
                    onWaitStatus?.invoke(null)
                    lastWaitStatusAt = 0L
                }
                for (slot in decision.fire) {
                    val idx = ruleActions[slot]          // 规则槽位 -> Action 下标
                    val anchorSpec = ruleSpecStart[slot]
                    currentStep = idx + 1
                    stats.executed++
                    val carrier = actions[idx]
                    pulse(carrier.desc.ifBlank { carrier.type.name })
                    val label = if (carrier.desc.isBlank()) "规则 ${idx + 1}" else carrier.desc
                    val obs = observations[slot]
                    val turns = matches.getOrNull(anchorSpec)?.orientationTurns ?: 0

                    // S3 确认 3（画布合取载体）：以 desc 前缀圈定同一批编译产物，按下标升序
                    // 展开为 N 点位按序派发；全部点位共享载体这一轮聚合出的同帧 observation，
                    // 各点位只叠加自身 sceneRule 的 Relative clickOffset。N−1 点位不进 rules，
                    // 在此由载体统一驱动，绝不各自独立触发、绝不退回 RUN_ACTIONS 绝对子链。
                    val canvasPoints = if (ruleCombines[slot] != null) {
                        SceneTrigger.canvasPointIndices(actions, CANVAS_ACTION_TAG_LOCAL)
                    } else emptyList()

                    if (canvasPoints.isNotEmpty()) {
                        // v3.2.2 同时执行：从 script.canvas.points 读 startAfter 分组（-2=同组同时）。
                        // 编译产物（Action）逐字不动；分组信息只在运行期取自源 canvas。
                        val canvasPts = script.canvas?.points.orEmpty()
                        val groupEnabled = canvasPts.any { it.startAfter == -2 }
                        // pending：命中点位的解析结果（PCT 坐标 + 对应 canvas 点位），待批 flush。
                        data class Resolved(val pIdx: Int, val action: dev.nymph.auto.core.model.Action, val xPct: Double, val yPct: Double)
                        val pending = mutableListOf<Resolved>()
                        for (pIdx in canvasPoints) {
                            val p = actions[pIdx]
                            val prule = p.sceneRule ?: SceneRule()
                            // 节点 fallback 命中：载体同帧观测给节点中心，各点位只叠 clickOffset 已无意义
                            // ——画布合取产物不带语义节点（isSceneTrigger 由图片 COMBINE 而来），走正常相对分支。
                            when (val click = SceneTrigger.resolveSceneClick(
                                obs, prule, p.x, p.y,
                                lastValid = lastValid[anchorSpec],
                                strictNoFallback = prule.triggerMode != TriggerMode.ON_DISAPPEAR,
                            )) {
                                is SceneClickResolution.NoValidLocation -> {
                                    failLoudSkip("no-loc-$pIdx", "场景「${p.desc}」${click.detail}，本次点位不点击")
                                    RunLog.w("Runner", "canvas point ${pIdx + 1}: ${click.detail}")
                                    stats.skip++
                                }
                                is SceneClickResolution.SuspiciousMismatch -> {
                                    val msg = "场景「${p.desc}」点位错位 ${String.format(Locale.US, "%.1f", click.deviationPct)}%" +
                                        "（阈值 ${String.format(Locale.US, "%.1f", click.maxPct)}%），本点位不点击"
                                    failLoudSkip("mismatch-$pIdx", msg)
                                    RunLog.w("Runner", msg)
                                    stats.skip++
                                }
                                is SceneClickResolution.Hit -> {
                                    val (cx, cy) = dev.nymph.auto.core.runner.OrientationTransform.pointToCurrent(
                                        click.xPct, click.yPct, turns,
                                    )
                                    val corrected = p.copy(x = cx, y = cy, unit = CoordUnit.PCT)
                                    onLog("场景命中 → 点位「${p.desc}」${p.type} @ ${String.format(Locale.US, "%.1f", cx)}% , " +
                                        "${String.format(Locale.US, "%.1f", cy)}%（合取同帧 · 相对偏移${if (turns != 0) " · 已旋回" else ""}）")
                                    if (groupEnabled) pending += Resolved(pIdx, corrected, cx, cy)
                                    else runAction(corrected, script, sceneGatePreChecked = true, ruleIndex = pIdx)
                                }
                                is SceneClickResolution.Absolute -> {
                                    // 显式 useAbsolute 点位：绝对 PCT 存于拾取几何，旋回当前屏幕。
                                    val (ax, ay) = dev.nymph.auto.core.runner.OrientationTransform.pointToCurrent(
                                        p.x, p.y, turns,
                                    )
                                    val corrected = p.copy(x = ax, y = ay, unit = CoordUnit.PCT)
                                    onLog("场景命中 → 点位「${p.desc}」${p.type} @ ${String.format(Locale.US, "%.1f", ax)}% , " +
                                        "${String.format(Locale.US, "%.1f", ay)}%（显式绝对兜底）")
                                    if (groupEnabled) pending += Resolved(pIdx, corrected, ax, ay)
                                    else runAction(corrected, script, sceneGatePreChecked = true, ruleIndex = pIdx)
                                }
                            }
                        }
                        // v3.2.2 到齐后成批 flush：不靠毫秒窗口，本轮全部命令已收齐（确定性最高）。
                        if (groupEnabled && pending.isNotEmpty()) {
                            val f = frame ?: run {
                                onAbnormal?.invoke("无法获取屏幕尺寸（同组派发中止）")
                                throw ScriptAbort("无法获取屏幕尺寸")
                            }
                            val commands = pending.map { r ->
                                val cp = canvasPts.getOrNull(r.pIdx)
                                val isGroup = cp?.startAfter == -2
                                val (xPx, yPx) = resolveXY(r.xPct, r.yPct, CoordUnit.PCT, f)
                                val (x2Px, y2Px) = resolveXY(r.action.x2, r.action.y2, CoordUnit.PCT, f)
                                val kind = when (r.action.type) {
                                    ActionType.LONG_PRESS -> dev.nymph.auto.core.runner.GroupDispatch.Kind.LONG_PRESS
                                    ActionType.SWIPE -> dev.nymph.auto.core.runner.GroupDispatch.Kind.SWIPE
                                    else -> dev.nymph.auto.core.runner.GroupDispatch.Kind.TAP
                                }
                                dev.nymph.auto.core.runner.GroupDispatch.PointerCommand(
                                    pointIndex = r.pIdx, xPx = xPx, yPx = yPx,
                                    delayMs = if (isGroup) 0L else cp?.waitMs?.coerceAtLeast(0L) ?: 0L,
                                    durationMs = if (kind == dev.nymph.auto.core.runner.GroupDispatch.Kind.SWIPE)
                                        r.action.durationMs.coerceAtLeast(1L)
                                    else r.action.holdMs.coerceAtLeast(1L),
                                    groupKey = if (isGroup) 0 else -1,
                                    kind = kind, x2Px = x2Px, y2Px = y2Px,
                                )
                            }
                            val batchByIndex = pending.associateBy { it.pIdx }
                            for (batch in dev.nymph.auto.core.runner.GroupDispatch.plan(commands)) {
                                if (batch.simultaneous) {
                                    // v3.2.3：上限用系统实测值，不再只信编译期常量 10/60s。
                                    // 旧设备/折叠屏的 stroke 上限可能不同；getMax* 失败时退回常量。
                                    when (
                                        dev.nymph.auto.core.runner.GroupDispatch.validate(
                                            batch,
                                            maxStrokes = maxStrokeCount(),
                                            maxGestureMs = maxGestureDurationMs(),
                                        )
                                    ) {
                                        dev.nymph.auto.core.runner.GroupDispatch.Reject.NONE -> {
                                            val ok = gesture.dispatchBatch(batch.commands)
                                            if (!ok) {
                                                failLoudSkip("group-dispatch", "同组手势派发被系统取消或超限，本组不点击")
                                                stats.skip += batch.commands.size
                                            }
                                            onLog("同组派发：${batch.commands.size} stroke，一次 dispatch，完成 ${batch.finishMs}ms")
                                        }
                                        else -> {
                                            // 平台边界拒绝：按预设降级为逐条串行（不静默改时序）。
                                            onLog("同组派发超出平台限制，降级为逐条串行")
                                            batch.commands.forEach { c ->
                                                batchByIndex[c.pointIndex]?.let {
                                                    runAction(it.action, script, sceneGatePreChecked = true, ruleIndex = it.pIdx)
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    // 非组命令：原路径原样派发，零回归。
                                    batch.commands.forEach { c ->
                                        batchByIndex[c.pointIndex]?.let {
                                            runAction(it.action, script, sceneGatePreChecked = true, ruleIndex = it.pIdx)
                                        }
                                    }
                                }
                            }
                        }
                        mismatchTracker.onFired(slot)
                        continue
                    }

                    // 普通规则（单门控 / v2.9.14 过渡格式）：沿用原逐规则派发，逐字同旧版。
                    if (nodeFiredThisRound[slot]) {
                        val o = obs
                        if (o.frameW <= 0 || o.frameH <= 0) {
                            failLoudSkip("node-size-$slot", "场景「$label」节点命中但落点尺寸无效，本次不点击")
                            stats.skip++
                            continue
                        }
                        val nx = (100.0 * o.cxPx / o.frameW).coerceIn(0.0, 100.0)
                        val ny = (100.0 * o.cyPx / o.frameH).coerceIn(0.0, 100.0)
                        mismatchTracker.onFired(slot)
                        onLog("场景命中 → 触发「$label」${carrier.type} @ ${String.format(Locale.US, "%.1f", nx)}% , " +
                            "${String.format(Locale.US, "%.1f", ny)}%（无障碍节点，零截图）")
                        runAction(
                            carrier.copy(x = nx, y = ny, unit = CoordUnit.PCT),
                            script, sceneGatePreChecked = true, ruleIndex = idx,
                        )
                        continue
                    }
                    when (val click = SceneTrigger.resolveSceneClick(
                        obs, rules[slot], carrier.x, carrier.y,
                        lastValid = lastValid[anchorSpec],
                        strictNoFallback = rules[slot].triggerMode != TriggerMode.ON_DISAPPEAR,
                    )) {
                        is SceneClickResolution.NoValidLocation -> {
                            failLoudSkip("no-loc-$slot", "场景「$label」${click.detail}，本次不点击")
                            RunLog.w("Runner", "场景「$label」${click.detail}")
                            stats.skip++
                            continue
                        }
                        is SceneClickResolution.SuspiciousMismatch -> {
                            val msg = "场景「$label」疑似错位：匹配位置偏离 ${String.format(Locale.US, "%.1f", click.deviationPct)}%" +
                                "（阈值 ${String.format(Locale.US, "%.1f", click.maxPct)}%），本次不点击"
                            failLoudSkip("mismatch-$slot", msg)
                            RunLog.w("Runner", msg)
                            stats.skip++
                            val guard = mismatchTracker.onMismatch(slot)
                            when (guard.action) {
                                MismatchGuard.Action.WARN -> {
                                    onLog("⚠ ${guard.reason}")
                                    onAbnormal?.invoke(
                                        "连续 ${guard.consecutive} 次落点偏差超出预算：" +
                                            "请复核锚点与当前分辨率、显示方向",
                                    )
                                }
                                MismatchGuard.Action.BACKOFF -> {
                                    if (guard.announce) onLog("⚠ ${guard.reason}")
                                    pulse()
                                    delay(guard.backoffMs)
                                }
                                MismatchGuard.Action.ABORT -> {
                                    onLog("⚠ ${guard.reason}")
                                    onAbnormal?.invoke(
                                        "连续 ${guard.consecutive} 次落点偏差超出预算，" +
                                            "判定为门控参数失配，已中止；请重新拾取锚点",
                                    )
                                    throw AbortHit("场景落点偏差达确定性失效上界，已中止")
                                }
                                MismatchGuard.Action.CONTINUE -> Unit
                            }
                            continue
                        }
                        is SceneClickResolution.Hit -> {
                            mismatchTracker.onFired(slot)
                            val (cx, cy) = dev.nymph.auto.core.runner.OrientationTransform.pointToCurrent(
                                click.xPct, click.yPct, turns,
                            )
                            val corrected = carrier.copy(x = cx, y = cy, unit = CoordUnit.PCT)
                            onLog("场景命中 → 触发「$label」${carrier.type} @ ${String.format(Locale.US, "%.1f", cx)}% , " +
                                "${String.format(Locale.US, "%.1f", cy)}%（相对匹配坐标校正${if (turns != 0) " · 已旋回当前方向" else ""}）")
                            runAction(corrected, script, sceneGatePreChecked = true, ruleIndex = idx)
                        }
                        is SceneClickResolution.Absolute -> {
                            mismatchTracker.onFired(slot)
                            val (ax, ay) = dev.nymph.auto.core.runner.OrientationTransform.pointToCurrent(
                                carrier.x, carrier.y, turns,
                            )
                            val corrected = carrier.copy(x = ax, y = ay, unit = CoordUnit.PCT)
                            onLog("场景命中 → 触发「$label」${carrier.type} @ ${String.format(Locale.US, "%.1f", ax)}% , " +
                                "${String.format(Locale.US, "%.1f", ay)}%")
                            runAction(corrected, script, sceneGatePreChecked = true, ruleIndex = idx)
                        }
                    }
                }
                firedRounds++
                paceFrame(roundStartMs, frameIntervalMs)
            }
        } catch (e: AbortHit) {
            onLog(e.message ?: "中止条件命中，脚本中止")
            // 场景链的「停在哪」用规则号表达，比步号更准确。
            emitHalt(HaltReport.Kind.GATE_MISMATCH, e.message ?: "场景门控中止", currentStep - 1)
            return false
        } catch (e: ScriptAbort) {
            emitHalt(HaltReport.Kind.SCRIPT_ERROR, e.message ?: e.javaClass.simpleName)
            return false
        } finally {
            onWaitStatus?.invoke(null)
            onSceneDebug?.invoke(emptyList())  // 清除调试覆盖层
            runListeners(script.listeners.afterScript)
            // v2.9.20：场景范式收尾不引用脚本级 repeatCount，避免把仅作用于
            // 顺序范式的轮次数值呈现为本次监视的轮次总量。
            onLog(sceneSummary(firedRounds))
        }
    }

    /**
     * v2.9.28 帧同步节拍：命中轮与未命中轮共用，按固定步长补足本轮剩余间隔。
     *
     * 抓帧与匹配本身已耗满目标间隔时不追加休眠，避免「实际耗时 + 固定间隔」
     * 让判定反而更慢；快于目标时补足差值，限制最高采样率以保护功耗。
     */
    private suspend fun paceFrame(roundStartMs: Long, targetMs: Long) {
        val spentMs = android.os.SystemClock.elapsedRealtime() - roundStartMs
        val remainMs = SceneFramePolicy.delayFor(spentMs, targetMs)
        if (remainMs > 0) delay(remainMs)
    }

    /** 场景范式专用执行总结：以实际触发轮次为口径，不呈现脚本级循环次数。 */
    private fun sceneSummary(firedRounds: Int): String {
        val secs = (android.os.SystemClock.elapsedRealtime() - scriptStartAt) / 1000.0
        return "场景监视总结：已触发 $firedRounds 轮，逐帧判定 $sceneFrameCount 帧（每帧全判），" +
            "${stats.resultText()}，耗时 ${String.format(Locale.US, "%.1f", secs)}s；${LoopPolicy.sceneDrivenNotice()}"
    }

    /**
     * 可观测性：每帧构造「规则名 / 观测 / score / loc / 触发决策 / 落点」，按状态变化
     * 与周期心跳写入完整明细。
     *
     * v2.9.16：[SceneDebugBox] 是纯数据，构造恒做（每规则一个对象，成本与日志格式化
     * 同量级），回调亦恒调用；是否绘制由 `VisualizerLayer` 依据独立诊断开关判定。
     * 这样诊断能力不依赖「动作可视化」总开关，且构造侧不因开关状态产生分支。
     *
     * v2.9.28：判定提升到帧同步档位后，若仍每帧每规则写一行完整明细，
     * `RunLog` 的 500 条环形缓冲会在数秒内被场景日志占满、挤掉其它模块记录。
     * 因此完整明细改为「状态变化 + 周期心跳」写出，心跳行由
     * [SceneFramePolicy.heartbeatLine] 带上本周期实际判定帧数：判定仍逐帧执行，
     * 逐帧证据不依赖日志条数。调试覆盖层仍按帧回调，与日志节流互不耦合。
     */
    private fun emitSceneObservability(
        actions: List<Action>,
        specs: List<TemplateSpec>,
        ruleActions: List<Int>,
        ruleSpecStart: List<Int>,
        ruleCombines: List<Combine?>,
        observations: List<SceneObservation>,
        decision: dev.nymph.auto.core.model.SceneFiringDecision,
        matches: List<dev.nymph.auto.engine.TemplateMatch?>,
        verdicts: List<SceneEvidence.Verdict>,
        nowMs: Long,
    ) {
        val ruleCount = observations.size
        val boxes = ArrayList<SceneDebugBox>(ruleCount)
        val presentCount = observations.count { it.present }
        val summary = "$presentCount/${ruleCount}在场·触发${decision.fire.joinToString(",", "[", "]") { (it + 1).toString() }}"
        val changed = summary != lastSceneSummary
        lastSceneSummary = summary
        val heartbeat = SceneFramePolicy.due(nowMs, lastSceneLogAt, SceneFramePolicy.HEARTBEAT_MS)
        val verbose = changed || heartbeat
        for (r in 0 until ruleCount) {
            val ai = ruleActions[r]
            val anchorSpec = ruleSpecStart[r]
            val o = observations[r]
            val act = actions[ai]
            val label = act.desc.ifBlank { "规则 ${ai + 1}" }
            val scoreTxt = if (o.score >= 0.0) String.format(Locale.US, "%.2f", o.score) else "n/a"
            val locTxt = if (o.cxPx >= 0) "${o.cxPx},${o.cyPx}" else "-"
            val reason = decision.reasons[r] ?: "无观测"
            val hasTemplate = specs.getOrNull(anchorSpec)?.templateB64?.isNotBlank() == true
            val spec = specs[anchorSpec]
            // v2.9.26 未命中归因：把「差多少分 / 最佳窗口在哪 / 是否被掩码盖住」写进每轮日志。
            // 合取规则以锚子模板（第 0 条）为可观测代表，其余子模板仍有独立 verdict。
            val evidence = if (!o.present && hasTemplate) {
                val m = matches.getOrNull(anchorSpec)
                val thrVal = spec.minSimilar / 100.0
                val thr = String.format(Locale.US, "%.2f", thrVal)
                when {
                    m == null -> " · 本轮无匹配（${vision.lastFrameFailure.ifBlank { "模板解码失败" }}）"
                    m.bestCxPx < 0 -> " · 阈值$thr · ROI 内无可评窗口（区域过小或全被抑制）"
                    else -> {
                        val covered = spec.maskRects.count { rc ->
                            val px = 100.0 * m.bestCxPx / m.frameW
                            val py = 100.0 * m.bestCyPx / m.frameH
                            px >= rc.leftPct && px <= rc.rightPct && py >= rc.topPct && py <= rc.bottomPct
                        }
                        val band = if (o.score >= 0.45) "元素疑似在场但外观/尺度/掩码与拾取快照不一致"
                        else "搜索窗内无相似内容"
                        " · 阈值$thr · 差距${String.format(Locale.US, "%.2f", thrVal - o.score)} · " +
                            "best@${m.bestCxPx},${m.bestCyPx} · 掩码盖住=$covered/${spec.maskRects.size} · $band"
                    }
                }
            } else ""
            val evLine = verdicts.getOrNull(anchorSpec)?.let { v ->
                if (v.suspect || v.tier != SceneEvidence.Tier.NONE || v.reason.contains("方向错配")) {
                    " · ${v.reason}"
                } else ""
            }.orEmpty()
            val gateTag = if (ruleCombines[r] != null) " [合取]" else ""
            val line = "场景 ${r + 1}/$ruleCount「$label」$gateTag" +
                (if (!hasTemplate) " [无模板·不触发] " else " 观测=${o.present} score=$scoreTxt loc=$locTxt") +
                evidence + evLine +
                " → $reason"
            if (verbose) RunLog.i("Scene", line)
            val m = matches.getOrNull(anchorSpec)
            boxes.add(
                SceneDebugBox(
                    index = ai,
                    label = label,
                    roi = spec.region,
                    hit = o.present,
                    score = o.score,
                    clickXPct = if (m != null && m.frameW > 0) 100.0 * m.cxPx / m.frameW else act.x,
                    clickYPct = if (m != null && m.frameH > 0) 100.0 * m.cyPx / m.frameH else act.y,
                    decision = reason,
                ),
            )
        }
        if (verbose) {
            if (heartbeat && !changed) {
                RunLog.i(
                    "Scene",
                    SceneFramePolicy.heartbeatLine(
                        sceneFrameCount - lastSceneLogFrame,
                        ruleCount,
                        (nowMs - lastSceneLogAt).coerceAtLeast(1L),
                    ),
                )
            }
            lastSceneLogAt = nowMs
            lastSceneLogFrame = sceneFrameCount
        }
        onSceneDebug?.invoke(boxes)
        if (changed) {
            onLog("场景观测：$summary${if (decision.fire.isNotEmpty()) " · ${decision.reasons.filterKeys { it in decision.fire }}" else "（等待场景出现）"}")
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
            onLog("$desc 与脚本参考 ${script.refWidth}x${script.refHeight}（${if (refPortrait) "竖屏" else "横屏"}）方向不同：已启用方向自适应，帧旋回拾取几何匹配、落点旋回当前屏幕")
            RunLog.i("Script", "方向差异已自适应：$desc vs ${script.refWidth}x${script.refHeight}")
            return
        }
        val refRatio = script.refWidth.toDouble() / script.refHeight
        val curRatio = f.width.toDouble() / f.height
        if (abs(refRatio - curRatio) / refRatio > 0.25) {
            onLog("$desc 与脚本参考 ${script.refWidth}x${script.refHeight} 宽高比不同（${String.format(Locale.US, "%.2f", refRatio)} vs ${String.format(Locale.US, "%.2f", curRatio)}）：按百分比坐标与自适应尺度继续运行")
        }
    }

    /** 执行总结：口径与格式化集中在 core [RunStats]，保证「已执行 N 步」可被单测锁死。 */
    private fun roundSummary(round: Int, total: Int, final: Boolean = false): String {
        val secs = (android.os.SystemClock.elapsedRealtime() - scriptStartAt) / 1000.0
        return stats.summary(secs, round, total)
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
    // ------------------------------------------------------------ v2.9.30 预告

    /**
     * 动作意图键（v3.4.1 P0-b）：只含 [ActionType] + 稳定的**意图槽位**，
     * 绝不含 desc 中的次数/坐标/文案。
     *
     * 旧实现 `"${type}#${desc}"` 把「连续翻页 ×6 / ×3 / ×2」当成三个不同动作，
     * 每个首次出现都触发 FULL + 1.2s，是 7 步翻页多花 3.6s 的直接原因。次数
     * （times）、坐标（x/y/x2/y2）、可读文案（desc）都是动作的表象，不是用户
     * 意图；换个字段就会复发，因此这里按动作语义取稳定锚点：
     *  - 识别类动作：以目标身份为意图（nodeId / text / aiLabel / 模板摘要），
     *    同目标跨轮次视为同一意图；
     *  - KEY：按键名；INPUT：不区分内容（内容由变量决定，属表象）；
     *  - 坐标手势（TAP/SWIPE/...）：只有类型本身——「翻一次页」的意图不含幅度、
     *    次数和具体坐标，同类翻页整个运行期共用一个键。
     * 高风险键 [riskyActions] 也走此函数，须保持同一口径。
     */
    private fun actionKey(action: Action): String {
        val slot = when (action.type) {
            ActionType.CLICK_NODE -> "node:${action.nodeId.ifBlank { action.nodeText }}"
            ActionType.CLICK_TEXT -> "text:${action.text}"
            ActionType.CLICK_AI -> "ai:${action.aiLabel}"
            ActionType.CLICK_IMAGE -> "img:${templateFingerprint(action.imageData)}"
            ActionType.CLICK_COLOR -> "color:${action.color}"
            ActionType.KEY -> "key:${action.keyName}"
            else -> "" // 坐标手势 / INPUT / 控制类：意图即类型，不含表象
        }
        return if (slot.isEmpty()) action.type.name else "${action.type.name}#$slot"
    }

    /** 模板图稳定摘要（base64 串不直接入键，避免长串与编码差异干扰去重）。 */
    private fun templateFingerprint(b64: String): String {
        if (b64.isEmpty()) return ""
        // 对 base64 内容取长度 + 分段采样哈希：同一模板稳定、不同模板可区分，
        // 且不把整串 base64 塞进键里。
        val len = b64.length
        val sample = buildString {
            append(b64.take(32))
            if (len > 64) append(b64.substring(len / 2, len / 2 + 32))
            if (len > 96) append(b64.takeLast(32))
        }
        return "$len-${sample.hashCode()}"
    }

    /** 动作的可读描述；没有描述时不编造，退到类型对应的最小词。 */
    private fun actionLabel(action: Action): String {
        if (action.desc.isNotEmpty()) return action.desc
        return when (action.type) {
            ActionType.TAP, ActionType.MULTI_TAP -> "点击"
            ActionType.LONG_PRESS -> "长按"
            ActionType.SWIPE, ActionType.CURVE -> "滑动"
            ActionType.INPUT -> "输入文字"
            ActionType.KEY -> "按键"
            ActionType.CLICK_IMAGE, ActionType.CLICK_TEXT, ActionType.CLICK_COLOR,
            ActionType.CLICK_NODE, ActionType.CLICK_AI,
            -> "点击识别到的目标"
            else -> action.type.name
        }
    }

    /**
     * 分级预告。返回 false 表示用户在本步撤销窗口内点了撤销。
     *
     * 只有 FULL 级阻塞，且阻塞时长有上界（≤2s，见 [AnnouncePolicy]）。已确认的
     * 重复循环走 FOLDED，零延迟——这是「不拿延迟换安心」的落点。
     */
    private suspend fun announce(action: Action, ruleIndex: Int): Boolean {
        val sink = onAnnounce ?: return true // 未接线：零开销
        val key = actionKey(action)
        val sceneFirst = ruleIndex >= 0 && seenScenes.add(ruleIndex)
        val since = if (lastFullEndAt == 0L) Long.MAX_VALUE
        else android.os.SystemClock.elapsedRealtime() - lastFullEndAt
        // v3.4.1 P0-a：确认窗口来自动作属性（高风险 2s / 其余 0），不再由
        // firstRun / 未确认 / desc 推导。去重仍按用户意图键（actionKey）。
        val highRisk = key in riskyActions
        val d = AnnouncePolicy.decide(
            AnnouncePolicy.Fact(
                undoable = AnnouncePolicy.isUndoable(action.type),
                highRisk = highRisk,
                confirmWindowMs = AnnouncePolicy.confirmWindowMs(highRisk),
                firstRun = firstRun,
                sceneFirstSeen = sceneFirst,
                confirmed = key in confirmedActions,
                sinceLastFullMs = since,
            ),
            actionLabel(action),
        )
        when (d.level) {
            AnnouncePolicy.Level.NONE -> {
                onNext?.invoke("")
                return true
            }
            AnnouncePolicy.Level.FOLDED -> {
                onNext?.invoke(d.nextLabel)
                confirmedActions.add(key)
                return true
            }
            AnnouncePolicy.Level.FULL -> {
                undoRequested = false
                onNext?.invoke(d.nextLabel)
                sink(d, d.announce)
                // 刷新看门狗心跳：预告等待是预期内停顿，不是卡死。
                pulse("预告等待")
                val announceStart = android.os.SystemClock.elapsedRealtime()
                val deadline = announceStart + d.undoWindowMs
                while (android.os.SystemClock.elapsedRealtime() < deadline && !undoRequested) {
                    delay(60L)
                }
                lastFullEndAt = android.os.SystemClock.elapsedRealtime()
                accAnnounce += lastFullEndAt - announceStart // P3：预告阻塞单独计时
                if (undoRequested) {
                    undoRequested = false
                    return false
                }
                confirmedActions.add(key)
                return true
            }
        }
    }

    /**
     * 产出终止报告。调用方在 catch 分支里调用，保证「为什么停 / 停在哪 / 能做什么」
     * 三件事一起送达，而不是只留一行日志。
     */
    private fun emitHalt(kind: HaltReport.Kind, detail: String, ruleIndex: Int = -1) {
        val sink = onHalt ?: return
        val rep = HaltReport.of(
            kind = kind,
            detail = detail,
            resumeStep = if (ruleIndex < 0) currentStep else 0,
            resumeRule = if (ruleIndex >= 0) ruleIndex + 1 else 0,
            resumeLabel = currentStepDesc,
        )
        runCatching { sink(rep) }
    }

    private suspend fun runAction(
        action: Action,
        script: Script,
        inListener: Boolean = false,
        sceneGatePreChecked: Boolean = false,
        ruleIndex: Int = -1,
    ): Boolean {
        val desc = action.desc.takeIf { it.isNotEmpty() }?.let { "（$it）" } ?: ""
        val prefix = if (inListener) "[监听] " else ""
        if (action.disabled) {
            stats.skip++
            onLog("${prefix}跳过 ${action.type}$desc（已禁用）")
            return false
        }
        onLog("${prefix}执行 ${action.type}$desc")
        runListeners(action.listeners.beforeAction)

        // v2.9.6：动作显式配置的 condition 优先；否则若开启 waitAppear 且有模板，
        // 由 WaitGate 生成「等到目标画面出现」门控。游戏「扫荡 → 随机时长动画 →
        // 结算确认 → 再扫荡」这类循环因此变成事件驱动，不再靠固定延时猜时长。
        // 老脚本无 waitAppear 字段（默认 false），此分支完全不生效。
        // v2.9.14：场景驱动下外层 runSceneDriven 已判定该规则的场景命中，这里跳过
        // 二次门控（否则刚命中的画面要再截图匹配一次，且时序抖动会误判为跳过）。
        val gateCond: Condition? = when {
            sceneGatePreChecked -> null
            action.condition != null -> action.condition
            action.waitAppear && action.imageData.isNotEmpty() && WaitGate.supports(action.type) ->
                WaitGate.image(action.imageData, action.imageSimilarity, action.region, action.filters)
            else -> null
        }
        // 运行条件（含重复检查）；beforeConditionCheck 在条件判断前触发
        val condOk = gateCond?.let { cond ->
            runListeners(action.listeners.beforeConditionCheck)
            if (!evaluateCondition(cond, action.desc)) {
                if (cond.repeatCheckUntilOk) repeatCheck(cond, script, action.desc) else false
            } else true
        } ?: true

        var ok = false
        if (condOk) {
            // v2.9.30：分级预告。FULL 级在此阻塞并等待撤销窗口；FOLDED 只刷新常驻
            // 「下一步」。返回 false 表示用户撤销了本步——不派发，但不算失败。
            if (!announce(action, ruleIndex)) {
                stats.skip++
                onLog("↩ ${AnnouncePolicy.revokedNotice(actionLabel(action))}")
                runListeners(action.listeners.afterAction)
                return false
            }
            ok = repeatActionBody(action, script)
            runCounts[action.desc] = (runCounts[action.desc] ?: 0) + 1
            // 次数同步变量（对标自动精灵）：把"本动作累计运行次数"写进
            // vars.__runCount，JS 条件 / RUN_JS 代码可读：
            //   if (vars.__runCount >= 3) { ... }
            vars.set(RUN_COUNT_VAR, runCounts[action.desc])
            var failHandled = false
            if (ok) {
                // 后置断言（裁定阶段 3.3）：坐标命中 ≠ 点击产生了正确结果。
                // 断言失败与坐标未命中是两类问题：前者是目标 App 界面逻辑变了，
                // 归因 ASSERT_FAIL（定点重拾取），后者才是 COORD_MISS。
                val post = action.postCondition
                if (post != null && !evaluateCondition(post, action.desc)) {
                    ok = false
                    stats.fail++
                    val msg = "后置断言失败（坐标命中但结果不符）：${condDesc(post)}"
                    onLog("⚠ $msg")
                    onFail?.invoke(FailReason.ASSERT_FAIL, msg, currentStep)
                    onAbnormal?.invoke(msg)
                    handleActionFail(action, msg)
                    failHandled = true
                }
            }
            if (ok) {
                runListeners(action.listeners.onActionOk)
                // 一次性变量（执行后删变量）：动作成功结束后即删除值，声明保留
                if (action.deleteVarAfter) vars.clearValue(action.varName)
            } else if (!failHandled) {
                // v2.9.35：此前条件是 `else if (postCondition == null)`，导致"动作本体
                // 失败 + 配了后置断言"时两处都不调 handleActionFail —— pauseOnFail 失效、
                // onActionFail 监听不触发。有断言的脚本反而比无断言的失败处理更弱。
                handleActionFail(action, null)
            }
        } else {
            stats.skip++
            onLog("${prefix}条件不满足（${condDesc(gateCond)}），跳过 ${action.type}$desc")
            // v2.7.0：全局调参可覆盖动作自带的条件失败等待（0 = 沿用脚本原值）
            val condWait = if (recognitionTuning.conditionFailWaitMs > 0) {
                recognitionTuning.conditionFailWaitMs
            } else action.conditionFailWaitMs
            if (condWait > 0) delay(condWait)
            runListeners(action.listeners.onConditionFail)
        }
        runListeners(action.listeners.afterAction)
        return ok
    }

    /**
     * 动作失败处理（对标自动精灵）：配置了 onActionFail 监听 → 执行监听，
     * **替代默认暂停**；未配置监听且 [pauseOnFail] 开启 → 暂停等待用户。
     * 默认不暂停（与"未命中年轮重试、不罢工"的回放哲学一致）。
     */
    private suspend fun handleActionFail(action: Action, msg: String?) {
        if (action.listeners.onActionFail.isNotEmpty()) {
            runListeners(action.listeners.onActionFail)
            return
        }
        if (pauseOnFail) {
            paused.value = true
            onLog("动作失败且未配置失败监听，已暂停（可在悬浮球继续）${msg?.let { "：$it" } ?: ""}")
        }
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
            // v2.9.35：表达式结果截断后为 0 会被 while(times==0) 当"无限重复"→
            // 死循环刷屏。表达式次数一律保底 1；"无限"只允许静态 times==0 字面值。
            runCatching { js.eval(action.timesExp, vars.live()) }.getOrNull()
                ?.toString()?.trim()?.toDoubleOrNull()?.toInt()?.coerceAtLeast(1) ?: action.times
        } else action.times
        if (action.waitMs > 0 || action.randomWaitMs > 0) {
            // v2.9.4：randomWaitMs = Long.MAX_VALUE 时 +1 溢出成负数，
            // Random.nextLong(负数) 抛 IllegalArgumentException 直接崩脚本。
            val randomBound = if (action.randomWaitMs == Long.MAX_VALUE) Long.MAX_VALUE else action.randomWaitMs + 1
            val base = action.waitMs + if (action.randomWaitMs > 0) Random.nextLong(randomBound) else 0L
            val waitStart = android.os.SystemClock.elapsedRealtime()
            delay(if (jitterEnabled) jitter.intervalMs(base) else base)
            accWait += android.os.SystemClock.elapsedRealtime() - waitStart // P3：动作前等待单独计时
        }
        var anyOk = false
        var n = 0
        while (times == 0 || n < times) {
            currentCoroutineContext().ensureActive()
            awaitIfPaused()
            // 中止条件：每次重复迭代前检查（times=0 无限重复时必须靠这里刹停）
            script.abortCondition?.let { evaluateCondition(it, "") }
            val ok = when (action.type) {
                ActionType.RUN_ACTIONS -> runChildren(action, script)
                ActionType.RUN_SCRIPT -> { runSubScript(action); true }
                ActionType.RUN_JS -> {
                    // v2.9.35：JS 抛异常时只发 onAbnormal 仍 return true，会让统计、
                    // onActionOk、后置断言都当成功，"运行报告全绿"掩盖副作用全未生效。
                    val r = runCatching { js.run(action.jsCode, vars.live()) }
                    r.exceptionOrNull()?.let { onAbnormal?.invoke("JS 执行失败：${it.message}") }
                    r.isSuccess
                }
                else -> executeSingle(action)
            }
            if (ok) anyOk = true
            val gap = if (action.fastRepeatMode) 0L else action.gapMs
            if (gap > 0 && (times == 0 || n < times - 1)) {
                val gapStart = android.os.SystemClock.elapsedRealtime()
                delay(if (jitterEnabled) jitter.uniformDeltaMs(gap) else gap)
                accGap += android.os.SystemClock.elapsedRealtime() - gapStart // P3：重复间隔单独计时（≠wait）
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
        ordered.forEach { child ->
            if (child.type != ActionType.GOTO) {
                // 组内每个子动作前也检查中止条件（RUN_ACTIONS 展开后子动作
                // 不走主循环，漏检会让整组跑完才刹停）
                script.abortCondition?.let { evaluateCondition(it, "") }
                if (runAction(child, script)) anyOk = true
            }
        }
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

    private suspend fun evaluateCondition(
        cond: Condition,
        runCountKey: String = "",
        isolatedJs: Boolean = false,
    ): Boolean {
        // 中止条件（对标自动精灵 break）：载荷命中即中止整个脚本。
        // 必须在组合/原生分支之前拦截——ConditionEvaluator 对未知 kind 兜底 false，
        // 漏到这里会让中止条件永远"不命中"而静默失效。
        if (cond.kind == dev.nymph.auto.core.model.ConditionKind.ABORT) {
            if (abortPayloadHit(cond) != cond.invert) {
                val msg = "中止条件命中（${abortDesc(cond)}），脚本中止"
                onLog("⚠ $msg")
                // 归因 ABORT_HIT（属预期内中止，区别于失败），UI 给"确认/调整后重跑"
                onFail?.invoke(FailReason.ABORT_HIT, msg, currentStep)
                throw AbortHit(msg)
            }
            return false
        }
        // 组合条件：递归原生求值子条件。
        // （曾经让组合条件整体走纯表达式引擎，其原生兜底为 false，
        //  导致含图片/文字/颜色子条件的 COMBINE 永远不可能满足——
        //  "第一步就全部跳过"的重大嫌疑根因。）
        if (cond.kind == dev.nymph.auto.core.model.ConditionKind.COMBINE) {
            val results = cond.children.map { evaluateCondition(it, runCountKey, isolatedJs) }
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
                run {
                    val (rd, cd) = imageScale()
                    vision.imageExists(cond.imageData, RoiExpr.resolveRegion(cond.region), cond.imageSimilarity, cond.filters, rd, cd)
                }
            dev.nymph.auto.core.model.ConditionKind.APPEAR_NODE ->
                vision.findNode(cond.nodeId, cond.nodeClass, cond.nodeText, cond.nodeDepthMin, cond.nodeDepthMax) != null
            // 文字/颜色找图找色：走视觉管线（对标自动精灵的文字与颜色条件）
            // v2.9.34 安全根基：文字存在性判定改走无坐标断言接口，
            // 条件求值在类型层面无法取得点击位置；点击定位仍走 findTextNode，能力不退化。
            dev.nymph.auto.core.model.ConditionKind.APPEAR_TEXT ->
                vision.assertText(cond.text, cond.textRegex) != null
            // AI 找目标：文字描述映射到检测类别后出现即满足（离线 TFLite）
            dev.nymph.auto.core.model.ConditionKind.APPEAR_AI ->
                vision.findAiObject(cond.aiLabel, cond.aiThreshold, RoiExpr.resolveRegion(cond.region)) != null
            dev.nymph.auto.core.model.ConditionKind.APPEAR_COLOR ->
                vision.findColor(cond.color, cond.colorSimilarity, RoiExpr.resolveRegion(cond.region), cond.coordX, cond.coordY) != null
            // 时间门：系统时间超过设定时刻才满足（对标 timeAfter）
            dev.nymph.auto.core.model.ConditionKind.AFTER_TIME ->
                cond.afterTimeMs > 0 && System.currentTimeMillis() >= cond.afterTimeMs
            else -> null
        }
        if (native != null) return native != cond.invert
        // v2.9.35：check 回调路径（isolatedJs）用隔离的内存求值器，杜绝从 Default
        // 线程重入主 QuickJS runtime；其余路径保持原 evaluator 零回归。
        val activeEvaluator = if (isolatedJs) checkEvaluator else evaluator
        return activeEvaluator.eval(cond, vars.live(), { key -> runCounts[key] ?: 0 }, runCountKey) != cond.invert
    }

    /**
     * 中止条件的载荷求值。载荷经导入器规范化为 children（单个原生条件：
     * 图片/文字/颜色/节点/JS，或组合条件），递归复用 evaluateCondition
     * 的全部求值能力（含 vars 注入后的 JS 表达式）。
     *
     * 无载荷（导入期未识别出任何字段）视为永不命中：空条件意外刹停
     * 整个脚本比"条件失效"更难排查，宁可不触发。
     */
    private suspend fun abortPayloadHit(cond: Condition): Boolean =
        cond.children.isNotEmpty() && cond.children.all { evaluateCondition(it, "") }

    /** 中止条件的可读描述（命中日志用：告诉用户是哪个屏幕元素触发的中止）。 */
    private fun abortDesc(cond: Condition): String =
        cond.children.firstOrNull()?.let { condDesc(it) } ?: "（无载荷）"

    /**
     * zdjl.check(name)：按动作描述（desc）查找其运行条件并求值。
     *
     * 语义对齐自动精灵 JS API 的 check（条件门控）：JS 里可写
     * `if (zdjl.check('等待登录完成')) { ... }`。查找覆盖子动作；
     * 后置断言条件同名时也可命中。未找到返回 false 并记日志（不抛异常，
     * 避免一个拼写错误炸掉整段脚本）。
     */
    suspend fun checkCondition(name: String): Boolean {
        val s = currentScript ?: return false
        val cond = findCondition(s.actions, name)
        if (cond == null) {
            RunLog.w("Script", "check('$name')：未找到同名条件（按动作描述 desc 匹配运行条件）")
            return false
        }
        // isolatedJs=true：本方法由 JS 原生上调（runBlockingSync/Default 线程）进入，
        // JS_EXPR 子条件必须走隔离求值器，避免跨线程重入主 runtime。
        return evaluateCondition(cond, name, isolatedJs = true)
    }

    private fun findCondition(actions: List<Action>, name: String): Condition? {
        for (a in actions) {
            if (a.desc == name) {
                a.condition?.let { return it }
                a.postCondition?.let { return it }
            }
            findCondition(a.children, name)?.let { return it }
        }
        return null
    }

    /** 条件类型的可读描述（失败日志用，直接告诉用户是哪类条件挂的）。 */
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
        dev.nymph.auto.core.model.ConditionKind.ABORT -> "中止条件"
        dev.nymph.auto.core.model.ConditionKind.APPEAR_AI -> "AI 目标未出现"
    }

    /** 条件重复检查（等待浮层数据源：上报"正在等待 X 已等待 Ns / 超时 Ms"）。 */
    private suspend fun repeatCheck(cond: Condition, script: Script, runCountKey: String = ""): Boolean {
        val t0 = android.os.SystemClock.elapsedRealtime()
        // v2.7.0：非旧版档位时，用帧同步间隔加速条件轮询（取脚本配置与调参中更快者）。
        // 用户吐槽的「100ms 跟不上高速目标」主要就卡在这个循环里。
        val accelerated = recognitionTuning.pollMode != PollMode.LEGACY_300 &&
            recognitionTuning.pollMode != PollMode.LEGACY_100
        // v2.9.6：无限等待（等待画面出现的门控模式）是慢场景，不再被帧同步档
        // 压成 33ms 全屏 NCC；有限等待保持既有加速语义不变。选择逻辑放在 core
        // WaitGate.pollIntervalMs，纯函数可单测。
        val interval = WaitGate.pollIntervalMs(
            cond.repeatCheckIntervalMs, recognitionTuning.intervalMs,
            infinite = cond.repeatCheckMax == 0, accelerated = accelerated,
        )
        val timeoutMs = if (cond.repeatCheckMax > 0) cond.repeatCheckMax * interval else 0L
        val desc = condDesc(cond)
        var tried = 0
        try {
            while (cond.repeatCheckMax == 0 || tried < cond.repeatCheckMax) {
                currentCoroutineContext().ensureActive()
                awaitIfPaused()
                // 中止条件：等待轮询每轮也检查（repeatCheckMax=0 是无限等待，
                // 没有这个检查点就可能永远等不到刹停）
                script.abortCondition?.let { evaluateCondition(it, "") }
                onWaitStatus?.invoke(
                    WaitStatus(desc, android.os.SystemClock.elapsedRealtime() - t0, timeoutMs),
                )
                if (evaluateCondition(cond, runCountKey)) return true
                delay(interval)
                pulse(desc)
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
        val cfg = visualConfigProvider()
        // 最终派发坐标（含 jitter / offset），可视化与真实手势共用，零误差
        val fx = (x + jx).toFloat(); val fy = (y + jy).toFloat()
        val f2x = (x2 + jx).toFloat(); val f2y = (y2 + jy).toFloat()
        fun pointCue(kind: VisualKind, dur: Long) = Cue(kind, floatArrayOf(fx, fy), dur)

        when (action.type) {
            ActionType.TAP -> return dispatch(
                gesture.planTap(x + jx, y + jy, action.holdMs), pointCue(VisualKind.TAP, cfg.tapMs),
            )
            ActionType.LONG_PRESS -> return dispatch(
                gesture.planLongPress(x + jx, y + jy, action.holdMs),
                pointCue(VisualKind.LONG_PRESS, action.holdMs.coerceAtLeast(1L)),
            )
            ActionType.MULTI_TAP -> {
                val planned = gesture.planMultiTap(x + jx, y + jy, action.holdMs, action.gapMs, action.times.coerceAtLeast(1))
                if (planned != null) return dispatch(planned, pointCue(VisualKind.TAP, cfg.tapMs))
                var ok = true
                repeat(action.times.coerceAtLeast(1)) {
                    if (!dispatch(gesture.planTap(x + jx, y + jy, action.holdMs), pointCue(VisualKind.TAP, cfg.tapMs))) ok = false
                    if (action.gapMs > 0) delay(action.gapMs)
                }
                if (!ok) onAbnormal?.invoke("多击执行失败")
                return ok
            }
            ActionType.SWIPE -> return dispatch(
                gesture.planSwipe(x + jx, y + jy, x2 + jx, y2 + jy, action.durationMs),
                Cue(VisualKind.SWIPE, VisualGeometry.line(fx, fy, f2x, f2y), action.durationMs),
            )
            ActionType.CURVE -> {
                val cx = resolveCoord(action.cx, f.width, action.unit, scriptRefW).toFloat()
                val cy = resolveCoord(action.cy, f.height, action.unit, scriptRefH).toFloat()
                return dispatch(
                    gesture.planCurve(
                        x, y,
                        resolveCoord(action.cx, f.width, action.unit, scriptRefW),
                        resolveCoord(action.cy, f.height, action.unit, scriptRefH),
                        x2, y2, action.durationMs,
                    ),
                    Cue(VisualKind.SWIPE, VisualGeometry.quad(x.toFloat(), y.toFloat(), cx, cy, x2.toFloat(), y2.toFloat()), action.durationMs),
                )
            }
            ActionType.PINCH_OUT, ActionType.PINCH_IN -> return dispatch(
                gesture.planPinch(x, y, x2, y2, action.durationMs, action.type == ActionType.PINCH_IN),
                Cue(VisualKind.MULTI_TOUCH, floatArrayOf(x.toFloat(), y.toFloat(), x2.toFloat(), y2.toFloat()), action.durationMs),
            )
            ActionType.REPLAY -> {
                val pts = action.path.map { resolveXY(it.x, it.y, action.unit, f).let { (px, py) -> px + jx to py + jy } }
                val raw = FloatArray(pts.size * 2) { i -> if (i % 2 == 0) pts[i / 2].first.toFloat() else pts[i / 2].second.toFloat() }
                visualize(VisualKind.SWIPE, VisualGeometry.resample(raw, cfg.maxTrailPoints), action.durationMs)
                val gestureStart = android.os.SystemClock.elapsedRealtime() // P3：回放手势同样计时
                val ok = gesture.dispatch(gesture.planReplay(pts, action.durationMs))
                accGesture += android.os.SystemClock.elapsedRealtime() - gestureStart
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
                // 每指取起点；最多前 4 指由 reducer 裁剪
                val mf = FloatArray(fingers.size * 2) { i ->
                    val fp = fingers[i / 2].second.firstOrNull() ?: (0 to 0)
                    if (i % 2 == 0) fp.first.toFloat() else fp.second.toFloat()
                }
                return dispatch(planned, Cue(VisualKind.MULTI_TOUCH, mf, action.durationMs))
            }
            ActionType.CLICK_IMAGE -> {
                val key = imageKey(action.imageData)
                val hit = withRetry(
                    target = "目标图片「$key」",
                    isImage = true,
                    find = {
                        val (rd, cd) = imageScale()
                        // v2.7.0：命中历史外推 → 优先在预测点周围开窄 ROI，
                        // 大幅降低全屏 NCC 计算量，跟上高速移动目标。
                        val roi = predictedRegion(key, RoiExpr.resolveRegion(action.region))
                        vision.findImage(action.imageData, roi, action.imageSimilarity, rd, cd, action.filters)
                            ?.also { observeHit(key, it.cx, it.cy) }
                    },
                    diagnose = {
                        val (rd, cd) = imageScale()
                        vision.diagnoseImage(action.imageData, RoiExpr.resolveRegion(action.region), action.filters, rd, cd)
                    },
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
                            onLog("锚点「$key」漂移修正 ${String.format(Locale.US, "%.1f", d)}px（累计 ${String.format(Locale.US, "%.1f", drift.cumulative)}px）")
                        }
                    }
                    anchorLast[key] = hit.cx to hit.cy
                }
                val hx = (hit.cx + action.offsetX).toFloat(); val hy = (hit.cy + action.offsetY).toFloat()
                return dispatch(
                    gesture.planTap(hit.cx + action.offsetX, hit.cy + action.offsetY, action.holdMs),
                    Cue(VisualKind.TAP, floatArrayOf(hx, hy), cfg.tapMs),
                )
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
                val tx = (hit.centerX + action.offsetX).toFloat(); val ty = (hit.centerY + action.offsetY).toFloat()
                return dispatch(
                    gesture.planTap(hit.centerX + action.offsetX, hit.centerY + action.offsetY, action.holdMs),
                    Cue(VisualKind.TAP, floatArrayOf(tx, ty), cfg.tapMs),
                )
            }
            ActionType.CLICK_COLOR -> {
                val hit = withRetry(
                    target = String.format(Locale.US, "目标颜色 #%06X", action.color and 0xFFFFFF),
                    isImage = true,
                    find = { vision.findColor(action.color, action.colorSimilarity, RoiExpr.resolveRegion(action.region), action.coordX, action.coordY) },
                )
                if (hit == null) {
                    onFail?.invoke(FailReason.COORD_MISS, String.format(Locale.US, "未找到目标颜色 #%06X", action.color and 0xFFFFFF), currentStep)
                    onAbnormal?.invoke("未找到目标颜色（已重试至超时）")
                    return false
                }
                val cx = (hit.first + action.offsetX).toFloat(); val cyy = (hit.second + action.offsetY).toFloat()
                return dispatch(
                    gesture.planTap(hit.first + action.offsetX, hit.second + action.offsetY, action.holdMs),
                    Cue(VisualKind.TAP, floatArrayOf(cx, cyy), cfg.tapMs),
                )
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
                val nx = (hit.centerX + action.offsetX).toFloat(); val ny = (hit.centerY + action.offsetY).toFloat()
                return dispatch(
                    gesture.planTap(hit.centerX + action.offsetX, hit.centerY + action.offsetY, action.holdMs),
                    Cue(VisualKind.TAP, floatArrayOf(nx, ny), cfg.tapMs),
                )
            }
            ActionType.CLICK_AI -> {
                // AI 找目标（对标自动精灵"AI识别"）：文字描述 → COCO 类别 → 检测框。
                // 描述映射不到离线模型类别时 AiDetector 内部已记归因日志，这里
                // 统一按 AI_NO_MATCH 报（重试用图片/文字拾取更可靠）。
                val hit = withRetry(
                    target = "AI 目标「${action.aiLabel}」",
                    isImage = false,
                    find = { vision.findAiObject(action.aiLabel, action.aiThreshold, RoiExpr.resolveRegion(action.region)) },
                )
                if (hit == null) {
                    onFail?.invoke(FailReason.AI_NO_MATCH, "AI 未识别到目标：${action.aiLabel}", currentStep)
                    onAbnormal?.invoke("AI 未识别到目标（已重试至超时）：${action.aiLabel}")
                    return false
                }
                onLog("AI 命中 ${hit.label}（${String.format(Locale.US, "%.2f", hit.score)}）@ ${hit.cx},${hit.cy}")
                val ax = (hit.cx + action.offsetX).toFloat(); val ay = (hit.cy + action.offsetY).toFloat()
                return dispatch(
                    gesture.planTap(hit.cx + action.offsetX, hit.cy + action.offsetY, action.holdMs),
                    Cue(VisualKind.TAP, floatArrayOf(ax, ay), cfg.tapMs),
                )
            }
            ActionType.KEY -> return KeyMapper.perform(action.keyName)
            ActionType.INPUT -> {
                val ok = nodeFinder.setText(action.text)
                if (!ok) onAbnormal?.invoke("未找到输入框")
                return ok
            }
            ActionType.OPEN_APP -> {
                if (!TargetPackages.isLaunchableTarget(action.packageName)) {
                    // 旧版录制脚本可能残留系统组件窗口动作：无启动入口、无需打开，
                    // 跳过而非失败，避免回放第一步就中断。
                    RunLog.i("Runner", "跳过系统组件窗口动作：${action.packageName}")
                    return true
                }
                return AppLauncher.run(action.packageName, action.restart)
            }
            ActionType.CLOSE_APP -> {
                // v2.9.35：与 OPEN_APP 拆开。此前共用启动分支导致"关闭应用"实际
                // 重新拉起目标应用，前序退出动作之后的所有坐标动作打错界面。
                if (!TargetPackages.isLaunchableTarget(action.packageName)) {
                    RunLog.i("Runner", "跳过系统组件窗口动作：${action.packageName}")
                    return true
                }
                return AppLauncher.close(action.packageName)
            }
            ActionType.OPEN_LINK -> return AppLauncher.openLink(action.linkUrl)
            ActionType.SET_VAR -> { vars.set(action.varName, resolveVarValue(action)); return true }
            ActionType.CAPTURE_TO_VAR -> { captureToVar(action); return true }
            ActionType.WAIT -> {
                // 长等待是脚本的正常语��，不能让看门狗误判为卡死：
                // 分段睡眠，每段刷新心跳（同时保持取消及时响应）。
                var left = action.waitMs.coerceAtLeast(0L)
                while (left > 0) {
                    val slice = minOf(left, 1000L)
                    delay(slice)
                    left -= slice
                    pulse("等待 ${action.waitMs}ms")
                }
                return true
            }
            ActionType.TOAST -> { onLog("[提示] ${action.text}"); return true }
            ActionType.STOP -> { onAbnormal?.invoke("脚本已停止"); throw StopScript() }
            ActionType.VAR_DIALOG -> {
                // v2.9.35：变量弹窗动作此前无实现，落 else 被当成功——弹窗从不出现、
                // 变量从不写入，却上报成功，依赖人工输入的分支全部走错。执行器内无法
                // 同步弹窗，显式报"不支持"并失败，不静默伪装成功。
                val msg = "变量弹窗动作需在界面端输入，回放暂不支持：${action.varName}"
                onAbnormal?.invoke(msg)
                return false
            }
            else -> return true
        }
    }

    private suspend fun captureToVar(action: Action) {
        val value: Any? = when (action.varType) {
            dev.nymph.auto.core.model.VarType.COORD, dev.nymph.auto.core.model.VarType.REGION ->
                run {
                    val (rd, cd) = imageScale()
                    vision.findImage(action.imageData, RoiExpr.resolveRegion(action.region), action.imageSimilarity, rd, cd, action.filters)
                }?.let { "${it.cx},${it.cy}" }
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
            runCatching { js.eval(expr.drop(1), vars.live()) }.getOrNull()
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
     * v2.7.0：把一次像素命中换算成**百分比**后喂给该目标的运动预测器。
     * 百分比单位与 [predictedRegion] 的 100×100 参考系一致，避免依赖具体分辨率。
     */
    private fun observeHit(key: String, cxPx: Int, cyPx: Int) {
        val f = frame ?: return
        if (f.width <= 0 || f.height <= 0) return
        motionByKey.getOrPut(key) { MotionPredictor() }.observe(
            100.0 * cxPx / f.width,
            100.0 * cyPx / f.height,
            android.os.SystemClock.elapsedRealtime(),
        )
    }

    /**
     * v2.7.0：用历史命中点外推下一帧位置，把搜索范围收窄到预测点周围。
     * 与脚本自带 region 取**交集**，绝不越出用户限定的搜索区域；关闭调参、
     * 样本不足或预测陈旧时原样返回，行为与 v2.6.0 完全一致。
     */
    private fun predictedRegion(key: String, fallback: Region): Region {
        if (!recognitionTuning.narrowRoi || !recognitionTuning.motionPrediction) return fallback
        val roi = motionByKey[key]
            ?.predictRoi(android.os.SystemClock.elapsedRealtime(), 100, 100, 12.0)
            ?: return fallback
        val l = kotlin.math.max(roi.left, fallback.leftPct)
        val t = kotlin.math.max(roi.top, fallback.topPct)
        val r = kotlin.math.min(roi.right, fallback.rightPct)
        val b = kotlin.math.min(roi.bottom, fallback.bottomPct)
        if (r - l < 1.0 || b - t < 1.0) return fallback
        return Region(l, t, r, b)
    }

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
                    consecutiveMiss = 0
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
                            sb.append("；最佳 NCC ${String.format(Locale.US, "%.2f", best)} / 阈值 ${String.format(Locale.US, "%.2f", th)}")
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
                    // v2.2.0 真机修复：脚本无限循环且目标一直不出现时，旧版每
                    // 2s 就重跑一轮、每次都压缩一张失败截图，90 秒刷几十张 PNG，
                    // 空转烧电且写满调试目录。这里按「连续未命中」次数线性退避
                    // 并封顶：只降频、绝不终止脚本（等待目标出现的正常场景不受影响），
                    // 一旦命中立即清零恢复。退避前刷新心跳，避免被 120s 看门狗误判终止。
                    consecutiveMiss++
                    if (consecutiveMiss >= MISS_BACKOFF_AFTER) {
                        val backoffMs = ((consecutiveMiss - MISS_BACKOFF_AFTER + 1)
                            .coerceAtMost(6) * 400L)
                        if (consecutiveMiss == MISS_BACKOFF_AFTER || consecutiveMiss % 8 == 0) {
                            onLog("连续 $consecutiveMiss 次未命中，空转降频 ${backoffMs}ms（脚本未中止，目标出现即恢复）")
                        }
                        pulse()
                        delay(backoffMs)
                    }
                    return null
                }
                // 等待浮层：上报"正在等待 X 已等待 Ns / 窗口 Mms"
                onWaitStatus?.invoke(WaitStatus(target, elapsed, retryWindowMs))
                // v2.7.0：由 RecognitionTuning 决定采样间隔（默认 33ms 帧同步，
                // 旧版为硬编码 300ms）。物理下限见 ADR，不宣称 1ms。
                delay(recognitionTuning.intervalMs)
            }
        } finally {
            onWaitStatus?.invoke(null)
        }
    }

    /** 图片类重试耗尽：dump 当前屏幕帧到 debugDumpDir（限最近 5 张），返回路径或 null。 */
    private suspend fun dumpMissFrame(target: String): String? {
        val dir = debugDumpDir ?: return null
        // 同一目标最多留 MAX_MISS_DUMPS_PER_TARGET 张现场：无限循环里
        // 每次未命中都全尺寸 PNG 压缩写盘是纯浪费，调试包只需代表性快照。
        val n = missDumpCounts[target] ?: 0
        if (n >= MAX_MISS_DUMPS_PER_TARGET) return null
        missDumpCounts[target] = n + 1
        val path = vision.dumpFrame(dir, target) ?: return null
        val tail = if (n + 1 == MAX_MISS_DUMPS_PER_TARGET)
            "（该目标后续失败截图已抑制，避免无限循环刷盘）" else ""
        onLog("已保存失败现场截图：$path$tail")
        RunLog.i("Script", "失败现场截图：$path")
        return path
    }

    /** 一次手势的可视化描述；null = 该动作不画特效（无触摸动作）。 */
    private class Cue(val kind: VisualKind, val points: FloatArray, val durationMs: Long)

    /**
     * 动作派发统一入口：先（可选）画可视化，再真正执行手势。
     * cue 为 null 时与 v2.3.0 完全一致，零额外开销。
     */
    private suspend fun dispatch(planned: GestureEngine.PlannedGesture, cue: Cue? = null): Boolean {
        if (cue != null) visualize(cue.kind, cue.points, cue.durationMs)
        // P3：从提交到系统回调（含让路等待）单独计时。只取时间戳，不在打点处写日志。
        val gestureStart = android.os.SystemClock.elapsedRealtime()
        val ok = gesture.dispatch(planned)
        accGesture += android.os.SystemClock.elapsedRealtime() - gestureStart
        if (!ok) {
            onAbnormal?.invoke("手势执行失败，已中止")
            return false
        }
        return true
    }

    /**
     * 发送可视化 cue（数据来自最终手势坐标，绝不猜用户手指）。
     * 落点预告仅当用户主动开启 previewEnabled 时才插入 delay——默认配置
     * 不增加任何等待。所有回调都 runCatching 包裹，可视化异常绝不影响脚本。
     */
    private suspend fun visualize(kind: VisualKind, points: FloatArray, durationMs: Long) {
        val sink = onVisualCue ?: return // 未接线：短路，零开销
        val cfg = visualConfigProvider()
        if (!cfg.enabled || !cfg.accepts(kind)) return
        if (cfg.previewEnabled && cfg.previewMs > 0 && kind != VisualKind.PREVIEW) {
            emitCue(sink, VisualKind.PREVIEW, points, cfg.previewMs, cfg)
            pulse("动作落点预告") // 刷新看门狗心跳，避免预告等待被误判终止
            delay(cfg.previewMs)
        }
        emitCue(sink, kind, points, durationMs, cfg)
    }

    private fun emitCue(
        sink: (VisualCue) -> Unit,
        kind: VisualKind,
        points: FloatArray,
        durationMs: Long,
        cfg: VisualConfig,
    ) {
        // 关闭数字角标时把 step 置 0，渲染层据此跳过角标（配置表驱动，不改渲染）。
        val step = if (cfg.stepBadgeEnabled) currentStep else 0
        runCatching {
            sink(
                VisualCue(
                    id = ++cueSeq,
                    kind = kind,
                    // 与 VisualizerLayer.doFrame(frameTimeNanos/1e6) 同为 nanoTime 毫秒基准
                    createdAtMs = System.nanoTime() / 1_000_000L,
                    durationMs = durationMs,
                    pointsPx = points,
                    step = step,
                    totalSteps = totalSteps,
                ),
            )
        }.onFailure { RunLog.w("Visual", "可视化 cue 发送失败：${it.javaClass.simpleName}") }
    }

    /**
     * v2.5.0 回放起始界面校验。
     *
     * 真机录屏中，用户在应用抽屉里连续翻页录制，回放却停在日历界面，
     * 15 次翻页全部作用在错误界面上，且每步都「执行成功」——脚本整体
     * 与实际需求完全不符。被动无障碍录制无法还原页面状态（滚动位置、
     * 列表层级都拿不到），因此这里不猜、不硬凑，只在动作开始前比对
     * 录制起始包名与当前前台包名：不一致就明确中止并告知用户该怎么做，
     * 而不是把一堆动作打在错误界面上还报成功。
     *
     * 老脚本 / 手写脚本没有 startPackage，直接 SKIP，行为与 v2.4.0 完全一致。
     */
    var sceneGuardEnabled: Boolean = true

    private suspend fun checkStartScene(script: Script): Boolean {
        // v2.9.1：结构化判定脚本是否含直接派发的坐标手势。此前守卫只比包名，
        // 应用抽屉 / 桌面主屏 / 搜索页同属一个 launcher 包名 → PROCEED 静默放行，
        // 或 rootInActiveWindow() 取不到 / 停在自家界面 → SKIP 静默放行；
        // 38 个翻页手势全部打在错误界面，日志里连一行界面校验提示都没有。
        val positional = SceneGuard.hasPositionalActions(script.actions.map { it.type })
        if (!sceneGuardEnabled || script.startPackage.isBlank()) {
            // 守卫关闭 / 老脚本无起始包名：仍把位置风险作为非阻断提示送达，
            // 不再像旧版那样让编译期告警只躺在 description 里。
            if (positional) {
                emitSceneNotice(
                    SceneGuard.positionalWarning(
                        script.startPackage,
                        "界面校验已关闭或脚本未记录起始包名",
                    ),
                )
            }
            return true
        }
        fun currentFrontPackage(): String? = runCatching {
            AutoClickService.live()?.rootInActiveWindow()?.packageName?.toString()
        }.getOrNull()
        val current = currentFrontPackage()
        val verdict = SceneGuard.decide(
            recordedPackage = script.startPackage,
            currentPackage = current,
            launchable = { TargetPackages.isLaunchableTarget(it) },
            hasPositionalActions = positional,
        )
        return when (verdict.decision) {
            SceneGuard.Decision.SKIP, SceneGuard.Decision.PROCEED -> true
            SceneGuard.Decision.PROCEED_WITH_WARNING -> {
                // 放行，但告警必达：onLog 进日志页 + RunLog.w 落运行日志 +
                // onSceneNotice 弹 toast，用户不必主动翻日志就能看到。
                emitSceneNotice(verdict.message)
                true
            }
            SceneGuard.Decision.RESTORE_APP -> {
                onLog("界面校验：${verdict.message}")
                val ok = AppLauncher.run(script.startPackage, false)
                if (ok) {
                    delay(450L) // 等目标 Activity 起来，避免首批动作打在旧界面
                    // 拉起的只是应用入口页，仍无法还原录制时的具体页面/滚动位置。
                    if (positional) emitSceneNotice(
                        SceneGuard.positionalWarning(
                            script.startPackage,
                            "已自动打开该应用，但页面与滚动位置仍需手动确认",
                        ),
                    )
                    true
                } else {
                    // v2.9.33：拉起失败不再无条件中止。厂商聚合应用（如
                    // com.hihonor.gameassistant）无标准启动入口、或受包可见性限制时，
                    // getLaunchIntentForPackage 返回 null，旧实现在此把「拉不起来」等同
                    // 「中止脚本」，用户手动进入后仍需反复重跑。重新读取前台包名，
                    // 已进入目标应用即放行；确未进入才中止，并一次性点名要打开的应用。
                    val restore = RestorePolicy.decide(
                        recordedPackage = script.startPackage,
                        currentPackage = currentFrontPackage(),
                        hasPositionalActions = positional,
                    )
                    when (restore.outcome) {
                        RestorePolicy.Outcome.PROCEED -> {
                            emitSceneNotice(restore.message)
                            true
                        }
                        RestorePolicy.Outcome.ABORT -> {
                            onAbnormal?.invoke(restore.message)
                            false
                        }
                    }
                }
            }
            SceneGuard.Decision.REQUIRE_MANUAL -> {
                onAbnormal?.invoke("界面与录制时不一致，已中止。${verdict.message}")
                false
            }
        }
    }

    /**
     * 界面风险告警必达：日志页（onLog）+ 运行日志（RunLog.w）+ 悬浮提示（onSceneNotice）。
     * 只告警不阻断——同包名在原理上无法证明界面一致，误报的代价远小于拦死脚本。
     */
    private fun emitSceneNotice(msg: String) {
        onLog("⚠ 界面提示：$msg")
        RunLog.w("Runner", "界面提示：$msg")
        runCatching { onSceneNotice?.invoke(msg) }
    }

    private suspend fun runListeners(list: List<Action>) {
        // v2.9.35：此前用空 Script() 作上下文，导致监听动作里的中止条件
        // （abortCondition）恒为空检查、嵌套监听器被忽略。改用当前运行脚本作
        // 上下文，监听动作同样受中止条件保护；GOTO 仍在监听器内禁用防止控制流逃逸。
        val ctx = currentScript ?: Script()
        list.forEach { l -> if (l.type != ActionType.GOTO) runAction(l, ctx, inListener = true) }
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

    /**
     * 图片模板的尺度基准（v2.3.0 真 bug 修复）。
     *
     * 旧版所有 findImage / diagnoseImage / imageExists 都把 refDpi 传 0.0，
     * [ImageFinder] 的 scalesOf 里 `ratio = if (refDpi > 0.01) curDensity/refDpi
     * else 1.0` 恒等于 1.0 —— 即脚本里记录的 refWidth/refHeight
     * （导入器会写入，坐标映射也用）**从未参与模板缩放**，只在方向告警里
     * 露过面。跨分辨率导入的脚本，模板尺寸与当前屏幕不匹配时必然全灭，
     * 真机日志反复出现「分辨率与脚本错配 / NCC 0.00」正是这个症状。
     *
     * 这里把 (脚本参考屏宽, 当前屏宽) 作为 (refDpi, curDensity) 传入，
     * ratio 即模板应缩放的倍数。脚本未记录参考分辨率时退回 (0.0, 1.0)，
     * 保持原有固定尺度档，不引入回归。
     */
    private fun imageScale(): Pair<Double, Double> {
        val f = frame
        return if (f != null && f.width > 0 && scriptRefW > 0) {
            scriptRefW.toDouble() to f.width.toDouble()
        } else 0.0 to 1.0
    }

    class StopScript : Exception()

    /**
     * 中止条件命中（对标自动精灵 break 条件）：预期内停止整个脚本。
     * 与 [ScriptAbort]（致命错误）区分——命中方在 UI 归因为"预期内中止"，
     * 对应动作是"确认中止条件是否符合预期，或调整后重跑"。
     */
    class AbortHit(message: String) : Exception(message)

    /** 致命错误：继续执行无意义（如屏幕尺寸不可用），中止整个脚本。 */
    class ScriptAbort(message: String) : Exception(message)

    companion object {
        /** 连续未命中达到该值后开始空转退避（每次 +400ms，封顶 2.4s）。 */
        private const val MISS_BACKOFF_AFTER = 3
        /** 同一失败目标本次运行最多保留的现场截图张数。 */
        private const val MAX_MISS_DUMPS_PER_TARGET = 2
        const val MAX_DEPTH = 8

        /**
         * 次数同步变量名（对标自动精灵）：每个动作执行后写入"该动作累计
         * 运行次数"，JS 条件 / RUN_JS 代码可读 vars.__runCount。
         */
        const val RUN_COUNT_VAR = "__runCount"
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
            "电源键" -> {
                // v2.9.24：GLOBAL_ACTION_LOCK_SCREEN 自 API 28 起才有定义。
                // 低版本上该常量会被内联成 8 并下发一个未定义动作，
                // performGlobalAction 静默返回 false —— 明确不支持而不是下发无效动作。
                if (android.os.Build.VERSION.SDK_INT < 28) return false
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            }
            else -> return false // 其余按键需 IME
        }
        return svc.global(g)
    }
}

/** 应用打开/关闭（显式 Intent + 包可见性已声明）。 */
object AppLauncher {
    /** 结束目标进程所需权限；本应用按「权限零新增」约束不声明，恒为未授予。 */
    private const val PERMISSION_KILL_BACKGROUND =
        android.Manifest.permission.KILL_BACKGROUND_PROCESSES

    fun run(pkg: String, restart: Boolean): Boolean {
        val ctx = AutoClickService.live() ?: return false
        return runCatching {
            val pm = ctx.packageManager
            // v2.9.33：部分厂商聚合应用（如 com.hihonor.gameassistant）没有可被
            // getLaunchIntentForPackage 解析的标准 CATEGORY_LAUNCHER 入口。先取标准入口，
            // 取不到再退而求解显式 setPackage 的 MAIN intent——在包可见性允许解析到目标
            // Activity 的设备上可补齐这一缺口。<queries> 仅声明 MAIN intent，解析可能因
            // Android 11+ 包可见性失败；这是尽力而为，失败交由 RestorePolicy 裁决，不再
            // 直接等同中止。不引入 shell / monkey（权限与进程契约不变）。
            val intent = pm.getLaunchIntentForPackage(pkg)
                ?: explicitMainIntent(ctx, pkg)
                ?: return false
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            // v2.9.24：结束进程与启动解耦。旧实现把 killBackgroundProcesses 与
            // startActivity 放在同一个 runCatching 里，而未声明
            // KILL_BACKGROUND_PROCESSES 权限 → 必然抛 SecurityException → 直接
            // 跳过 startActivity，于是「关闭并重启应用」100% 不启动且只返回 false。
            if (restart) killIfPermitted(ctx, pkg)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /**
     * v2.9.35：关闭应用（对标自动精灵"关闭应用"）。此前 CLOSE_APP 与 OPEN_APP
     * 共用 [run] 分支，导致"关闭"实际执行"启动"，语义完全反转。
     *
     * 本应用按权限零新增约束不声明 KILL_BACKGROUND_PROCESSES，因此无法强杀
     * 第三方进程；可行且语义正确的降级是"退到桌面"——让目标应用不再处于前台，
     * 后续坐标动作打在桌面上，符合用户"先退出某 App"的意图。有权限的特殊设备
     * 上再叠加 killBackgroundProcesses 真正结束进程。
     */
    fun close(pkg: String): Boolean {
        val ctx = AutoClickService.live() ?: return false
        // 有权限时尽力结束进程（本应用恒无，属罕见授权设备路径）
        killIfPermitted(ctx, pkg)
        return runCatching {
            val home = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_HOME)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(home)
            RunLog.i("Runner", "已退到桌面（关闭应用 ${pkg} 的前台显示）")
            true
        }.getOrDefault(false)
    }

    /**
     * 显式包名的 MAIN 入口兜底：解析不到返回 null。
     *
     * 与 [TargetPackages.isLaunchableTarget] 的纯字符串判定不同，这里真实查询
     * PackageManager，用于补齐「有可启动 Activity、但无 CATEGORY_LAUNCHER 入口」的厂商应用。
     * 受包可见性限制时 resolve 可能返回 null，属预期边界，不做异常外抛。
     */
    private fun explicitMainIntent(ctx: android.content.Context, pkg: String): android.content.Intent? {
        val probe = android.content.Intent(android.content.Intent.ACTION_MAIN).setPackage(pkg)
        val resolved = runCatching {
            ctx.packageManager.resolveActivity(probe, 0)
        }.getOrNull() ?: return null
        return probe.setComponent(resolved.activityInfo.let {
            android.content.ComponentName(it.packageName, it.name)
        })
    }

    /**
     * 尽力结束目标进程：无权限时只记日志，不阻断启动。
     *
     * 权限在本应用里恒为未授予（不新增权限），因此该分支实际上总是跳过结束进程，
     * 启动语义与「打开应用」一致；保留权限判定是为了在用户通过系统设置手工授予
     * 的特殊设备上仍能真正重启。
     */
    @android.annotation.SuppressLint("MissingPermission")
    private fun killIfPermitted(ctx: android.content.Context, pkg: String) {
        val granted = runCatching {
            ctx.checkSelfPermission(PERMISSION_KILL_BACKGROUND) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            RunLog.i("Runner", "未授予结束进程权限，跳过结束进程，直接启动目标应用")
            return
        }
        runCatching {
            val am = ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE)
                as android.app.ActivityManager
            am.killBackgroundProcesses(pkg)
        }.onFailure {
            RunLog.w("Runner", "结束进程失败（${it.javaClass.simpleName}），继续启动目标应用")
        }
    }

    /**
     * 打开链接（对标自动精灵"打开链接"动作）：Intent.ACTION_VIEW。
     * 无scheme 时补 https://（用户常只写域名）；无任何应用可处理时返回
     * false（由上层记失败日志），不弹系统选择器循环。
     */
    fun openLink(url: String): Boolean {
        val ctx = AutoClickService.live() ?: return false
        val raw = url.trim()
        if (raw.isEmpty()) return false
        val full = if (raw.contains("://")) raw else "https://$raw"
        return runCatching {
            val intent = android.content.Intent(
                android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse(full),
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            // 先探测再启动：不可处理时不走 startActivity 的抛异常路径，
            // 失败原因可区分（无浏览器 vs 其他）
            if (intent.resolveActivity(ctx.packageManager) == null) return false
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
