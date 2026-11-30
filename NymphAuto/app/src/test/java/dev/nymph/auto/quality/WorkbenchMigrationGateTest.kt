// SPDX-License-Identifier: MIT
package dev.nymph.auto.quality

import dev.nymph.auto.core.design.SceneBoard
import dev.nymph.auto.core.design.SceneCanvas
import dev.nymph.auto.core.design.SceneCanvas.CanvasFeature
import dev.nymph.auto.core.design.SceneCanvas.CanvasPoint
import dev.nymph.auto.core.design.SceneCanvas.PointGesture
import dev.nymph.auto.core.model.ActionType
import dev.nymph.auto.core.model.GlobalVerifyMethod
import dev.nymph.auto.core.model.Region
import dev.nymph.auto.core.model.Script
import dev.nymph.auto.ui.sceneworkbench.WorkbenchSaver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v3.3.1 · 场景工作台迁移等价性门禁（P2/P3，第 0 步审计「数据字段映射表」的
 * 可执行断言）。新旧保存路径共用 [SceneCanvas.mergeInto] 编译链；本测试锁死：
 *
 *  - #4：`clickZone` 等编辑器不再解释的字段在保存后**原样透传**，
 *    禁止被默认值覆盖（数据破坏即视为回归）；
 *  - #6：旧脚本 `bind=PORTRAIT/LANDSCAPE` 反序列化/保存后统一收敛为 `ANY`，
 *    编译产物不含方向绑定信息（运行链恒 ANY 语义）；
 *  - 旧脚本兼容：无 points 的老画布编译为单 TAP（pointX/pointY）；
 *    带 points 的画布按序编译 N 条「画布·」Action，门控只挂第 1 条；
 *  - 整图门配置写回 Script 级字段（新旧路径同构）；
 *  - 新旧路径等价：同输入下 `WorkbenchSaver.applySceneEdit` 与旧对话框
 *    persistCanvas（mergeInto + copy）产出逐字段一致的 Script。
 *
 * 边界：纯 JVM 断言（core 数据层 + 编译链）；Compose UI 与真机手势不在本测试范围。
 */
class WorkbenchMigrationGateTest {

    /** 构造带底图 + 1 特征（模板占位）+ 可选点位的画布。 */
    private fun canvas(
        points: List<CanvasPoint> = listOf(point(1, 30.0, 40.0)),
        clickZone: Region = Region(),
        bind: SceneBoard.OrientationBinding = SceneBoard.OrientationBinding.ANY,
    ): SceneCanvas = SceneCanvas(
        backgroundKey = "canvas:test000000000001",
        widthPx = 1080, heightPx = 2400,
        features = listOf(
            CanvasFeature(id = "feat1", label = "特征1", region = Region(10.0, 10.0, 30.0, 20.0), templateKey = "feat:t1"),
        ),
        points = points,
        clickZone = clickZone,
        bind = bind,
    )

    private fun point(ordinal: Int, x: Double, y: Double) = CanvasPoint(
        id = "p$ordinal", ordinal = ordinal, x = x, y = y, gesture = PointGesture.TAP,
    )

    private val assets = mapOf(
        "canvas:test000000000001" to "ZmFrZQ==", // 占位 base64（编译链只判非空）
        "feat:t1" to "ZmFrZQ==",
    )

    /** 旧对话框 persistCanvas 的逐字同构（迁移前的基线实现）。 */
    private fun legacyPersist(script: Script, canvas: SceneCanvas, method: GlobalVerifyMethod, sim: Int): Script =
        SceneCanvas.mergeInto(script, canvas, assets).copy(
            globalMethod = method,
            globalVerifySimilarity = sim.coerceIn(1, 100),
        )

    // ---- #4 clickZone 数据透传 -------------------------------------------------

    @Test
    fun `clickZone 保存后原样透传，不被默认值覆盖`() {
        val zone = Region(12.0, 18.0, 80.0, 90.0)
        val saved = WorkbenchSaver.applySceneEdit(Script(), canvas(clickZone = zone), assets, GlobalVerifyMethod.OFF, 70)
        assertEquals(zone, saved.canvas?.clickZone)
    }

    @Test
    fun `旧脚本有效 clickZone 不会被新会话默认 Region 覆盖`() {
        val zone = Region(5.0, 5.0, 95.0, 95.0)
        val loaded = canvas(clickZone = zone)
        // 模拟工作台装载→不改 clickZone→直接保存（编辑器不解释该字段）
        val saved = WorkbenchSaver.applySceneEdit(Script(), loaded, assets, GlobalVerifyMethod.OFF, 70)
        assertEquals("clickZone 必须原样保留", zone, saved.canvas?.clickZone)
    }

