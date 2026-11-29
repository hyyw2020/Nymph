// SPDX-License-Identifier: MIT
package dev.nymph.auto.vision

import dev.nymph.auto.core.design.SceneCanvas
import dev.nymph.auto.core.vision.StructScore
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * v3.2.2 结构匹配引擎静态门禁 + 归一化契约（自我声明：静态文本 + 纯函数，不证明真机识别率）。
 *
 * 锁定三条纪律：
 *  ① 默认路由 NCC，结构引擎 opt-in（老脚本零回归）；
 *  ② ORB 无模型文件（不引入 filesDir/struct 自备，模型自备口径仅对 OCR 成立）；
 *  ③ 结构匹配 fail-closed（异常/无关键点返回 0，带日志，不静默命中）。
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

    @Test
    fun `匹配引擎默认NCC且结构引擎opt-in`() {
        assertEquals(SceneCanvas.MatchEngine.NCC, SceneCanvas.CanvasFeature(id = "f").matchEngine)
        assertEquals(2, SceneCanvas.MatchEngine.entries.size)
    }

    @Test
    fun `结构匹配无模型文件依赖仅用OpenCV`() {
        val text = codeOnly(File(appSrc(), "vision/StructMatcher.kt").readText())
        // ORB 来自 OpenCV，不加载任何模型文件
        assertTrue("必须用 ORB.create", text.contains("ORB.create"))
        assertTrue("必须用 findHomography RANSAC", text.contains("Geometry.findHomography"))
        assertFalse("不得引入 filesDir/struct 模型自备", text.contains("filesDir") || text.contains(".param") || text.contains(".bin"))
    }

    @Test
    fun `结构匹配fail-closed异常返回零并有日志`() {
        val text = codeOnly(File(appSrc(), "vision/StructMatcher.kt").readText())
        assertTrue("异常分支必须记日志", text.contains("RunLog.w(\"StructMatcher\""))
        assertTrue("异常必须返回 0.0", text.contains("return@withContext 0.0"))
        // 无观测/关键点不足返回 0
        assertEquals(0.0, StructScore.score(0, 0, 100, 100), 1e-9)
        assertEquals(0.0, StructScore.score(20, 5, 0, 100), 1e-9)
    }

    @Test
    fun `实时校验复用单飞截图通道不新增takeScreenshot调用点`() {
        val text = codeOnly(File(appSrc(), "ui/compose/SceneCanvasEditorDialog.kt").readText())
        assertTrue("实时校验必须走 screenshotBitmap 单飞通道", text.contains("svc.screenshotBitmap()"))
        assertFalse("编辑器不得直接调 takeScreenshot", text.contains("takeScreenshot("))
    }
}
