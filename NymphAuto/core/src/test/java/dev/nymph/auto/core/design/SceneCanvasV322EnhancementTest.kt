// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.design

import dev.nymph.auto.core.model.Combine
import dev.nymph.auto.core.model.MatchEngine
import dev.nymph.auto.core.model.Region
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

/**
 * v3.2.2 四项画布增强单测，纯 JVM（自我声明：只锁数据契约与纯函数，不证明运行时手势/AI 行为）：
 *  ① ①②③④ 圆圈序号映射（1–20 带圈字符，>20 括号数字）；
 *  ② 每点点击范围 touchRadiusPx → 编译产物 jitterPx（运行期 ±半径采样通道）；
 *  ③ 多点执行关系 startAfter 默认值零回归；
 *  ④ 匹配引擎 matchEngine 默认 NCC（结构引擎 opt-in，老脚本逐字一致）。
 */
class SceneCanvasV322EnhancementTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun feat(id: String, engine: MatchEngine = MatchEngine.NCC) =
        SceneCanvas.CanvasFeature(
            id = id, label = id, region = Region(5.0, 5.0, 25.0, 25.0),
            similarity = 88, templateKey = "feat:$id", matchEngine = engine,
        )
    private fun assets() = mapOf("feat:f1" to "B1")

    // ---- ① 圆圈序号映射 ----
    @Test
    fun `圆圈序号1到20为带圈数字且21退化为括号数字`() {
        assertEquals("①", SceneCanvas.circledOrdinal(1))
        assertEquals("②", SceneCanvas.circledOrdinal(2))
        assertEquals("④", SceneCanvas.circledOrdinal(4))
        assertEquals("⑳", SceneCanvas.circledOrdinal(20))
        assertEquals("(21)", SceneCanvas.circledOrdinal(21))
        assertEquals("(100)", SceneCanvas.circledOrdinal(100))
    }

    // ---- ② 每点点击范围映射到 jitterPx ----
    @Test
    fun `touchRadiusPx编译为jitterPx且精确点为零`() {
        val canvas = SceneCanvas(
            widthPx = 1080, heightPx = 1920,
            features = listOf(feat("f1")),
            points = listOf(
                SceneCanvas.CanvasPoint(id = "p1", x = 50.0, y = 50.0, touchRadiusPx = 12),
                SceneCanvas.CanvasPoint(id = "p2", x = 60.0, y = 60.0), // 默认 0
            ),
        )
        val actions = canvas.compileToActions(assets())
        assertEquals(2, actions.size)
        assertEquals(12, actions[0].jitterPx)
        assertEquals(0, actions[1].jitterPx) // 老脚本精确点，零回归
    }

    // ---- ③ 多点执行关系默认值 ----
    @Test
    fun `startAfter默认负一且随序列化保持零回归`() {
        val p = SceneCanvas.CanvasPoint(id = "p1")
        assertEquals(-1, p.startAfter)
        assertEquals(0, p.touchRadiusPx)
        val decoded = json.decodeFromString<SceneCanvas.CanvasPoint>(json.encodeToString(p))
        assertEquals(-1, decoded.startAfter)
        assertEquals(0, decoded.touchRadiusPx)
    }

    // ---- ④ 匹配引擎默认 NCC ----
    @Test
    fun `matchEngine默认NCC且结构引擎可显式opt-in`() {
        assertEquals(MatchEngine.NCC, feat("f1").matchEngine)
        assertEquals(MatchEngine.STRUCT, feat("f1", MatchEngine.STRUCT).matchEngine)
        // 老脚本 JSON 无 matchEngine 字段 → 反序列化为默认 NCC
        val legacy = "{\"id\":\"f1\",\"region\":{},\"templateKey\":\"feat:f1\"}"
        val decoded = json.decodeFromString<SceneCanvas.CanvasFeature>(legacy)
        assertEquals(MatchEngine.NCC, decoded.matchEngine)
    }

    // ---- ④-b v3.2.3：引擎字段真正进入编译产物（而非只存在于画布数据里） ----
    @Test
    fun `子特征引擎写入Condition而锚点恒为NCC`() {
        val canvas = SceneCanvas(
            widthPx = 1080, heightPx = 1920,
            features = listOf(
                feat("f1", MatchEngine.STRUCT), // 首个有效特征 = 锚点
                feat("f2", MatchEngine.STRUCT),
            ),
            points = listOf(SceneCanvas.CanvasPoint(id = "p1", x = 50.0, y = 50.0)),
        )
        val actions = canvas.compileToActions(mapOf("feat:f1" to "B1", "feat:f2" to "B2"))
        assertEquals(1, actions.size)
        val gate = actions[0].condition!!
        assertEquals(2, gate.children.size)
        // 锚点决定落点 → 运行时恒 NCC；子特征保留用户选择。
        assertEquals(MatchEngine.NCC, gate.children[0].matchEngine)
        assertEquals(MatchEngine.STRUCT, gate.children[1].matchEngine)
    }

    // ---- 零回归：老画布无 points 时仍降级单 TAP ----
    @Test
    fun `无点位老画布仍降级单TAP且新字段不干扰`() {
        val canvas = SceneCanvas(
            widthPx = 1080, heightPx = 1920, pointX = 30.0, pointY = 70.0,
            features = listOf(feat("f1")),
        )
        val actions = canvas.compileToActions(assets())
        assertEquals(1, actions.size)
        assertEquals(0, actions[0].jitterPx)
        assertEquals("画布·画布落点", actions[0].desc)
    }
}
