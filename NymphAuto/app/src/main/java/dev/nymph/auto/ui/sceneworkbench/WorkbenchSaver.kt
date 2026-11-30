// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui.sceneworkbench

import dev.nymph.auto.core.design.SceneCanvas
import dev.nymph.auto.core.design.SceneBoard
import dev.nymph.auto.core.model.GlobalVerifyMethod
import dev.nymph.auto.core.model.Script

/**
 * 工作台保存层（P1 数据层收敛）：脚本写入的唯一入口。
 *
 * - 编译 + 合并统一走 [SceneCanvas.mergeInto]（core 唯一真源，新旧路径共用同一函数，
 *   等价性由 `WorkbenchMigrationGateTest` 锁死）。
 * - 整图门配置（N5）写回 Script 级字段。
 * - **#6 方向归一（读取侧补归一）**：旧脚本 `bind=PORTRAIT/LANDSCAPE` 无运行链支持，
 *   保存前统一收敛为 ANY；字段保留不删除，仅值归一。
 * - **#4 数据透传**：`clickZone` 等编辑器不再解释的字段随 `canvas` 原样合并，
 *   禁止用默认值覆盖旧脚本有效值（数据破坏）。
 *
 * 纯 JVM、零 Android 依赖，单测可直接构造 SceneCanvas 验证。
 */
object WorkbenchSaver {

    /** 保存前把旧脚本遗留的方向绑定收敛为 ANY（#6 读取侧归一）。 */
    fun normalizeOrientation(canvas: SceneCanvas): SceneCanvas =
        if (canvas.bind == SceneBoard.OrientationBinding.ANY) canvas
        else canvas.copy(bind = SceneBoard.OrientationBinding.ANY)

    /**
     * 画布编辑结果写回脚本。与旧对话框 `persistCanvas` 逐字同构：
     * mergeInto 编译产物 + 整图门配置写回，区别仅在此处统一做方向归一。
     */
    fun applySceneEdit(
        script: Script,
        canvas: SceneCanvas,
        assets: Map<String, String>,
        method: GlobalVerifyMethod,
        similarity: Int,
    ): Script {
        val normalized = normalizeOrientation(canvas)
        return SceneCanvas.mergeInto(script, normalized, assets).copy(
            globalMethod = method,
            globalVerifySimilarity = similarity.coerceIn(1, 100),
        )
    }
}
