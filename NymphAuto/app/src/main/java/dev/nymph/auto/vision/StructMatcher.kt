// SPDX-License-Identifier: MIT
package dev.nymph.auto.vision

import dev.nymph.auto.core.log.RunLog
import dev.nymph.auto.core.vision.StructScore
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.features.BFMatcher
import org.opencv.features.Feature2D
import org.opencv.features.ORB
import org.opencv.geometry.Geometry
import org.opencv.imgproc.Imgproc
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * v3.2.2 关键点结构匹配器（opt-in，默认 NCC 不走这里）。
 *
 * 管线：ORB 提点 → BFMatcher(NORM_HAMMING, crossCheck=false) knn(k=2) → Lowe 比值测试 →
 * findHomography(RANSAC) 求内点 → 可信门控 → [StructScore] 归一化到 0..100（与 NCC 同尺）。
 * 仅影响判分来源；阈值仍走 applyThresholds 同一通道。
 *
 * 约束：
 *  - ORB 为 OpenCV 内算法，**无模型文件**（与 OCR 的"模型自备"口径无关）；
 *  - 单线程独占（ORB/Matcher 实例非线程安全），全程 withContext(dispatcher)；
 *  - fail-closed：so 未加载 / 关键点不足 / 门控不通过 / 任一异常 → 返回 0.0 并记日志，
 *    绝不静默当作命中；调用方据此判不通过；
 *  - **不提供落点**：本类只回答"特征是否仍在场"，决定点击位置的锚点必须走 NCC；
 *  - 自我声明：只保证确定性管线与失败语义；真机识别率/耗时待真机验证，不冒充实测。
 *
 * v3.2.3 修复（静态审计确认的硬缺陷）：
 *  1. `descT/descQ` 曾声明为 null 且从未赋值，直接传入 `detectAndCompute` 解引用
 *     `descriptors.nativeObj` → 每次调用必 NPE，随后被 catch 永久熔断；
 *  2. `BFMatcher.create(NORM_HAMMING, crossCheck=true)` 配 `knnMatch(k=2)` 违反 OpenCV
 *     语义（crossCheck 只与 k=1 搭配），Lowe 比值测试形同虚设 → 改 crossCheck=false；
 *  3. 全部 Mat / Matcher / 关键点容器在 finally 释放（统一登记表，绝不重复 release）；
 *  4. 只有类加载类错误才熔断（一次 NPE 不该让整场运行永久失去该引擎）。
 */
object StructMatcher {

