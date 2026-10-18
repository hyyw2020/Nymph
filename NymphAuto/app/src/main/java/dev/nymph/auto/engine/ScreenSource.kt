package dev.nymph.auto.engine

import android.graphics.Bitmap
import android.os.Build
import dev.nymph.auto.core.vision.ImageFinder
import java.io.File
import java.io.FileOutputStream

/**
 * 屏幕图像源抽象 —— 「不与录屏抢权限」的核心。
 *
 * 实现顺序（优先级从高到低）：
 *  1. AccessibilityScreenshotSource：无障碍 takeScreenshot（API 30+）
 *     —— 不创建 MediaProjection 会话，与任何录屏 App 完全共存
 *  2. NodeOnlySource（由 NodeFinder 承担）：完全不依赖截图的识别通道
 *  3. RootScreenSource / AdbScreenSource（可选组件，用户手动启用）
 *
 * 全工程**没有任何 MediaProjection / ACTION_MEDIA_PROJECTION 引用**。
 */
interface ScreenSource {
    /** 当前是否可用。 */
    val available: Boolean

    /** 不可用原因（用于脚本降级提示）。 */
    val unavailableReason: String

    /** 抓取一帧屏幕；失败返回 null。实现方负责回收中间产物。 */
    suspend fun grab(): Bitmap?

    /** 最近一次成功抓取的时间戳（elapsedRealtime），用于 500ms 缓存复用。 */
    fun lastGrabAt(): Long
}

/**
 * 无障碍截图实现。仅 API 30+ 可用。
 * 注意：截图回调里 wrapHardwareBuffer → copy 成软件位图后立即回收硬件缓冲。
 *
 * 失败熔断：takeScreenshot 连续失败 MAX_FAILS 次后进入 COOLDOWN_MS 冷却期，
 * 冷却期内直接快速失败——否则每个图片条件都要等满 2×3s 超时，
 * 27 个条件的脚本会卡死数分钟（实测安卓 12 体感"假死"的次要原因）。
 */
class AccessibilityScreenshotSource(
    private val service: AutoClickService,
) : ScreenSource {

    override val available: Boolean
        get() = Build.VERSION.SDK_INT >= 30 && AutoClickService.instance != null

    override val unavailableReason: String
        get() = if (Build.VERSION.SDK_INT < 30) {
            "当前系统版本低于 Android 11，无障碍截图不可用（可用节点/文字类动作替代）"
        } else {
            "无障碍服务未连接"
        }

    private var lastAt = 0L
    private var failStreak = 0
    private var circuitOpenUntil = 0L
    private var circuitLogged = false

    override fun lastGrabAt(): Long = lastAt

    override suspend fun grab(): Bitmap? {
        if (failStreak >= MAX_FAILS) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now < circuitOpenUntil) {
                if (!circuitLogged) {
                    circuitLogged = true
                    dev.nymph.auto.core.log.RunLog.w(
                        "Screen",
                        "无障碍截图连续失败 $failStreak 次，进入 ${COOLDOWN_MS / 1000}s 冷却" +
                            "（可能原因：系统正在录屏/其他应用占用截图、或当前窗口不允许截图）",
                    )
                }
                return null
            }
            // 冷却结束，半开试探
            failStreak = MAX_FAILS - 1
        }
        val bmp = service.screenshotBitmap()
        if (bmp == null) {
            failStreak++
            if (failStreak >= MAX_FAILS) {
                circuitOpenUntil = android.os.SystemClock.elapsedRealtime() + COOLDOWN_MS
            }
        } else {
            failStreak = 0
            circuitLogged = false
            lastAt = android.os.SystemClock.elapsedRealtime()
        }
        return bmp
    }

    companion object {
        private const val MAX_FAILS = 3
        private const val COOLDOWN_MS = 3000L
    }
}

/**
 * 视觉 facade：把截图源 + NCC 匹配 + 降级策略组合成脚本层统一入口。
 */
