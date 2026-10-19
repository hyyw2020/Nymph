package dev.nymph.auto.core.runner

import dev.nymph.auto.core.model.Action
import dev.nymph.auto.core.model.ActionType
import dev.nymph.auto.core.model.Condition
import dev.nymph.auto.core.model.ConditionKind
import dev.nymph.auto.core.model.Script

/**
 * 脚本依赖清单（裁定阶段 2）——落库一份，列表页直显 + 预检逐项比对。
 *
 * 例："依赖：无障碍 · 截图 · 1080×2400 · 竖屏 · 支付宝 v10.3"
 */
data class ScriptDeps(
    /** 脚本打开/关闭的目标包名（OPEN_APP/CLOSE_APP 动作收集，去重排序）。 */
    val packages: List<String> = emptyList(),
    /** 是否依赖截图通道（含图片模板/图片条件/文字条件任一步即依赖）。 */
    val needsScreenshot: Boolean = false,
    val refWidth: Int = 0,
    val refHeight: Int = 0,
    val refRotation: Int = 0,
    /** 脚本含图片步骤的总数（UI 展示"其中 N 步依赖截图"）。 */
    val imageStepCount: Int = 0,
) {
    /** 列表页一行依赖描述。 */
    fun oneLine(): String = buildList {
        add("无障碍")
        if (needsScreenshot) add("截图")
        if (refWidth > 0 && refHeight > 0) add("${refWidth}×$refHeight")
        if (refRotation != 0) add(if (refRotation == 1 || refRotation == 3) "横屏" else "竖屏")
        packages.forEach { add(it) }
    }.joinToString(" · ")
}

/** 从脚本推导依赖清单（递归 children 与监听动作）。 */
fun Script.dependencies(): ScriptDeps {
    val packages = linkedSetOf<String>()
    var imageSteps = 0
    fun walk(a: Action) {
        when (a.type) {
            ActionType.OPEN_APP, ActionType.CLOSE_APP ->
                if (a.packageName.isNotEmpty()) packages += a.packageName
            else -> Unit
        }
        if (a.type == ActionType.CLICK_IMAGE ||
            a.type == ActionType.CLICK_TEXT ||
            a.condition?.kind == ConditionKind.APPEAR_IMAGE ||
            a.condition?.kind == ConditionKind.APPEAR_TEXT ||
            a.postCondition?.kind == ConditionKind.APPEAR_IMAGE ||
            a.postCondition?.kind == ConditionKind.APPEAR_TEXT
        ) {
            imageSteps++
        }
        a.children.forEach { walk(it) }
        a.listeners.all().forEach { walk(it) }
    }
    actions.forEach { walk(it) }
    return ScriptDeps(
        packages = packages.toList(),
        needsScreenshot = imageSteps > 0,
        refWidth = refWidth,
        refHeight = refHeight,
        refRotation = refRotation,
        imageStepCount = imageSteps,
    )
}

/** 运行环境快照（app 层探测后注入）。 */
data class EnvironmentSnapshot(
    val a11yOnline: Boolean = false,
    val screenshotSupported: Boolean = false,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val screenRotation: Int = 0,
    /** 已安装包名集合（预检只查集合包含，不查版本号——版本号查询成本高且易误报）。 */
    val installedPackages: Set<String> = emptySet(),
    /** AAPM 状态（由 CapabilityMatrix 先行判定后传入，避免重复探测）。 */
    val aapmEnabled: Boolean = false,
)

/** 预检报告：OK 或带具体差异的拦截原因列表。 */
data class PreflightReport(
    val ok: Boolean,
    val problems: List<String> = emptyList(),
) {
    /** 拦截时的一句话说明（含全部差异）。 */
    fun explain(): String = if (ok) "预检通过" else "预检未通过：" + problems.joinToString("；")
}

/**
 * 预检（裁定阶段 3.1）——把"回放失败才发现"提前到"跑之前就知道"。
 *
 * 逐项比对：无障碍 / AAPM / 截图能力 / 屏幕方向与宽高比 / 目标包已安装。
 * 任一项不匹配即拦截并说明差在哪，绝不静默放行。
 */
object Preflight {

    fun check(script: Script, env: EnvironmentSnapshot): PreflightReport {
        val problems = mutableListOf<String>()
        val deps = script.dependencies()
        if (!env.a11yOnline) problems += "无障碍服务未开启"
        if (env.aapmEnabled) problems += "AAPM 已开启（自动化工具无豁免）"
        if (deps.needsScreenshot && !env.screenshotSupported) {
            problems += "脚本有 $deps.imageStepCount 步依赖截图，但当前系统不支持（需 Android 11+）"
        }
        if (deps.refWidth > 0 && deps.refHeight > 0 && env.screenWidth > 0 && env.screenHeight > 0) {
            val refPortrait = deps.refHeight > deps.refWidth
            val curPortrait = env.screenHeight > env.screenWidth
            if (refPortrait != curPortrait) {
                problems += "屏幕方向与脚本相反（脚本 ${deps.refWidth}×${deps.refHeight}，" +
                    "当前 ${env.screenWidth}×${env.screenHeight}）"
            } else {
                val refRatio = deps.refWidth.toDouble() / deps.refHeight
                val curRatio = env.screenWidth.toDouble() / env.screenHeight
                if (kotlin.math.abs(refRatio - curRatio) / refRatio > 0.25) {
                    problems += "屏幕宽高比差异较大（脚本 ${deps.refWidth}×${deps.refHeight}，" +
                        "当前 ${env.screenWidth}×${env.screenHeight}），图片匹配大概率失败"
                }
            }
        }
        val missing = deps.packages.filter { it !in env.installedPackages }
        if (missing.isNotEmpty()) problems += "目标应用未安装：${missing.joinToString("、")}"
        return PreflightReport(problems.isEmpty(), problems)
    }
}

