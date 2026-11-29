// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.design

import dev.nymph.auto.core.model.Action
import dev.nymph.auto.core.model.ActionType
import dev.nymph.auto.core.model.Combine
import dev.nymph.auto.core.model.Condition
import dev.nymph.auto.core.model.ConditionKind
import dev.nymph.auto.core.model.CoordUnit
import dev.nymph.auto.core.model.MatchEngine
import dev.nymph.auto.core.model.Region
import dev.nymph.auto.core.model.SceneRule
import dev.nymph.auto.core.model.Script
import kotlinx.serialization.Serializable

/**
 * 场景画布（Scene Canvas）——「截取原画质截图当画布 → 在画布上框坐标与特征」操作逻辑的
 * **可持久化载体**（core 纯 JVM，零 Android 依赖）。
 *
 * ## 为什么需要它（对应用户"强调后续维护"）
 *
 * 旧 `FeatureCaptureDialog` 是「实时屏幕上框一小块 → 裁成特征小图」，整帧底图不留存：
 * 脚本保存后，用户再打开只看到一个孤立的小图，**回不到当时的完整画面**去改坐标限制区、
 * 增删特征框。本模型把「一张底图 + 画在其上的全部框」整体存进脚本：
 *
 * ```
 * SceneCanvas（一次拾取会话 = 一张原画质底图）
 *  ├─ backgroundKey : String   底图在 Script.assets 里的 key（整帧原画质 PNG base64）
 *  ├─ widthPx/heightPx         底图像素尺寸（把百分比框换回像素用）
 *  ├─ rotation                 抓帧时屏幕方向（0/1/2/3）
 *  ├─ bind                     方向绑定（横屏画布在竖屏失活）
 *  ├─ combine/minCount         多特征组合方式（N 个同时出现才触发）
 *  ├─ clickZone : Region       落点限制区——只约束"点哪里"，与特征搜索窗解耦
 *  ├─ pointX/pointY            点击落点（百分比）
 *  └─ features : List[Feature] 触发特征框（各自 region/阈值/模板 key/标签）
 * ```
 *
 * 保存后重开编辑器：按 [backgroundKey] 从 assets 取回底图铺成画布，按上述字段还原所有框，
 * 用户可在同一张图上继续增删框、改阈值、挪落点——这就是"后续维护"。
 *
 * ## 存量脚本零回归
 *
 * 带默认值 + kotlinx `ignoreUnknownKeys`/`encodeDefaults`：老脚本无 `canvas` 字段时为 null，
 * 运行链完全不读它，行为与 v3.0.0 逐字一致；`schemaVersion` 保持 1，无迁移链。
 */
