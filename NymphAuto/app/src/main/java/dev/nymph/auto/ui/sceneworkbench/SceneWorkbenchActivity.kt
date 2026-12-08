// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui.sceneworkbench

import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dev.nymph.auto.ui.compose.NymphTheme

/**
 * 场景工作台（v3.4.0）。
 *
 * - 数据装载：EditorScreen 经 [WorkbenchSession.pendingScript] 传入完整脚本快照
 *   （进程内缓冲，规避 Base64 assets 走 Intent 的 Binder 1MB 上限）。
 * - 保存：显式保存 / 抓帧瞬间落盘 / 返回键统一走 `SceneWorkbenchViewModel.persist` →
 *   `WorkbenchSaver.applySceneEdit`（core `mergeInto` 唯一编译链）→
 *   [WorkbenchSession.publishSaved] 回传编辑器并 setResult。
 * - **抓帧双通道（v3.4.0）**：
 *   1. 页面内顶栏按钮——工作台前台时抓当前画面；
 *   2. **悬浮抓帧球**（[CaptureBallHost]）——浮在目标应用之上，可在 APK 外抓帧；
 *      抓到的帧由 [SceneCaptureManager] 暂存，工作台 `onStart` 时 `consumePending` 应用。
 *   `onStop` 不释放悬浮球（否则切到目标应用就抓不到），仅 `onDestroy` 移除。
 * - 主题：统一 `NymphTheme`（darkColorScheme + 语义状态色）。
 *
 * 清单已声明 `configChanges=orientation|screenSize|screenLayout|keyboardHidden`：
 * 旋转不销毁重建，Compose 状态自然延续；悬浮球在 [onConfigurationChanged] 重排回屏内。
 */
class SceneWorkbenchActivity : ComponentActivity() {

    private val viewModel = SceneWorkbenchViewModel()
    private lateinit var captureBall: CaptureBallHost

    /** 用户对抓帧球的显式意图：true=希望显示。用于区分「自动挂起」与「用户手动隐藏」，避免回到前台又冒出来。 */
    private var ballWanted = false

    /** 首次自动挂起只尝试一次，权限缺失后不再反复打扰。 */
    private var ballAutoTried = false

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 装载脚本快照（EditorScreen 传入）；Session 为空（进程被回收后重开）时以空脚本起步。
        WorkbenchSession.pendingScript?.let { viewModel.loadScript(it) }
        WorkbenchSession.pendingScript = null

        // 保存回调：回传编辑器（Compose State）+ for-result 双通道。
        viewModel.saveListener = { script ->
            WorkbenchSession.publishSaved(script)
            setResult(RESULT_OK)
        }

        // 返回即保存：走 OnBackPressedDispatcher，与旧版「返回前先静默落盘」语义一致。
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                viewModel.persist(auto = true)
                finish()
            }
        })

        captureBall = CaptureBallHost(this)

        setContent {
            NymphTheme {
                SceneWorkbenchScreen(
                    viewModel = viewModel,
                    onClose = { finish() },
                    onToggleCaptureBall = ::toggleCaptureBall,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.bindCaptureCallbacks()
        // 后台抓帧闭环：切到目标应用点球抓到的帧，回到工作台立即应用。
        SceneCaptureManager.consumePending()?.let { viewModel.applyCapturedFrame(it) }
        // 进入工作台按用户意图恢复抓帧球；首次进入自动尝试挂起（权限缺失则静默，
        // 页面内按钮仍可用并会引导授权）。
        if (ballWanted) {
            tryShowCaptureBall(showToast = false)
        } else if (!ballAutoTried) {
            ballAutoTried = true
            if (tryShowCaptureBall(showToast = false)) ballWanted = true
        }
    }

    override fun onStop() {
        viewModel.unbindCaptureCallbacks()
        // 注意：不 hide 抓帧球——用户切到目标应用后仍需它浮在目标界面上抓帧。
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captureBall.onConfigurationChanged(newConfig)
    }

    override fun onDestroy() {
        viewModel.saveListener = null
        // 页面销毁：移除悬浮球并复位抓帧状态（单例模块不长期持有 Bitmap）。
        captureBall.hide()
        SceneCaptureManager.release()
        super.onDestroy()
    }

    /** 顶栏「抓帧球」开关：缺权限时引导，成功则提示用法。 */
    private fun toggleCaptureBall() {
        if (captureBall.isShowing) {
            captureBall.hide()
            ballWanted = false
            Toast.makeText(this, "已隐藏抓帧球", Toast.LENGTH_SHORT).show()
            return
        }
        ballWanted = true
        if (!tryShowCaptureBall(showToast = true)) ballWanted = false
    }

    private fun tryShowCaptureBall(showToast: Boolean): Boolean {
        val ok = captureBall.show {
            // 点球即抓当前前台帧。抓帧前先隐藏球体，避免球被拍进画布；
            // 抓完（成功或失败）再恢复，便于连续抓多个界面。
            captureBall.hide()
            mainHandler.postDelayed({
                SceneCaptureManager.capture()
                mainHandler.postDelayed({
                    if (ballWanted) tryShowCaptureBall(showToast = false)
                }, RESTORE_BALL_MS)
            }, HIDE_SETTLE_MS)
            Toast.makeText(this, "正在抓取当前画面…", Toast.LENGTH_SHORT).show()
        }
        if (!ok && showToast) {
            Toast.makeText(this, captureBall.lastError, Toast.LENGTH_LONG).show()
        } else if (ok && showToast) {
            Toast.makeText(
                this,
                "抓帧球已显示：切到目标界面后点它抓帧，返回工作台自动应用。",
                Toast.LENGTH_LONG,
            ).show()
        }
        return ok
    }

    private companion object {
        /** 隐藏球体到截图的静置时间：保证窗口已从合成层移除，不被拍进底图。 */
        const val HIDE_SETTLE_MS = 220L

        /** 截图完成到恢复球体的间隔。 */
        const val RESTORE_BALL_MS = 1500L
    }
}