/**
 * 失败四类归因（裁定阶段 4）——失败提示按类给出对应动作。
 *
 * 坐标/断言失败 → 定点重拾取；等待超时 → 改等待条件；通道掉线 → 重连；
 * 环境不匹配 → 预检已拦截，给出具体差异。
 */
enum class FailReason(val label: String, val action: String) {
    COORD_MISS("坐标未命中", "重试该步；持续失败请定点重拾取（对照旧快照重新选点）"),
    ASSERT_FAIL("断言失败", "坐标命中但结果不符：目标 App 界面逻辑已变，需重拾取该步"),
    WAIT_TIMEOUT("等待超时", "修改该步的等待条件或超时时长"),
    CHANNEL_LOST("通道掉线", "无障碍/注入通道掉线，请重连后从失败步续跑"),
    ENV_MISMATCH("环境不匹配", "按预检给出的差异项修正环境（屏幕/方向/目标应用）"),
    ;

    companion object {
        /** 归因描述 + 建议动作（UI 展示用）。 */
        fun adviceOf(r: FailReason): String = "${r.label}：${r.action}"
    }
}

/**
 * 漂移预算（裁定阶段 3.4 的"漂移预算要有上界"）——闭环修正不能无限容忍。
 *
 * 单次修正超过 [maxSinglePx] 或累计漂移超过 [maxCumulativePx] → 判定"布局已变"，
 * 直接失败引导重拾取，而不是悄悄挪 20px 继续点（静默大幅修正比报错更危险）。
 */
class DriftTracker(
    private val maxSinglePx: Double = 8.0,
    private val maxCumulativePx: Double = 40.0,
) {
    /** 累计漂移量（各锚点绝对值之和，回放期间只增不减）。 */
    var cumulative: Double = 0.0
        private set

    /** 记录一次锚点修正；返回 null=在预算内，非 null=超限原因。 */
    fun record(dx: Double, dy: Double): String? {
        val d = kotlin.math.sqrt(dx * dx + dy * dy)
        cumulative += d
        return when {
            d > maxSinglePx -> "单次修正 ${"%.1f".format(d)}px 超过预算 ${maxSinglePx}px，判定布局已变"
            cumulative > maxCumulativePx -> "累计漂移 ${"%.1f".format(cumulative)}px 超过预算 ${maxCumulativePx}px，判定布局已变"
            else -> null
        }
    }

    fun reset() {
        cumulative = 0.0
    }
}

/**
 * 时间抖动采样器（裁定阶段 3.2 的"毫秒级扰动，对数正态或韦伯分布"）。
 *
 * 固定节奏回放用：间隔 ±10–30ms、DOWN-UP ±5–15ms 量级。
 * 对数正态（Box-Muller 变换）比均匀分布更接近人类操作间隔的右偏形态。
 * 可复现：同种子同序列，调试可一键关闭（sigma=0 时退化为常量）。
 */
class JitterSampler(seed: Long = 0x5EEDL) {
    private var hasSpare = false
    private var spare = 0.0
    private val rng = java.util.Random(seed)

    /** 以 baseMs 为中位数（对数正态中位数）、sigma 为对数标准差采样一次。 */
    fun intervalMs(baseMs: Long, sigma: Double = DEFAULT_SIGMA): Long {
        if (sigma <= 0.0) return baseMs
        val normal = nextGaussian()
        // ln(base) + sigma*N 的对数正态；中位数 = base，约 68% 落在 base*e^±sigma
        val sampled = kotlin.math.ln(baseMs.coerceAtLeast(1).toDouble()) + sigma * normal
        return kotlin.math.exp(sampled).toLong().coerceAtLeast(1L)
    }

    /** ±ratio 范围内的均匀抖动（用于 DOWN-UP 间的小扰动）。 */
    fun uniformDeltaMs(baseMs: Long, ratio: Double = DEFAULT_RATIO): Long {
        if (ratio <= 0.0) return baseMs
        val span = (baseMs * ratio).toLong().coerceAtLeast(1L)
        return baseMs + rng.nextLong(-span, span + 1)
    }

    private fun nextGaussian(): Double {
        if (hasSpare) {
            hasSpare = false
            return spare
        }
        val u = 1.0 - rng.nextDouble()
        val v = rng.nextDouble()
        val mag = kotlin.math.sqrt(-2.0 * kotlin.math.ln(u))
        spare = mag * kotlin.math.sin(2.0 * kotlin.math.PI * v)
        hasSpare = true
        return mag * kotlin.math.cos(2.0 * kotlin.math.PI * v)
    }

    companion object {
        /** 间隔对数正态 sigma：e^0.06 ≈ ±6%，落在 ±10–30ms 量级（裁定区间）。 */
        const val DEFAULT_SIGMA = 0.06
        /** DOWN-UP 均匀抖动比例 ±10%（裁定区间 5–15ms 对 100ms 基准即 ±5–15%）。 */
        const val DEFAULT_RATIO = 0.10
    }
}
