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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * v3.2.2 关键点结构匹配器（opt-in，默认 NCC 不走这里）。
 *
 * 管线：ORB 提点 → BFMatcher(NORM_HAMMING) knn(k=2) → Lowe 比值测试 →
 * findHomography(RANSAC) 求内点 → [StructScore] 归一化到 0..100（与 NCC 同尺）。
 * 仅影响判分来源；阈值仍走 applyThresholds 同一通道。
 *
 * 约束：
 *  - ORB 为 OpenCV 内算法，**无模型文件**（与 OCR 的"模型自备"口径无关）；
 *  - 单线程独占（ORB/Matcher 实例非线程安全），全程 withContext(dispatcher)；
 *  - fail-closed：so 未加载 / 关键点不足 / 任一异常 → 返回 0.0 并记日志（带堆栈），
 *    绝不静默当作命中；调用方据此判不通过。
 *  - 自我声明：本类只保证确定性管线与失败语义；真机识别率/耗时待真机验证，不冒充实测。
 */
object StructMatcher {

    /** ORB 关键点上限（与交底的 200 量级一致；传统 CV 无 padding/静态 shape 约束）。 */
    private const val MAX_FEATURES = 200
    /** Lowe 比值测试阈值。 */
    private const val RATIO = 0.75f
    /** RANSAC 重投影阈值（像素）。 */
    private const val RANSAC_REPROJ = 3.0
    /** 低于此匹配数无法估计单应，直接 fail-closed。 */
    private const val MIN_MATCHES_FOR_HOMOGRAPHY = 4

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "struct-matcher").apply { isDaemon = true }
    }
    private val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()

    @Volatile
    private var available = true

    /**
     * 计算结构匹配分（0..100）。template/query 均为 BGRA 或 RGBA 的 ARGB 像素数组。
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
        if (!available || templateW <= 0 || templateH <= 0 || queryW <= 0 || queryH <= 0) {
            return@withContext 0.0
        }
        var grayT: Mat? = null
        var grayQ: Mat? = null
        var descT: Mat? = null
        var descQ: Mat? = null
        try {
            grayT = toGray(templateArgb, templateW, templateH)
            grayQ = toGray(queryArgb, queryW, queryH)
            val orb: Feature2D = ORB.create(MAX_FEATURES)
            val kpT = MatOfKeyPoint()
            val kpQ = MatOfKeyPoint()
            orb.detectAndCompute(grayT, Mat(), kpT, descT)
            orb.detectAndCompute(grayQ, Mat(), kpQ, descQ)
            val templateKp = kpT.toArray().size
            val queryKp = kpQ.toArray().size
            if (descT == null || descQ == null || descT.empty() || descQ.empty() ||
                templateKp < MIN_MATCHES_FOR_HOMOGRAPHY || queryKp < MIN_MATCHES_FOR_HOMOGRAPHY
            ) {
                return@withContext 0.0
            }
            val matcher = BFMatcher.create(Core.NORM_HAMMING, true)
            val knn = mutableListOf<MatOfDMatch>()
            matcher.knnMatch(descT, descQ, knn, 2)
            // Lowe 比值测试：保留 d1 < RATIO * d2 的匹配对。knnMatch(query=模板, train=查询)，
            // 故 queryIdx 索引模板关键点（src），trainIdx 索引查询关键点（dst）。
            // 单次遍历同时收集 src/dst，保证索引一一对应。
            val tKps = kpT.toArray()
            val qKps = kpQ.toArray()
            val srcPts = mutableListOf<Point>()
            val dstPts = mutableListOf<Point>()
            for (pair in knn) {
                val arr = pair.toArray()
                if (arr.size < 2) continue
                val d1 = arr[0]; val d2 = arr[1]
                if (d1.distance < RATIO * d2.distance) {
                    val sp = tKps.getOrNull(d1.queryIdx)?.pt ?: continue
                    val dp = qKps.getOrNull(d1.trainIdx)?.pt ?: continue
                    srcPts += sp
                    dstPts += dp
                }
            }
            val matches = srcPts.size
            if (matches < MIN_MATCHES_FOR_HOMOGRAPHY) return@withContext 0.0

            val src = MatOfPoint2f(*srcPts.toTypedArray())
            val dst = MatOfPoint2f(*dstPts.toTypedArray())
            val mask = Mat()
            val h = Geometry.findHomography(src, dst, Geometry.RANSAC, RANSAC_REPROJ, mask)
            val inliers = if (h.empty() || mask.empty()) 0 else Core.countNonZero(mask)
            val result = StructScore.score(matches, inliers, templateKp, queryKp)
            return@withContext result
        } catch (t: Throwable) {
            // 按纪律：异常必须带类型与消息记日志，禁止吞错。
            RunLog.w("StructMatcher", "结构匹配失败：${t.javaClass.simpleName}: ${t.message}")
            available = false // 连续异常视为 so/环境不可用，后续 fail-closed
            return@withContext 0.0
        } finally {
            grayT?.release(); grayQ?.release(); descT?.release(); descQ?.release()
        }
    }

    /** ARGB IntArray → 单通道灰度 Mat（不做缩放；ROI crop 由调用方完成）。 */
    private fun toGray(argb: IntArray, w: Int, h: Int): Mat {
        val rgba = Mat(h, w, CvType.CV_8UC4)
        val buf = ByteArray(w * h * 4)
        for (i in argb.indices) {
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
