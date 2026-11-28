// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.design

import dev.nymph.auto.core.model.Combine
import dev.nymph.auto.core.model.ConditionKind
import dev.nymph.auto.core.model.Region
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

/**
 * v3.2.0 三项画布增强单测，纯 JVM：
 *  ① 坐标双存储（原画像素真源 + 归一化百分比，缺省由百分比派生）；
 *  ② 稳定序号与 UUID 解耦（渲染序号不随列表下标重排）；
 *  ③ 可嵌套组合树（LogicGroup → 嵌套 Condition(COMBINE)，无效引用 fail-closed）。
 * 另锁定存量脚本零回归：无新字段时行为与 v3.1.4 逐字一致。
 */
class SceneCanvasV320EnhancementTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun feat(id: String) = SceneCanvas.CanvasFeature(
        id = id, label = id, region = Region(5.0, 5.0, 25.0, 25.0),
        similarity = 88, templateKey = "feat:$id",
    )
    private fun assets() = mapOf(
        "feat:f1" to "B1", "feat:f2" to "B2", "feat:f3" to "B3", "feat:f4" to "B4",
    )

    // ---- ① 坐标双存储 ----
    @Test
    fun `点位有像素真源时读像素否则由百分比派生`() {
        val withPx = SceneCanvas.CanvasPoint(id = "p1", x = 50.0, y = 50.0, xPx = 540, yPx = 960)
        assertEquals(540, withPx.pixelX(1080))
        assertEquals(960, withPx.pixelY(1920))

        val legacy = SceneCanvas.CanvasPoint(id = "p2", x = 25.0, y = 75.0) // xPx=-1
        assertEquals(270, legacy.pixelX(1080))
        assertEquals(1440, legacy.pixelY(1920))
    }

    @Test
    fun `坐标双存储序列化往返无损`() {
        val p = SceneCanvas.CanvasPoint(id = "p1", x = 50.0, y = 50.0, xPx = 540, yPx = 960, ordinal = 3)
        val back = json.decodeFromString(SceneCanvas.CanvasPoint.serializer(), json.encodeToString(p))
        assertEquals(p, back)
    }

    // ---- ② 稳定序号与 UUID 解耦 ----
    @Test
    fun `稳定序号删除中间点后其余编号不重排`() {
        val p1 = SceneCanvas.CanvasPoint(id = "pa", ordinal = 1)
        val p2 = SceneCanvas.CanvasPoint(id = "pb", ordinal = 2)
        val p3 = SceneCanvas.CanvasPoint(id = "pc", ordinal = 3)
        val remaining = listOf(p1, p3) // 删掉 pb
        val rendered = remaining.mapIndexed { i, p -> p.displayOrdinal(i) }
        assertEquals(listOf(1, 3), rendered) // 不是 [1,2]
    }

    @Test
    fun `老点位无序号时回退列表下标加一逐字等价v314`() {
        val legacy = listOf(
            SceneCanvas.CanvasPoint(id = "a"), SceneCanvas.CanvasPoint(id = "b"),
        )
        assertEquals(listOf(1, 2), legacy.mapIndexed { i, p -> p.displayOrdinal(i) })
    }

    @Test
    fun `UUID身份稳定且序号可独立变化`() {
        val p = SceneCanvas.CanvasPoint(id = "p-UUID-固定", ordinal = 1)
        val moved = p.copy(ordinal = 7)
        assertEquals(p.id, moved.id) // 身份不变
        assertEquals(7, moved.displayOrdinal(0))
    }

    // ---- ③ 可嵌套组合树 ----
    @Test
    fun `嵌套树编出两层COMBINE且叶子为APPEAR_IMAGE`() {
        val canvas = SceneCanvas(
            backgroundKey = "canvas:aa", widthPx = 1080, heightPx = 1920,
            features = listOf(feat("f1"), feat("f2"), feat("f3"), feat("f4")),
            points = listOf(SceneCanvas.CanvasPoint(id = "p1", x = 50.0, y = 50.0)),
            combine = Combine.ANY, minCount = 1,
            logicTree = SceneCanvas.LogicGroup(
                id = "root", combine = Combine.ANY, minCount = 1,
                children = listOf(
                    SceneCanvas.LogicGroup.LogicTerm(group = SceneCanvas.LogicGroup(
                        combine = Combine.ALL, children = listOf(
                            SceneCanvas.LogicGroup.LogicTerm(featureId = "f1"),
                            SceneCanvas.LogicGroup.LogicTerm(featureId = "f2"),
                        ))),
                    SceneCanvas.LogicGroup.LogicTerm(group = SceneCanvas.LogicGroup(
                        combine = Combine.ALL, children = listOf(
                            SceneCanvas.LogicGroup.LogicTerm(featureId = "f3"),
                            SceneCanvas.LogicGroup.LogicTerm(featureId = "f4"),
                        ))),
                ),
            ),
        )
        val actions = canvas.compileToActions(assets())
        assertEquals(1, actions.size)
        val gate = actions[0].condition!!
        assertEquals(ConditionKind.COMBINE, gate.kind)
        assertEquals(Combine.ANY, gate.combine) // 外层 (A∨B)
        assertEquals(2, gate.children.size)
        gate.children.forEach { child ->
            assertEquals(ConditionKind.COMBINE, child.kind)
            assertEquals(Combine.ALL, child.combine) // 内层 (x∧y)
            assertEquals(2, child.children.size)
            assertTrue(child.children.all { it.kind == ConditionKind.APPEAR_IMAGE })
        }
    }

    @Test
    fun `嵌套树叶子引用无模板时整条failClosed不派发`() {
        val canvas = SceneCanvas(
            features = listOf(feat("f1"), feat("f2")),
            points = listOf(SceneCanvas.CanvasPoint(id = "p1")),
            logicTree = SceneCanvas.LogicGroup(
                combine = Combine.ALL,
                children = listOf(
                    SceneCanvas.LogicGroup.LogicTerm(featureId = "f1"),
                    SceneCanvas.LogicGroup.LogicTerm(featureId = "MISSING"), // 无模板
                ),
            ),
        )
        assertTrue(canvas.compileToActions(assets()).isEmpty())
    }

    @Test
    fun `嵌套树空子组时failClosed不派发`() {
        val canvas = SceneCanvas(
            features = listOf(feat("f1")),
            points = listOf(SceneCanvas.CanvasPoint(id = "p1")),
            logicTree = SceneCanvas.LogicGroup(
                combine = Combine.ALL,
                children = listOf(SceneCanvas.LogicGroup.LogicTerm(group = SceneCanvas.LogicGroup(combine = Combine.ALL))),
            ),
        )
        assertTrue(canvas.compileToActions(assets()).isEmpty())
    }

    @Test
    fun `嵌套逻辑树序列化往返无损`() {
        val tree = SceneCanvas.LogicGroup(
            combine = Combine.ANY, minCount = 2,
            children = listOf(
                SceneCanvas.LogicGroup.LogicTerm(group = SceneCanvas.LogicGroup(
                    combine = Combine.ALL,
                    children = listOf(SceneCanvas.LogicGroup.LogicTerm(featureId = "f1")),
                )),
                SceneCanvas.LogicGroup.LogicTerm(featureId = "f2"),
            ),
        )
        val canvas = SceneCanvas(features = listOf(feat("f1"), feat("f2")), logicTree = tree)
        val back = json.decodeFromString(SceneCanvas.serializer(), json.encodeToString(canvas))
        assertEquals(tree, back.logicTree)
    }

    // ---- 零回归 ----
    @Test
    fun `无logicTree时走老扁平门控逐字等价v314`() {
        val canvas = SceneCanvas(
            features = listOf(feat("f1"), feat("f2")),
            points = listOf(SceneCanvas.CanvasPoint(id = "p1")),
            combine = Combine.N, minCount = 2, logicTree = null,
        )
        val gate = canvas.compileToActions(assets())[0].condition!!
        assertEquals(Combine.N, gate.combine)
        assertEquals(2, gate.runCountLimit)
        assertEquals(2, gate.children.size)
        assertTrue(gate.children.all { it.kind == ConditionKind.APPEAR_IMAGE })
    }

    @Test
    fun `老脚本JSON无新增字段反序列化后各项为缺省值`() {
        val oldJson = """{"backgroundKey":"canvas:aa","features":[],"points":[]}"""
        val c = json.decodeFromString(SceneCanvas.serializer(), oldJson)
        assertNull(c.logicTree)
        assertEquals(-1, SceneCanvas.CanvasPoint(id = "x").xPx)
        assertEquals(0, SceneCanvas.CanvasPoint(id = "x").ordinal)
    }
}
