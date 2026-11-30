// SPDX-License-Identifier: MIT
package dev.nymph.auto.quality

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v3.3.1 · 抓帧去重纯函数门禁（#1）。
 * 连续截图去重：上一成功帧哈希存在且与新帧一致 → 判重复（不入画布、不清标注）。
 * 无基准（首次抓帧，prevHash=0）→ 恒不重复。
 */
class SceneCaptureDedupTest {

    @Test
    fun `首次抓帧（无基准）不判重复`() {
        assertFalse(dev.nymph.auto.ui.sceneworkbench.SceneCaptureManager.isDuplicateFrame(0, 12345))
    }

    @Test
    fun `同一画面连续抓帧判重复`() {
        assertTrue(dev.nymph.auto.ui.sceneworkbench.SceneCaptureManager.isDuplicateFrame(987654, 987654))
    }

    @Test
    fun `画面变化后不判重复`() {
        assertFalse(dev.nymph.auto.ui.sceneworkbench.SceneCaptureManager.isDuplicateFrame(987654, 111111))
    }
}