@Serializable
data class SceneCanvas(
    /** 底图在 Script.assets 中的 key，形如 `canvas:<16hex>`；空 = 未抓帧。 */
    val backgroundKey: String = "",
    /** 抓帧时的屏幕方向（Surface.ROTATION_*，0/1/2/3）。 */
    val rotation: Int = 0,
    /** 方向绑定：横屏画布在竖屏失活（fail-closed）。 */
    val bind: SceneBoard.OrientationBinding = SceneBoard.OrientationBinding.ANY,
    /** 多特征组合方式。默认 ALL——N 个特征同时出现才触发（用户明确要的语义）。 */
    val combine: Combine = Combine.ALL,
    /** combine=N 时至少命中个数。 */
    val minCount: Int = 1,
    /** 落点限制区：只约束点击落点，不再兼作特征搜索窗。空区（全屏）等于不约束。 */
    val clickZone: Region = Region(),
    /** 点击落点（百分比 0–100）。v3.0.4 起仅作老画布脚本的单点兼容，新画布用 [points]。 */
    val pointX: Double = 50.0,
    val pointY: Double = 50.0,
    /** 底图像素尺寸，编译期写入 SceneRule.templateSrc 供跨分辨率几何校验/残差核对。 */
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    /**
     * 画板上的特征框（可为 0 个）。S3 起 [features] 的**全部有效项**编成一条
     * `Condition(COMBINE, combine, children=m×APPEAR_IMAGE)` 合取门控，挂在编译产物的
     * 第 1 条点位 Action 上；第 1 个有效特征兼作「锁点锚」提供落点几何，其余只作合取校验。
     */
    val features: List<CanvasFeature> = emptyList(),
    /**
     * N 个编号点位：每个点位相对锁点锚、各自绑手势与间隔，编译期产出一条顶层 Action
     * （各带 Relative clickOffset）。只有第 1 条挂 COMBINE 合取门控作关联载体，其余 N−1 条
     * 不挂 condition、运行链不进 specs/rules，命中后按序展开共享载体同帧观测。
     * 空 = 老画布脚本，由 [compileToActions] 降级为单 TAP（用 pointX/pointY）。
     */
    val points: List<CanvasPoint> = emptyList(),
    /**
     * v3.2.0 可嵌套组合树：非空时 [compileToActions] 用它编出嵌套 `Condition(COMBINE)`，
     * 表达「(A∧B)∨(C∧D)」这类多层布尔结构。null（默认）= 老扁平 combine/minCount 门控，
     * 与 v3.1.4 逐字一致。树中任一叶子引用的特征模板无效时**整条 fail-closed**（不派发），
     * 绝不静默降级成「部分满足即触发」。
     */
    val logicTree: LogicGroup? = null,
) {
    /**
     * 组合逻辑树节点。一个组有自身 combine/minCount，children 每项要么引用一个
     * [CanvasFeature.id]（对应一条 APPEAR_IMAGE），要么是嵌套子组。递归 data class 由
     * kotlinx-serialization 原生支持；老脚本无此字段为 null。
     */
    @Serializable
    data class LogicGroup(
        val id: String = "",
        val combine: Combine = Combine.ALL,
        val minCount: Int = 1,
        val children: List<LogicTerm> = emptyList(),
    ) {
        /** 树项：featureId 非空=引用特征叶子；group 非空=嵌套子组。两者都应只填其一。 */
        @Serializable
        data class LogicTerm(
            val featureId: String = "",
            val group: LogicGroup? = null,
        )
    }

    /** 点位手势类型（编译映射到 ActionType，不新增 Action 字段）。 */
    @Serializable
    enum class PointGesture {
        TAP,        // 轻击 → ActionType.TAP
        MULTI_TAP,  // 双击 → ActionType.MULTI_TAP(times=2)
        LONG_PRESS, // 长按 → ActionType.LONG_PRESS
        SWIPE,      // 滑动 → ActionType.SWIPE(x,y → x2,y2)
    }

    /**
     * 一个编号点位：相对锚的落点 + 手势 + 间隔。
     *
     * v3.2.0 双存储：[xPx]/[yPx] 为抓帧原画上的**绝对像素**落点，[x]/[y] 为归一化百分比
     * （0–100）。两者互为冗余、以像素为原画精度真源、百分比为跨分辨率通用表示；
     * [pixelX]/[pixelY] 提供「有像素用像素、否则由百分比派生」的统一读口径。
     *
     * 稳定编号：[ordinal] 是用户可见 ①②③ 的**渲染层序号**，与底层身份 [id]（UUID）解耦；
     * 删除中间点位后其余点位序号不重排。老画布脚本无 ordinal 时渲染层回退到列表下标，
     * 行为与 v3.1.4 逐字一致。
     */
    @Serializable
    data class CanvasPoint(
        val id: String,
        val label: String = "",
        /** 点位百分比坐标（画布底图 0–100）。 */
        val x: Double = 50.0,
        val y: Double = 50.0,
        /**
         * 抓帧原画上的绝对像素落点。-1 = 未记录（老脚本 / 新点尚未写回），此时由百分比派生。
         */
        val xPx: Int = -1,
        val yPx: Int = -1,
        /**
         * 稳定渲染序号（1 起）。0 = 老脚本未设置，渲染层回退列表下标 (idx+1)。
         */
        val ordinal: Int = 0,
        /** 滑动终点（仅 SWIPE 用）。 */
        val x2: Double = 0.0,
        val y2: Double = 0.0,
        val gesture: PointGesture = PointGesture.TAP,
        /** 动作前等待（毫秒），作点位间隔。 */
        val waitMs: Long = 0,
        val holdMs: Long = 100,
        val durationMs: Long = 300,
        /**
         * v3.2.2 每点点击范围（原画像素半径）。0 = 精确点（老脚本逐字一致）；
         * >0 = 落点在 ±半径内随机偏移采样（复用 Action.jitterPx 通道，兼作拟人化抖动）。
         * 仅影响落点几何，不改手势类型枚举。
         */
        val touchRadiusPx: Int = 0,
        /**
         * v3.2.2 多点执行关系。-1 = 顺序执行（默认，老脚本一致）；
         * -2 = 与前序所有点位同时（同一合取命中帧组播）；
         * >=0 = 在指定下标点位触发后延迟 waitMs 执行。
         */
        val startAfter: Int = -1,
        /**
         * true = 显式用绝对 PCT 兜底（不写 clickOffset，走 resolveSceneClick 的 Absolute 分支）；
         * false（默认）= 写 Relative clickOffset，以锚匹配中心 + 偏移落点。绝不静默退化。
         */
        val useAbsolute: Boolean = false,
    ) {
        /** 原画像素 X：有像素真源用像素，否则按底图宽度由百分比派生。 */
        fun pixelX(widthPx: Int): Int =
            if (xPx >= 0) xPx else (x / 100.0 * widthPx).toInt()

        /** 原画像素 Y：有像素真源用像素，否则按底图高度由百分比派生。 */
        fun pixelY(heightPx: Int): Int =
            if (yPx >= 0) yPx else (y / 100.0 * heightPx).toInt()

        /** 用户可见序号：稳定序号优先，0（老脚本）回退到列表下标 +1。 */
        fun displayOrdinal(indexFromZero: Int): Int =
            if (ordinal > 0) ordinal else indexFromZero + 1
    }
    /** 画布上的一个触发特征框。模板存 assets，这里只存 key + 几何 + 阈值。 */
    @Serializable
    data class CanvasFeature(
        val id: String,
        /** 用户可读名（UI 直接渲染，如"特征1·按钮"）。 */
        val label: String = "",
        /** 框在底图上的归一化矩形（百分比）。 */
        val region: Region = Region(),
        /** 该框独立的相似度阈值（百分制 0–100）。 */
        val similarity: Int = SceneBoard.DEFAULT_SIMILARITY,
        /** 该框原画质模板在 Script.assets 中的 key，形如 `feat:<16hex>`。 */
        val templateKey: String = "",
        /**
         * v3.2.2 匹配引擎选择。NCC（默认）= 传统灰度模板匹配，老脚本逐字一致；
         * STRUCT = 关键点结构匹配（ORB+RANSAC，opt-in）。引擎只影响判分来源，
         * 阈值仍走同一 0–100 百分制与 applyThresholds 通道。
         */
        val matchEngine: MatchEngine = MatchEngine.NCC,
    )

    /** 该画布是否已有可用底图。 */
    fun hasBackground(): Boolean = backgroundKey.isNotBlank()

    /** 该画布是否配置了至少一个特征框。 */
    fun hasFeatures(): Boolean = features.isNotEmpty()

    /** 用户可读的框数量摘要（UI 直接渲染）。 */
    fun summary(): String =
        "${features.size} 个特征 · ${SceneBoard.combineLabel(combine)} · ${SceneBoard.bindingLabel(bind)}"

    /**
     * S3：把画布编译为**顶层 Action 列表**（路径乙——画布只做可视化编辑视图，
     * 保存时编译进现有 Action/sceneRule，运行链只读 Action、绝不读 canvas）。
     *
     * - 合取门控：[features] 的全部有效项编成一条 `Condition(COMBINE, combine, children=m×
     *   APPEAR_IMAGE)`，只挂在编译产物的第 1 条点位 Action 上；第 1 个有效特征兼作锁点锚。
     * - N 点位：[points] 每条产出一个顶层 Action，各带 `clickOffset` = 点位百分比 −
     *   锁点锚中心百分比（Relative），`useAbsolute=true` 时才退回绝对；N−1 条不挂门控。
     * - 按序 + 间隔：返回列表即编号顺序，引擎在载体命中后按序展开派发；每个 Action 的
     *   `waitMs` 作点位间隔。
     *
     * @return 编译后的动作列表；无任何有效特征模板（未框特征 / 模板未裁出）返回空列表。
     */
    fun compileToActions(assets: Map<String, String>): List<Action> {
        // S3：m 个有效特征（模板非空的才参与合取）。第一个有效特征作唯一「锁点锚」：
        // 落点偏移、几何基准、首条 spec 的落点都相对它的区域中心（与 resolveSceneClick 同口径）。
        // 其余特征只作合取校验，不提供落点。
        val validFeatures = features.mapNotNull { f ->
            val b64 = assets[f.templateKey]?.takeIf { it.isNotBlank() }
            if (b64 == null) null else f to b64
        }
        if (validFeatures.isEmpty()) return emptyList()
        val anchor = validFeatures.first().first
        val anchorB64 = validFeatures.first().second
        // 锚中心（百分比）——与 resolveSceneClick 读取 anchorRectPct 中心同口径。
        val anchorCx = (anchor.region.leftPct + anchor.region.rightPct) / 2.0
        val anchorCy = (anchor.region.topPct + anchor.region.bottomPct) / 2.0

        // S3 门控载体：Condition(COMBINE, ALL/N, children=m×APPEAR_IMAGE)。
        // 每个 child 来自一个 feature：自己的模板 / 阈值 / 搜索区。装配期逐条展开进
        // 同一次 findTemplates（同帧）；合取语义由 children 的 present 聚合得到。
        // 合取标记只落 Condition，绝不挪用 S4 的 SceneRule.globalFingerprint/globalMethod。
        // v3.2.0 门控二选一：
        // - logicTree == null → 老扁平 COMBINE(combine, m×APPEAR_IMAGE)，逐字等价 v3.1.4；
        // - logicTree != null → 递归编嵌套 Condition(COMBINE)（底层 ExprEngine.eval 已递归）。
        //   任一叶子引用的特征无有效模板、或子组为空 → 返回 null → 整条 fail-closed 不派发，
        //   绝不静默降级成「部分满足即触发」。
        val featureById = validFeatures.associate { (f, b64) -> f.id to (f to b64) }
        fun leafCondition(f: CanvasFeature, b64: String, forceNcc: Boolean = false) = Condition(
            kind = ConditionKind.APPEAR_IMAGE,
            imageData = b64,
            imageSimilarity = f.similarity.coerceIn(1, 100),
            region = f.region,
            repeatCheckUntilOk = false,
            // v3.2.3：引擎随子特征落盘（STRUCT 只用于「还在不在」，不产生落点）。
            // 锚点决定点击位置，STRUCT 无位置信息 → 编译期就把锚点钉死为 NCC，
            // 保证「落盘数据」与「运行时实际引擎」一致，不留语义漂移。
            matchEngine = if (forceNcc) MatchEngine.NCC else f.matchEngine,
        )
        fun buildGate(group: LogicGroup): Condition? {
            if (group.children.isEmpty()) return null
            val kids = mutableListOf<Condition>()
            for (term in group.children) {
                val child: Condition = when {
                    term.group != null -> buildGate(term.group) ?: return null
                    term.featureId.isNotBlank() -> {
                        val (f, b64) = featureById[term.featureId] ?: return null
                        leafCondition(f, b64, forceNcc = f.id == anchor.id)
                    }
                    else -> return null
                }
                kids += child
            }
            return Condition(
                kind = ConditionKind.COMBINE,
                combine = group.combine,
                runCountLimit = group.minCount,
                children = kids,
            )
        }
        val gateCondition: Condition? = if (logicTree != null) {
            buildGate(logicTree)
        } else {
            Condition(
                kind = ConditionKind.COMBINE,
                combine = combine,
                runCountLimit = minCount,
                children = validFeatures.map { (f, b64) ->
                    leafCondition(f, b64, forceNcc = f.id == anchor.id)
                },
            )
        }
        if (gateCondition == null) return emptyList()
        fun anchorRule(ox: Double?, oy: Double?) = SceneRule(
            searchRoi = anchor.region,
            anchorRectPct = anchor.region,
            // 相对锚定核心：点位百分比 − 锚中心百分比；useAbsolute 时为 null → 走 Absolute。
            clickOffsetXPct = ox,
            clickOffsetYPct = oy,
            templateSrcW = widthPx,
            templateSrcH = heightPx,
            pickRotation = rotation,
            similarity = anchor.similarity.coerceIn(1, 100),
            // 收紧落点偏差护栏：画布是原画质底图，锚中心匹配须精确；默认 15pp 过松，
            // 编译期写更紧值，超阈即 SuspiciousMismatch → failLoudSkip（见交付轻项 4）。
            locMaxDeviationPct = MAX_DEV_PCT,
            // 默认 ON_APPEAR / cooldown=0 / mutexGroup=null ——不设互斥组，
            // 避免 planSceneFiringStateful 的同组压制把多点位合成一条。
            // v3.2.3：锚点决定落点，STRUCT 无位置信息 → 锚点恒用 NCC（引擎字段仅
            // 供合取子特征使用，见 SceneBoard/leafCondition）。
            matchEngine = MatchEngine.NCC,
        )

        // S3 编译形状（ADR-074 确认 3）：N 条顶层 Action 里只有第 1 条挂 COMBINE 合取门控
        // （它兼挂自身 sceneRule.clickOffset，作「关联载体」）；其余 N−1 条只带 Relative
        // clickOffset、不挂 condition —— 运行链据此把它们排除在 specs/rules 之外，
        // 合取命中后按 desc tag + 下标升序展开为 N 点位按序派发，共享载体同帧 observation。
        if (points.isNotEmpty()) {
            return points.mapIndexed { idx, p ->
                val type = when (p.gesture) {
                    PointGesture.TAP -> ActionType.TAP
                    PointGesture.MULTI_TAP -> ActionType.MULTI_TAP
                    PointGesture.LONG_PRESS -> ActionType.LONG_PRESS
                    PointGesture.SWIPE -> ActionType.SWIPE
                }
                val (ox, oy) = if (p.useAbsolute) null to null
                else (p.x - anchorCx) to (p.y - anchorCy)
                Action(
                    type = type,
                    desc = CANVAS_ACTION_TAG + (p.label.ifBlank { "点位${idx + 1}" }),
                    unit = CoordUnit.PCT,
                    // 绝对 PCT 仅作显式兜底；Relative 下 x/y 仍写入供 no-loc 分支参考，
                    // 但引擎在 Relative 分支用「匹配中心 + clickOffset」覆盖它。
                    x = p.x,
                    y = p.y,
                    x2 = p.x2,
                    y2 = p.y2,
                    waitMs = p.waitMs.coerceAtLeast(0),
                    holdMs = p.holdMs,
                    durationMs = p.durationMs,
                    // v3.2.2 每点点击范围：半径像素经 jitterPx 通道在运行期作 ±半径随机偏移采样。
                    jitterPx = p.touchRadiusPx.coerceAtLeast(0),
                    times = if (p.gesture == PointGesture.MULTI_TAP) 2 else 1,
                    imageData = anchorB64,
                    imageSimilarity = anchor.similarity,
                    region = anchor.region,
                    // 只有载体（idx=0）挂合取门控；N−1 条不挂，运行链不进 specs/rules。
                    condition = if (idx == 0) gateCondition else null,
                    sceneRule = anchorRule(ox, oy),
                )
            }
        }

        // 老画布脚本兼容：无 points 时降级为单 TAP（载体即唯一命中点，挂合取门控）。
        val ox = pointX - anchorCx
        val oy = pointY - anchorCy
        return listOf(
            Action(
                type = ActionType.TAP,
                desc = CANVAS_ACTION_TAG + "画布落点",
                unit = CoordUnit.PCT,
                x = pointX,
                y = pointY,
                imageData = anchorB64,
                imageSimilarity = anchor.similarity,
                region = anchor.region,
                condition = gateCondition,
                sceneRule = anchorRule(ox, oy),
            ),
        )
    }

    companion object {
        /**
         * 画布编译产出的 Action.desc 前缀标记：EditorScreen 据此在再次编辑时替换旧产物，
         * 而不碰用户手工添加的动作。稳定常量，不新增 Action 字段。
         */
        const val CANVAS_ACTION_TAG = "画布·"

        /**
         * v3.2.2 点位序号的 Unicode 圆圈数字渲染（用户可见 ①②③④）。
         * 1–20 用 U+2460 起的带圈数字；21 及以上退化为括号数字 "(21)"，
         * 避免 Unicode 带圈字符在 20 以上不可读。入参为 1 起的可见序号。
         */
        fun circledOrdinal(ordinal: Int): String = when (ordinal) {
            in 1..20 -> ('①'.code + ordinal - 1).toChar().toString()
            else -> "($ordinal)"
        }

        /** 画布底图 asset key 前缀（与特征模板、其它资源区分）。 */
        const val BG_PREFIX = "canvas:"
        /** 特征模板 asset key 前缀。 */
        const val FEAT_PREFIX = "feat:"

        /** 画布编译产物的落点偏差护栏（曼哈顿 pp）：比引擎默认 15 更紧。 */
        const val MAX_DEV_PCT = 8.0

        /**
         * 把画布编译进脚本（EditorScreen 保存的唯一入口，测试共用同一函数）。
         * 用 desc 前缀替换旧产物、不碰手工动作。S3：合取后画布只有 1 条门控规则会触发
         * （N−1 点位不进 rules、由运行链按序展开），故 K 保持 1——不再设为点位数，
         * 避免混合脚本里其他场景规则被同轮多放。
         */
        fun mergeInto(script: Script, canvas: SceneCanvas, assets: Map<String, String>): Script {
            val compiled = canvas.compileToActions(assets)
            val kept = script.actions.filterNot { it.desc.startsWith(CANVAS_ACTION_TAG) }
            // v3.0.3 S4：画布有原画质底图 → 把它登记为脚本级整图校验基线，启用 NCC 整图门。
            // 生效边界仅「同宽高比 + 同方向 + 同 UI」；阈值保守初值、待真机回调、宁可不点。
            // 无底图（老画布 / 未抓帧）→ 保持 OFF，运行链跳过整图门，逐字零回归。
            val hasBg = canvas.hasBackground() && assets.containsKey(canvas.backgroundKey)
            val verifyMethod = if (hasBg) dev.nymph.auto.core.model.GlobalVerifyMethod.NCC
                               else dev.nymph.auto.core.model.GlobalVerifyMethod.OFF
            val fingerprintKey = if (hasBg) canvas.backgroundKey else ""
            return script.copy(
                canvas = canvas,
                assets = assets,
                actions = kept + compiled,
                sceneDriven = compiled.isNotEmpty(),
                sceneMaxFiringPerRound = 1.coerceAtLeast(1),
                globalFingerprint = fingerprintKey,
                globalMethod = verifyMethod,
                globalVerifySimilarity = Script.DEFAULT_GLOBAL_VERIFY_SIMILARITY,
            )
        }
    }
}