class VisionPipeline(
    private val screenSource: ScreenSource,
    private val nodeFinder: NodeFinder,
) {
    /** 找图：命中返回中心坐标（原图像素）。 */
    suspend fun findImage(
        templateB64: String,
        region: dev.nymph.auto.core.model.Region,
        minSimilar: Int,
        refDpi: Double,
        curDensity: Double,
    ): ImageFinder.Hit? {
        val bmp = screenSource.grab() ?: return null
        return try {
            val screen = bmp.toCoreImage()
            val template = ImageOps.decodeBase64(templateB64) ?: return null
            ImageFinder.find(
                screen, template,
                region.leftPct, region.topPct, region.rightPct, region.bottomPct,
                minSimilar, refDpi, curDensity,
            )
        } finally {
            runCatching { bmp.recycle() } // 每帧约 12MB，用完立即回收
        }
    }

    /**
     * 失败现场存证：把当前屏幕帧 dump 到 [dir]（PNG）。
     * 目录内只保留最近 [KEEP] 张，防止写满存储。返回文件绝对路径或 null。
     */
    suspend fun dumpFrame(dir: File, tag: String): String? {
        val bmp = runCatching { screenSource.grab() }.getOrNull() ?: return null
        try {
            runCatching { dir.mkdirs() }
            val olds = dir.listFiles()?.sortedBy { it.lastModified() }.orEmpty()
            if (olds.size >= KEEP) olds.take(olds.size - KEEP + 1).forEach { runCatching { it.delete() } }
            val safe = tag.replace(Regex("[^\\w一-龥（）()\\[\\]_-]"), "_").take(48)
            val f = File(dir, "miss_${safe}_${System.currentTimeMillis()}.png")
            FileOutputStream(f).use { out ->
                if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
            }
            return f.absolutePath
        } catch (e: Exception) {
            return null
        } finally {
            runCatching { bmp.recycle() }
        }
    }

    /** 存在性判断（条件用）。 */
    suspend fun imageExists(
        templateB64: String,
        region: dev.nymph.auto.core.model.Region,
        minSimilar: Int,
    ): Boolean = findImage(templateB64, region, minSimilar, 0.0, 1.0) != null

    /**
     * 匹配诊断：返回当前屏幕对该模板的全局最佳 NCC 分数（0~1，不套阈值）。
     * 抓屏失败返回 -1。用于未命中时的归因日志：
     *  <0.45 多半界面没有该元素/方向错配；0.45~阈值 是尺度或清晰度问题。
     */
    suspend fun diagnoseImage(templateB64: String, region: dev.nymph.auto.core.model.Region): Double {
        val bmp = screenSource.grab() ?: return -1.0
        return try {
            val screen = bmp.toCoreImage()
            val template = ImageOps.decodeBase64(templateB64) ?: return -1.0
            ImageFinder.bestScore(
                screen, template,
                region.leftPct, region.topPct, region.rightPct, region.bottomPct,
                0.0, 1.0,
            )
        } finally {
            runCatching { bmp.recycle() }
        }
    }

    /** 节点通道：不依赖截图，全版本可用。 */
    fun findNode(
        id: String, className: String, text: String,
        depthMin: Int, depthMax: Int,
    ): NodeHit? = nodeFinder.find(id, className, text, depthMin, depthMax)

    /** 文字查找：优先节点文本（全版本），OCR 结果由 app 层在 NodeFinder 之外补充。 */
    fun findTextNode(text: String, regex: Boolean): NodeHit? = nodeFinder.findByText(text, regex)

    /** 找色：区域内第一个相似度达标点（相对坐标的绝对值，原图像素）。 */
    suspend fun findColor(
        color: Long,
        similarity: Int,
        region: dev.nymph.auto.core.model.Region,
    ): Pair<Int, Int>? {
        val bmp = screenSource.grab() ?: return null
        return try {
            val screen = bmp.toCoreImage()
            val target = color.toInt()
        val tr = (target shr 16) and 0xFF
        val tg = (target shr 8) and 0xFF
        val tb = target and 0xFF
        val tol = (100 - similarity.coerceIn(1, 100)) * 3 // 每通道容差
        val x0 = (region.leftPct / 100.0 * screen.width).toInt().coerceIn(0, screen.width - 1)
        val y0 = (region.topPct / 100.0 * screen.height).toInt().coerceIn(0, screen.height - 1)
        val x1 = (region.rightPct / 100.0 * screen.width).toInt().coerceIn(x0 + 1, screen.width)
        val y1 = (region.bottomPct / 100.0 * screen.height).toInt().coerceIn(y0 + 1, screen.height)
            for (y in y0 until y1) {
                for (x in x0 until x1) {
                    val c = screen.argb[y * screen.width + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    if (Math.abs(r - tr) <= tol && Math.abs(g - tg) <= tol && Math.abs(b - tb) <= tol) {
                        return x to y
                    }
                }
            }
            null
        } finally {
            runCatching { bmp.recycle() }
        }
    }

    companion object {
        /** 失败现场截图保留张数（按时间滚动）。 */
        private const val KEEP = 5
    }
}

/** Bitmap ↔ core.vision.ImageFinder.Image 互转（零拷贝灰度化在 core 内完成）。 */
fun Bitmap.toCoreImage(): ImageFinder.Image {
    val w = width
    val h = height
    val px = IntArray(w * h)
    getPixels(px, 0, w, 0, 0, w, h)
    return ImageFinder.Image(w, h, px)
}

fun ScreenSource.recycle(img: ImageFinder.Image) { /* Bitmap 由实现方管理；core Image 仅数组 */ }

object ImageOps {
    fun decodeBase64(b64: String): ImageFinder.Image? {
        if (b64.isEmpty()) return null
        return try {
            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            if (bytes.isEmpty()) return null
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val core = bmp.toCoreImage()
            bmp.recycle()
            core
        } catch (e: Exception) {
            null
        }
    }
}

/** 节点命中结果。 */
data class NodeHit(
    val centerX: Int,
    val centerY: Int,
    val text: String,
    val viewId: String,
    val className: String,
    val depth: Int,
)