    // ---- #6 方向归一 ------------------------------------------------------------

    @Test
    fun `旧脚本 PORTRAIT 方向绑定保存后收敛为 ANY`() {
        val saved = WorkbenchSaver.applySceneEdit(
            Script(), canvas(bind = SceneBoard.OrientationBinding.PORTRAIT), assets,
            GlobalVerifyMethod.OFF, 70,
        )
        assertEquals(SceneBoard.OrientationBinding.ANY, saved.canvas?.bind)
    }

    @Test
    fun `旧脚本 LANDSCAPE 方向绑定保存后收敛为 ANY`() {
        val saved = WorkbenchSaver.applySceneEdit(
            Script(), canvas(bind = SceneBoard.OrientationBinding.LANDSCAPE), assets,
            GlobalVerifyMethod.OFF, 70,
        )
        assertEquals(SceneBoard.OrientationBinding.ANY, saved.canvas?.bind)
        // 字段仍存在（不删除序列化形状），只是值归一。
        assertTrue(saved.canvas != null)
    }

    // ---- 旧脚本兼容：编译形状 -----------------------------------------------------

    @Test
    fun `无 points 的老画布编译为单 TAP 兼容落点`() {
        val legacy = canvas(points = emptyList()).copy(pointX = 33.0, pointY = 44.0)
        val actions = legacy.compileToActions(assets)
        assertEquals(1, actions.size)
        assertEquals(ActionType.TAP, actions[0].type)
        assertEquals(33.0, actions[0].x, 0.001)
        assertEquals(44.0, actions[0].y, 0.001)
    }

    @Test
    fun `带 points 的画布按序编译 N 条画布 Action，门控只挂第一条`() {
        val c = canvas(points = listOf(point(1, 20.0, 30.0), point(2, 50.0, 60.0)))
        val actions = c.compileToActions(assets)
        assertEquals(2, actions.size)
        assertTrue(actions.all { it.desc.startsWith(SceneCanvas.CANVAS_ACTION_TAG) })
        assertTrue("仅第 1 条挂合取门控", actions[0].condition != null && actions[1].condition == null)
    }

    @Test
    fun `无有效模板的特征不参与编译（fail-closed 空列表）`() {
        val c = canvas().copy(features = listOf(CanvasFeature(id = "feat1", region = Region(1.0, 1.0, 5.0, 5.0), templateKey = "")))
        assertTrue(c.compileToActions(assets).isEmpty())
    }

    // ---- 新旧保存路径等价性（等价性测试：P6 物理删除的依据） ------------------------

    @Test
    fun `新路径与旧路径在任意 bind 输入下产出等价 Script（bind 除外，ANY 归一为新增语义）`() {
        val base = Script(name = "等价性")
        val c = canvas(bind = SceneBoard.OrientationBinding.ANY)
        val legacy = legacyPersist(base, c, GlobalVerifyMethod.NCC, 66)
        val modern = WorkbenchSaver.applySceneEdit(base, c, assets, GlobalVerifyMethod.NCC, 66)
        assertEquals(legacy, modern)
    }

    @Test
    fun `新路径对 PORTRAIT 旧脚本与旧路径的差异仅为方向归一`() {
        val base = Script(name = "归一差异")
        val c = canvas(bind = SceneBoard.OrientationBinding.PORTRAIT)
        val legacy = legacyPersist(base, c, GlobalVerifyMethod.OFF, 70)
        val modern = WorkbenchSaver.applySceneEdit(base, c, assets, GlobalVerifyMethod.OFF, 70)
        // 除 bind 归一外逐字段一致：对比「modern 与把 legacy 里的 canvas 归一后的结果」。
        val legacyNormalized = legacy.copy(canvas = legacy.canvas?.let { WorkbenchSaver.normalizeOrientation(it) })
        assertEquals(legacyNormalized, modern)
        assertNotEquals(legacy.canvas?.bind, modern.canvas?.bind)
    }

    @Test
    fun `整图门配置写回 Script 级字段且受 1-100 约束`() {
        val saved = WorkbenchSaver.applySceneEdit(Script(), canvas(), assets, GlobalVerifyMethod.NCC, 200)
        assertEquals(GlobalVerifyMethod.NCC, saved.globalMethod)
        assertEquals(100, saved.globalVerifySimilarity)
    }
}
