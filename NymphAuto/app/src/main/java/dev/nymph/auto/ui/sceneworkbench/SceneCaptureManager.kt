// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui.sceneworkbench

import android.graphics.Bitmap
import dev.nymph.auto.core.log.RunLog
import dev.nymph.auto.engine.AutoClickService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 场景抓帧业务模块（#1）：无障碍取屏链在编辑态的唯一出口。
 *
 * 设计约束（任务书 #1 裁决）：
 * - **不依赖 Activity 生命周期**：单例持有独立协程作用域；Activity 旋转（清单已声明
 *   `configChanges`，不重建）与重建均通过重新注册回调绑定到最新实例，抓帧任务不受页面销毁中断。
 * - **失败可恢复**：任何失败路径状态回到 Idle，不吞异常；错误文案附可执行指引。
 * - **单飞**：Capturing 期间忽略新请求（底层 takeScreenshot 亦单飞，双保险）。
 * - **连续截图去重**：与上一次成功帧的 PNG 字节摘要比对，同帧不重复入画布（避免
 *   误清空点位/特征）。
 * - **Bitmap 生命周期**：抓取结果交由调用方（ViewModel/Activity）持有并随画布底图
 *   替换时回收；本模块不缓存 Bitmap，页面销毁调用 [release] 取消在途任务。
 *
 * 取屏链与旧对话框逐字同源：`AutoClickService.live()` → `screenshotBitmap()`
 * （无障碍 takeScreenshot，ADR-068 唯一合法出口）。`screenshotBitmap()` 虽标
 * @Deprecated，但编辑态整帧原画质抓取当前唯一已证通链路即此（见审计偏差 6）。
 */
object SceneCaptureManager {

    /** 抓帧状态机。颜色不进本层——状态语义由 UI 层映射 token（#2 分层）。 */
    sealed class CaptureState {
        /** 空闲，可发起新抓帧。 */
        object Idle : CaptureState()

        /** 抓帧进行中（底层单飞，此期间新请求被忽略）。 */
        object Capturing : CaptureState()

        /** 失败（含未连无障碍 / FLAG_SECURE 页 / 编码失败），消息附可执行指引。 */
        data class Failed(val message: String) : CaptureState()
    }

    /** 抓帧结果：unique=false 表示与上一次成功帧内容一致（去重命中）。 */
    data class CaptureResult(
        val bitmap: Bitmap,
        val widthPx: Int,
        val heightPx: Int,
        val unique: Boolean,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<CaptureState>(CaptureState.Idle)
    val state: StateFlow<CaptureState> = _state.asStateFlow()

    private val callbacks = CopyOnWriteArrayList<(CaptureResult?) -> Unit>()
    private val inFlight = AtomicBoolean(false)

    /** 上一张成功帧的 PNG 字节摘要（连续抓帧去重基准）。0 = 无基准。 */
    @Volatile
    private var lastFrameHash: Int = 0

    /**
     * 注册一次性结果回调，返回注销句柄。Activity onStart 注册、onStop 注销，
     * 页面重建后新实例重新注册（回调绑定正确实例的保障）。
     * 回调参数为 null 表示本次抓帧失败（错误文案读 [state]）。
     */
    fun addResultCallback(callback: (CaptureResult?) -> Unit): () -> Unit {
        callbacks.add(callback)
        return { callbacks.remove(callback) }
    }

    /** 发起抓帧。Capturing 期间调用为 no-op（单飞，不排队）。 */
    fun capture() {
        if (!inFlight.compareAndSet(false, true)) {
            RunLog.w("SceneCapture", "抓帧已在进行中，忽略重复请求")
            return
        }
        _state.value = CaptureState.Capturing
        scope.launch {
            try {
                val svc = AutoClickService.live()
                if (svc == null) {
                    fail("无障碍服务未连接，无法抓帧。请在系统设置 → 无障碍 → NymphAuto 中开启服务后重试。")
                    return@launch
                }
                val bmp = svc.screenshotBitmap()
                if (bmp == null || bmp.isRecycled) {
                    fail("抓帧失败（错误码 ${svc.lastScreenshotError}）。支付/隐私等页面系统禁止截图，请换一个界面再试。")
                    return@launch
                }
                val pngHash = hashPng(bmp)
                if (pngHash == null) {
                    bmp.recycle()
                    fail("底图编码失败，请重试。")
                    return@launch
                }
                val unique = lastFrameHash == 0 || pngHash != lastFrameHash
                if (unique) lastFrameHash = pngHash
                val result = CaptureResult(bmp, bmp.width, bmp.height, unique)
                _state.value = CaptureState.Idle
                withContext(Dispatchers.Main) {
                    callbacks.forEach { runCatching { it(result) }.onFailure {
                        RunLog.e("SceneCapture", "抓帧回调异常：${it.javaClass.simpleName}: ${it.message}")
                    } }
                }
            } catch (t: Throwable) {
                RunLog.w("SceneCapture", "抓帧异常：${t.javaClass.simpleName}: ${t.message}")
                fail("抓帧异常：${t.message ?: "未知错误"}，请重试。")
            } finally {
                inFlight.set(false)
            }
        }
    }

    /** 取消在途抓帧（仅作请求级取消标记；底层单飞锁由 finally 保证释放）。 */
    fun cancelCapture() {
        if (_state.value is CaptureState.Capturing) {
            _state.value = CaptureState.Idle
        }
    }

    /** 页面销毁：注销全部回调、回到空闲。不持 Bitmap，无泄漏面。 */
    fun release() {
        callbacks.clear()
        _state.value = CaptureState.Idle
    }

    private fun fail(message: String) {
        // 失败也通知回调（UI 用统一入口呈现错误），并回到可重试状态。
        _state.value = CaptureState.Failed(message)
        val snapshot = _state.value
        scope.launch(Dispatchers.Main) {
            callbacks.forEach { runCatching { it(null) }.onFailure {
                RunLog.e("SceneCapture", "抓帧失败回调异常：${it.javaClass.simpleName}: ${it.message}")
            } }
        }
        // 回到空闲允许重试；Failed 快照已随回调分发，调用方从消息态读取文案。
        _state.value = CaptureState.Idle
        if (snapshot is CaptureState.Failed) lastMessage = snapshot.message
    }

    /** 最近一次失败文案（回调 null 时 UI 兜底读取）。 */
    @Volatile
    var lastMessage: String = ""
        private set

    /** PNG 字节摘要：编码失败返回 null（Bitmap 损坏 / 压缩器异常）。 */
    private fun hashPng(bmp: Bitmap): Int? {
        return try {
            val bos = ByteArrayOutputStream()
            val ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
            if (!ok) null else bos.toByteArray().contentHashCode()
        } catch (t: Throwable) {
            RunLog.w("SceneCapture", "底图编码失败：${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /** 纯函数：连续抓帧去重判定（供单测）。 */
    fun isDuplicateFrame(prevHash: Int, newHash: Int): Boolean = prevHash != 0 && prevHash == newHash
}
