// SPDX-License-Identifier: MIT
package dev.nymph.auto.vision

import dev.nymph.auto.core.design.SceneCanvas
import dev.nymph.auto.core.model.MatchEngine
import dev.nymph.auto.core.vision.StructScore
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * v3.2.2 结构匹配引擎门禁 + 归一化契约（v3.2.3 重写为「行为 + 接线」双层）。
 *
 * 旧版只 grep `StructMatcher.kt` 自身的 `ORB.create` 字样——文件写错也照样通过，
 * 且对「没有任何生产调用点」完全失明。v3.2.3 起分三层：
 *  ① 结构契约：默认 NCC、枚举取值、无模型文件；
 *  ② 实现契约：descriptor Mat 必须预分配、crossCheck=false、全量 release、可度门控；
 *  ③ 接线契约：ScriptRunner 真把 matchEngine 写进 TemplateSpec，
 *     ScreenSource 真有 STRUCT 分支并调用 StructMatcher.score。
 *
 * 自我声明：静态文本 + 纯函数，不证明真机识别率/耗时（属环境边界）。
 */
class V322StructGateTest {

    private fun appSrc(): File {
        val module = File(System.getProperty("user.dir"))
        val src = File(module, "src/main/java/dev/nymph/auto")
        assertTrue("工作目录异常：$module", src.isDirectory)
        return src
    }

    private fun codeOnly(text: String): String = text
        .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("""(?m)^\s*//.*$"""), "")

    private fun source(rel: String): String = codeOnly(File(appSrc(), rel).readText())

    @Test
    fun `匹配引擎默认NCC且结构引擎opt-in`() {
        assertEquals(MatchEngine.NCC, SceneCanvas.CanvasFeature(id = "f").matchEngine)
        assertEquals(2, MatchEngine.entries.size)
    }

    @Test
    fun `结构匹配无模型文件依赖仅用OpenCV`() {
        val text = source("vision/StructMatcher.kt")
        assertTrue("必须用 ORB.create", text.contains("ORB.create"))
        assertTrue("必须用 findHomography RANSAC", text.contains("Geometry.findHomography"))
        assertFalse(
            "不得引入 filesDir/struct 模型自备",
            text.contains("filesDir") || text.contains(".param") || text.contains(".bin"),
        )
    }

    /**
     * v3.2.3 核心回归：descriptor 输出 Mat 必须由调用方先分配。
     * 旧实现 `var descT: Mat? = null` 直接传进 detectAndCompute → 解引用 nativeObj 必 NPE。
     */
    @Test
    fun `descriptor输出Mat必须预分配且不得为可空null`() {
        val text = source("vision/StructMatcher.kt")
        assertTrue("descT 必须先分配", text.contains("val descT = Mat()"))
        assertTrue("descQ 必须先分配", text.contains("val descQ = Mat()"))
        assertFalse(
            "禁止把 null 作为 descriptor 输出",
            text.contains("var descT: Mat? = null") || text.contains("var descQ: Mat? = null"),
        )
    }

    @Test
    fun `比值测试必须关闭crossCheck`() {
        val text = source("vision/StructMatcher.kt")
        assertTrue(
            "knn(k=2)+Lowe 比值要求 crossCheck=false",
            text.contains("BFMatcher.create(Core.NORM_HAMMING, false)"),
        )
        assertFalse("crossCheck=true 会把 knn(k=2) 退化成 k=1", text.contains("NORM_HAMMING, true"))
    }

    @Test
    fun `结构匹配释放全部原生资源`() {
        val text = source("vision/StructMatcher.kt")
        assertTrue("Mat 必须统一 release", text.contains("m.release()"))
        assertTrue("Matcher 必须 clear", text.contains("matcher?.clear()"))
        assertTrue("ORB 实例必须 clear", text.contains("orbRef?.clear()"))
    }

    @Test
    fun `结构匹配fail-closed异常返回零并有日志`() {
        val text = source("vision/StructMatcher.kt")
        assertTrue("异常分支必须记日志", text.contains("RunLog.w(\"StructMatcher\""))
        assertTrue("异常必须返回 0.0", text.contains("return@withContext 0.0"))
        assertEquals(0.0, StructScore.score(0, 0, 100, 100), 1e-9)
        assertEquals(0.0, StructScore.score(20, 5, 0, 100), 1e-9)
    }

    /** 4 点即可精确拟合单应：必须被门控拒绝，不能给出接近满分的假命中。 */
    @Test
    fun `退化四点拟合被可信门控拒绝`() {
        assertFalse("4 匹配 4 内点必须拒绝", StructScore.gate(4, 4))
        assertFalse("内点不足 8 必须拒绝", StructScore.gate(30, 7))
        assertFalse("匹配数不足 12 必须拒绝", StructScore.gate(11, 11))
        assertFalse("内点率低于 15% 必须拒绝", StructScore.gate(40, 5))
        assertTrue("12 匹配 8 内点应通过", StructScore.gate(12, 8))
        assertTrue("40 匹配 20 内点应通过", StructScore.gate(40, 20))
    }

    /**
     * 接线契约：引擎必须真的到达运行时。旧版这三个符号全在，却没有任何生产调用点
     * （StructMatcher/matchEngine 是死代码），本条直接锁死调用方。
     */
    @Test
    fun `结构引擎已接入运行时而非死代码`() {
        val runner = source("runner/ScriptRunner.kt")
        assertTrue("ScriptRunner 必须把 matchEngine 写进 TemplateSpec", runner.contains("matchEngine ="))
        val screen = source("engine/ScreenSource.kt")
        assertTrue("ScreenSource 必须有 STRUCT 分支", screen.contains("MatchEngine.STRUCT"))
        assertTrue("STRUCT 分支必须调用 StructMatcher.score", screen.contains("StructMatcher.score"))
    }

    @Test
    fun `实时校验复用单飞截图通道不新增takeScreenshot调用点`() {
        // v3.3.1：工作台迁入 sceneworkbench 模块，取屏统一走 SceneCaptureManager。
        val mgr = source("ui/sceneworkbench/SceneCaptureManager.kt")
        val vm = source("ui/sceneworkbench/SceneWorkbenchViewModel.kt")
        assertTrue("实时校验必须走 screenshotBitmap 单飞通道",
            mgr.contains("screenshotBitmap()") && vm.contains("screenshotBitmap()"))
        assertFalse("编辑器不得直接调 takeScreenshot", mgr.contains("takeScreenshot(") || vm.contains("takeScreenshot("))
    }
}
