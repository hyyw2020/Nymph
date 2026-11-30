package dev.nymph.auto.ui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.nymph.auto.core.design.NymphDesignTokens as T

/**
 * 深色优先的视觉体系。
 *
 * 自动化工具的使用场景多在「全屏应用之上」，深色底不会在切换时刺眼；
 * 主色用青绿（teal）表示"可执行/正常"，错误用暖红，警告用琥珀，
 * 三色在深底上对比度均 > 4.5:1（WCAG AA）。
 *
 * 不启用动态取色：品牌色若随壁纸变化，"录制中"的红色状态提示可能
 * 变成与背景相近的色相，状态语义就不稳了。
 *
 * **v2.9.0：色板不再本地硬编码**。全部取自 core 纯 JVM 唯一真源
 * [dev.nymph.auto.core.design.NymphDesignTokens]，与悬浮层
 * `FloatingEditorTheme` 同源；改一处两边同时生效，并由 core 单测锁死
 * 对比度与语义色可区分性。这里只保留「M3 ColorScheme 槽位 → 语义 token」
 * 的映射（两套 UI 的排版尺度本就不同，字号/圆角不强行统一）。
 * [c] 把 0xAARRGGBB 的 token 投影为 packed Int，与旧 `Color(0xFF...)` 视觉等价。
 */
private fun c(token: Long): Color = Color(T.asArgb(token))

private val Ink = c(T.INK)
private val Surface0 = c(T.SURFACE_0)
private val Surface1 = c(T.SURFACE_1)
private val Surface2 = c(T.SURFACE_2)
private val Outline = c(T.OUTLINE)
private val Teal = c(T.ACCENT_BRIGHT)
private val TealDeep = c(T.ACCENT_DEEP)
private val Amber = c(T.WARNING)
private val Red = c(T.DANGER_SOFT)

private val NymphColors = darkColorScheme(
    primary = Teal,
    onPrimary = c(T.ON_PRIMARY),
    primaryContainer = TealDeep,
    onPrimaryContainer = c(T.ON_PRIMARY_CONTAINER),
    secondary = c(T.SECONDARY),
    onSecondary = c(T.ON_SECONDARY),
    secondaryContainer = c(T.SECONDARY_CONTAINER),
    onSecondaryContainer = c(T.ON_SECONDARY_CONTAINER),
    tertiary = Amber,
    onTertiary = c(T.ON_TERTIARY),
    tertiaryContainer = c(T.TERTIARY_CONTAINER),
    onTertiaryContainer = c(T.ON_TERTIARY_CONTAINER),
    background = Ink,
    onBackground = c(T.TEXT_PRIMARY),
    surface = Surface0,
    onSurface = c(T.TEXT_PRIMARY),
    surfaceVariant = Surface1,
    onSurfaceVariant = c(T.TEXT_ON_SURFACE_DIM),
    surfaceContainer = Surface0,
    surfaceContainerHigh = Surface1,
    surfaceContainerHighest = Surface2,
    surfaceContainerLow = c(T.SURFACE_CONTAINER_LOW),
    surfaceContainerLowest = c(T.SURFACE_CONTAINER_LOWEST),
    error = Red,
    onError = c(T.ON_ERROR),
    errorContainer = c(T.ERROR_CONTAINER),
    onErrorContainer = c(T.ON_ERROR_CONTAINER),
    outline = Outline,
    outlineVariant = c(T.OUTLINE_VARIANT),
    inverseSurface = c(T.INVERSE_SURFACE),
    inverseOnSurface = c(T.INVERSE_ON_SURFACE),
)

// 排版阶梯来自 DesignSystem 的「Quiet Precision」art direction：
// 每级字号都有清晰的 scale / weight 差，强调靠字重而非颜色，标题负字距收紧。
// 具体数值集中定义在 Ds，避免各 composable 各写 sp。
private val NymphTypography = Typography(
    displaySmall = Ds.Display.copy(fontFamily = FontFamily.SansSerif),
    headlineSmall = Ds.Title.copy(fontFamily = FontFamily.SansSerif),
    titleLarge = Ds.Title.copy(fontFamily = FontFamily.SansSerif),
    titleMedium = Ds.ItemTitle,
    titleSmall = Ds.ItemTitle.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    bodyLarge = Ds.Body.copy(fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = Ds.Body,
    bodySmall = Ds.BodySecondary,
    labelLarge = Ds.Label.copy(fontWeight = FontWeight.SemiBold),
    labelMedium = Ds.Label,
    labelSmall = Ds.Label.copy(fontSize = 11.sp, lineHeight = 15.sp),
)

private val NymphShapes = Shapes(
    extraSmall = Ds.RadiusSm,
    small = Ds.RadiusSm,
    medium = Ds.RadiusMd,
    large = Ds.RadiusLg,
    extraLarge = Ds.RadiusLg,
)

/**
 * 场景工作台状态色系统（#2）：颜色只作冗余编码，任何状态必须同时有
 * 文字、数值或线型承载，禁止消费方硬编码色值字面量。
 * 全部取自 core 唯一真源 [NymphDesignTokens]，对比度由
 * `WorkbenchStatusColorsTest` 以 WCAG 相对亮度公式锁死（≥4.5:1）。
 */
data class SceneStatusColors(
    /** 特征命中 / 校验通过 / 生效态。 */
    val success: Color,
    /** 特征未命中 / 校验失败 / 错误提示。 */
    val error: Color,
    /** 阈值临界 / stale 分数 / 需注意。 */
    val warning: Color,
    /** 未参与判定的候选框（细虚线）。 */
    val candidate: Color,
    /** 画布内文字（特征标签、分数）。 */
    val onCanvas: Color,
)

/** 唯一真源映射（本文件是模块内唯一允许出现色值字面量映射的位置）。 */
private val WorkbenchStatusColors = SceneStatusColors(
    success = c(T.ACCENT),          // 0xFF10B981 翡翠绿（语义：生效/命中）
    error = c(T.DANGER),            // 0xFFF87171 暖红（语义：未命中/失败）
    warning = c(T.WARNING),         // 0xFFFBBF24 琥珀（语义：临界/过期）
    candidate = c(T.TEXT_ON_SURFACE_DIM), // 0xFF9FB0C0 灰蓝（语义：候选/未判定）
    onCanvas = c(T.TEXT_PRIMARY),   // 0xFFE6EDF3 近白（画布文字）
)

val LocalSceneStatusColors = staticCompositionLocalOf { WorkbenchStatusColors }

/** 工作台取语义状态色的唯一入口。 */
@Composable
fun sceneStatusColors(): SceneStatusColors = LocalSceneStatusColors.current

@Composable
fun NymphTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSceneStatusColors provides WorkbenchStatusColors) {
        MaterialTheme(
            colorScheme = NymphColors,
            typography = NymphTypography,
            shapes = NymphShapes,
            content = content,
        )
    }
}

/** 等宽字体：日志与诊断信息用，避免数字跳动。 */
internal val MonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 10.5.sp,
    lineHeight = 15.sp,
)