    /** ORB 关键点上限（传统 CV 无固定 shape 约束；400 足够小图标，也不至于拖慢 ROI）。 */
    private const val MAX_FEATURES = 400
    /** Lowe 比值测试阈值。 */
    private const val RATIO = 0.75f
    /** RANSAC 重投影阈值（像素）。 */
    private const val RANSAC_REPROJ = 3.0
    /** 单应尺度合理区间（模板→查询的缩放）。 */
    private const val MIN_SCALE = 0.2
    private const val MAX_SCALE = 5.0
    /** 透视项上限：小图标近似仿射，过大 = 拟合到噪声。 */
    private const val MAX_PERSPECTIVE = 0.01

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "struct-matcher").apply { isDaemon = true }
    }
    private val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()

    /** 仅"类/库不可用"时置位；普通算法异常不熔断（见类注释第 4 条）。 */
    @Volatile
    private var unavailable = false

    /**
     * 计算结构匹配分（0..100）。template/query 均为 ARGB 像素数组。
     * 任一异常返回 0.0（fail-closed），日志带异常类型与消息。
     */
    suspend fun score(
        templateArgb: IntArray,
        templateW: Int,
        templateH: Int,
        queryArgb: IntArray,
        queryW: Int,
        queryH: Int,
    ): Double = withContext(dispatcher) {
        if (unavailable || templateW <= 0 || templateH <= 0 || queryW <= 0 || queryH <= 0) {
            return@withContext 0.0
        }
        if (templateArgb.size < templateW * templateH || queryArgb.size < queryW * queryH) {
            RunLog.w("StructMatcher", "像素数组长度与尺寸不符，按未命中处理")
            return@withContext 0.0
        }
        // 统一资源登记表：每个 Mat 只登记一次，finally 逐个释放，避免逐变量 nullable 判断。
        val trash = ArrayList<Mat>()
        var pairs: MutableList<MatOfDMatch>? = null
        var matcher: BFMatcher? = null
        var orbRef: Feature2D? = null
        try {
            val grayT = toGray(templateArgb, templateW, templateH).also { trash += it }
            val grayQ = toGray(queryArgb, queryW, queryH).also { trash += it }
            val emptyMask = Mat().also { trash += it }
            val orb: Feature2D = ORB.create(MAX_FEATURES).also { orbRef = it }
            val kpT = MatOfKeyPoint().also { trash += it }
            val kpQ = MatOfKeyPoint().also { trash += it }
            // 输出 Mat 必须由调用方先分配：detectAndCompute 内部解引用 descriptors.nativeObj。
            val descT = Mat().also { trash += it }
            val descQ = Mat().also { trash += it }
            orb.detectAndCompute(grayT, emptyMask, kpT, descT)
            orb.detectAndCompute(grayQ, emptyMask, kpQ, descQ)
            val tKps = kpT.toArray()
            val qKps = kpQ.toArray()
            if (descT.empty() || descQ.empty() ||
                tKps.size < StructScore.MIN_MATCHES || qKps.size < StructScore.MIN_MATCHES
            ) {
                return@withContext 0.0
            }
            // crossCheck=false：k=2 的比值测试要求每个 query 保留两个最近邻。
            val m = BFMatcher.create(Core.NORM_HAMMING, false).also { matcher = it }
            val knn = ArrayList<MatOfDMatch>().also { pairs = it }
            m.knnMatch(descT, descQ, knn, 2)
            // Lowe 比值测试：query=模板，train=查询，queryIdx 索引模板（src），trainIdx 索引查询（dst）。
            val srcPts = mutableListOf<Point>()
            val dstPts = mutableListOf<Point>()
            for (pair in knn) {
                val arr = pair.toArray()
                if (arr.size < 2) continue
                val d1 = arr[0]
                val d2 = arr[1]
                if (d1.distance < RATIO * d2.distance) {
                    val sp = tKps.getOrNull(d1.queryIdx)?.pt ?: continue
                    val dp = qKps.getOrNull(d1.trainIdx)?.pt ?: continue
                    srcPts += sp
                    dstPts += dp
                }
            }
            val matches = srcPts.size
            if (matches < StructScore.MIN_MATCHES) return@withContext 0.0

            val src = MatOfPoint2f(*srcPts.toTypedArray()).also { trash += it }
            val dst = MatOfPoint2f(*dstPts.toTypedArray()).also { trash += it }
            val mask = Mat().also { trash += it }
            val homography = Geometry.findHomography(
                src, dst, Geometry.RANSAC, RANSAC_REPROJ, mask,
            ).also { trash += it }
            val inliers = if (homography.empty() || mask.empty()) 0 else Core.countNonZero(mask)
            // 可信门控：4 点即可精确拟合单应，必须要求足够内点与内点率（见 StructScore）。
            if (!StructScore.gate(matches, inliers)) {
                RunLog.w("StructMatcher", "结构观测未达可信门槛：matches=$matches inliers=$inliers")
                return@withContext 0.0
            }
            if (!homographySane(homography)) {
                RunLog.w("StructMatcher", "单应退化（尺度/透视项超界），按未命中处理")
                return@withContext 0.0
            }
            return@withContext StructScore.score(matches, inliers, tKps.size, qKps.size)
        } catch (t: Throwable) {
            // 按纪律：异常必须带类型与消息记日志，禁止吞错。
            RunLog.w("StructMatcher", "结构匹配失败：${t.javaClass.simpleName}: ${t.message}")
            // 只有「库根本不在」才熔断；一次算法异常不该让整场运行永久失去该引擎。
            if (t is UnsatisfiedLinkError || t is NoClassDefFoundError || t is ExceptionInInitializerError) {
                unavailable = true
            }
            return@withContext 0.0
        } finally {
            // 顺序无关：先释放匹配对容器，再释放 matcher，最后释放像素/矩阵。
            pairs?.forEach { p -> runCatching { p.release() } }
            runCatching { matcher?.clear() }
            runCatching { orbRef?.clear() }
            for (m in trash) runCatching { m.release() }
        }
    }

    /**
     * 单应合理性：4 点拟合出的矩阵可以"数学上成立、几何上荒谬"（镜像/极窄缩放/强透视）。
     * 这里只做廉价的存在性检查，不追求覆盖所有退化情形；任何一项不过即 fail-closed。
     */
    private fun homographySane(h: Mat): Boolean {
        if (h.empty() || h.rows() != 3 || h.cols() != 3) return false
        val m = runCatching { h.get(0, 0) }.getOrNull() ?: return false
        if (m.size < 9 || m.any { !it.isFinite() }) return false
        val det = m[0] * (m[4] * m[8] - m[5] * m[7]) -
            m[1] * (m[3] * m[8] - m[5] * m[6]) +
            m[2] * (m[3] * m[7] - m[4] * m[6])
        if (!det.isFinite() || abs(det) < 1e-6) return false
        val sx = hypot(m[0], m[3])
        val sy = hypot(m[1], m[4])
        if (sx !in MIN_SCALE..MAX_SCALE || sy !in MIN_SCALE..MAX_SCALE) return false
        if (abs(m[6]) > MAX_PERSPECTIVE || abs(m[7]) > MAX_PERSPECTIVE) return false
        return true
    }

    /** ARGB IntArray → 单通道灰度 Mat（不做缩放；ROI crop 由调用方完成）。 */
    private fun toGray(argb: IntArray, w: Int, h: Int): Mat {
        val rgba = Mat(h, w, CvType.CV_8UC4)
        val buf = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            val c = argb[i]
            val o = i * 4
            buf[o] = ((c shr 16) and 0xFF).toByte()
            buf[o + 1] = ((c shr 8) and 0xFF).toByte()
            buf[o + 2] = (c and 0xFF).toByte()
            buf[o + 3] = ((c shr 24) and 0xFF).toByte()
        }
        rgba.put(0, 0, buf)
        val gray = Mat()
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        rgba.release()
        return gray
    }
}
