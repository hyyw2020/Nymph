// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui.sceneworkbench

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dev.nymph.auto.ui.compose.NymphTheme

/**
 * 场景工作台（P2 迁移完成版）。
 *
 * - 数据装载：EditorScreen 经 [WorkbenchSession.pendingScript] 传入完整脚本快照
 *   （进程内缓冲，规避 Base64 assets 走 Intent extras 的 Binder 1MB 上限）。
 * - 保存：显式保存 / 抓帧瞬间落盘 / 返回键统一走 `SceneWorkbenchViewModel.persist` →
 *   `WorkbenchSaver.applySceneEdit`（core `mergeInto` 唯一编译链）→
 *   [WorkbenchSession.publishSaved] 回传编辑器并 setResult。
 * - #1：抓帧为页面内顶栏常驻按钮，`SceneCaptureManager` 单例承载，
 *   与 Activity 生命周期解耦；onStart/onStop 绑定与注销回调，重建后重绑。
 * - 主题：统一 `NymphTheme`（darkColorScheme + 语义状态色，#2）。
 *
 * 清单已声明 `configChanges=orientation|screenSize|screenLayout|keyboardHidden`：
 * 旋转不销毁重建，Compose 状态自然延续；万一级联重建（低内存回收），
 * onCreate 从 Session 重新装载最近保存的脚本（抓帧即落盘保证不丢底图）。
 */
class SceneWorkbenchActivity : ComponentActivity() {

    private val viewModel = SceneWorkbenchViewModel()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 装载脚本快照（EditorScreen 传入）；Session 为空（进程被回收后重开）时以空脚本起步，
        // 抓帧链可用，保存后照常回传。
        WorkbenchSession.pendingScript?.let { viewModel.loadScript(it) }
        WorkbenchSession.pendingScript = null

        // 保存回调：回传编辑器（Compose State）+ for-result 双通道。
        viewModel.saveListener = { script ->
            WorkbenchSession.publishSaved(script)
            setResult(RESULT_OK)
        }

        // 返回即保存：走 OnBackPressedDispatcher（enableOnBackInvokedCallback=true 生效通道），
        // 与旧版「返回前先静默落盘」语义一致。
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                viewModel.persist(auto = true)
                finish()
            }
        })

        setContent {
            NymphTheme {
                SceneWorkbenchScreen(
                    viewModel = viewModel,
                    onClose = { finish() },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.bindCaptureCallbacks()
    }

    override fun onStop() {
        viewModel.unbindCaptureCallbacks()
        super.onStop()
    }

    override fun onDestroy() {
        viewModel.saveListener = null
        // 页面销毁：注销回调并复位抓帧状态（单例模块不持有 Bitmap，无泄漏面）。
        SceneCaptureManager.release()
        super.onDestroy()
    }
}
