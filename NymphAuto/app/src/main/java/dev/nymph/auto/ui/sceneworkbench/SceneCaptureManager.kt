// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui.sceneworkbench

import android.graphics.Bitmap
import dev.nymph.auto.core.log.RunLog
import dev.nymph.auto.engine.AutoClickService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
 * 设计约束：
 * - **不依赖 Activity 生命周期**：单例持有独立协程作用域；Activity 旋转（清单已声明
 *   `configChanges`，不重建）与重建均通过重新注册回调绑定到最新实例，抓帧任务不受页面销毁中断。
 * - **支持后台抓帧（v3.4.0）**：用户切到目标应用点悬浮抓帧球时，工作台 Activity 已 `onStop`
 *   并注销回调。此时抓到的帧进入 [pendingResult] 暂存，待工作台回到前台（`onStart` 重新注册）
 *   时由 [consumePending] 取出应用——这是「在 APK 外截图」能够闭环的关键。
 * - **失败可恢复**：任何失败路径状态回到 Idle，不吞异常；错误按 [FailKind] 分类，
 *   文案附可执行指引（不再用「可能原因」笼统猜测）。
 * - **单飞**：Capturing 期间忽略新请求（底层 takeScreenshot 亦单飞，双保险）。
 * - **连续截图去重**：与上一次成功帧的 PNG 字节摘要比对，同帧不重复入画布。
 * - **Bitmap 生命周期**：抓取结果交由调用方持有并随画布底图替换时回收；本模块不长期缓存
 *   Bitmap（[pendingResult] 被消费或 [release] 时回收）。
 *
 * 取屏链：`AutoClickService.live()` → `screenshotBitmap()`（无障碍 takeScreenshot，ADR-068 唯一合法出口）。
 */
object SceneCaptureManager {

    /** 抓帧状态机。颜色不进本层——状态语义由 UI 层映射 token。 */
    sealed class CaptureState {
        /** 空闲，可发起新抓帧。 */
        object Idle : CaptureState()

        /** 抓帧进行中（底层单飞，此期间新请求被忽略）。 */
        object Capturing : CaptureState()

        /** 失败（含未连无障碍 / FLAG_SECURE 页 / 超时 / 编码失败）。 */
        data class Failed(val message: String) : CaptureState()
    }

    /** 失败分类：决定 UI 给出哪一种恢复动作，而不是一句笼统的「可能原因」。 */
    enum class FailKind {
        /** 无障碍服务未连接。 */
        NO_SERVICE,

        /** 当前窗口带 FLAG_SECURE（支付/隐私页），系统禁止截图。 */
        SECURE_WINDOW,

        /** 截图请求超时（系统截图队列拥塞）。 */
        TIMEOUT,

        /** 单飞丢弃：上一次请求仍在途（可立即重试）。 */
        BUSY,

        /** 系统版本不支持无障碍截图（< Android 11）。 */
        UNSUPPORTED,

        /** 底图 PNG 编码失败（Bitmap 损坏/压缩器异常）。 */
        ENCODE_FAILED,

        /** 其它未知异常。 */
        UNKNOWN,
    }

    /** 抓帧结果：unique=false 表示与上一次成功帧内容一致（去重命中）。 */
    data class CaptureResult(
        val bitmap: Bitmap,
        val widthPx: Int,
        val heightPx: Int,
        val unique: Boolean,
    )

    /** 最近一次失败的结构化描述（UI 据此给恢复动作）。 */
    data class Failure(val kind: FailKind, val code: Int, val message: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<CaptureState>(CaptureState.Idle)
    val state: StateFlow<CaptureState> = _state.asStateFlow()

    private val callbacks = CopyOnWriteArrayList<(CaptureResult?) -> Unit>()
    private val inFlight = AtomicBoolean(false)

    /** 上一张成功帧的 PNG 字节摘要（连续抓帧去重基准）。0 = 无基准。 */
    @Volatile
    private var lastFrameHash: Int = 0

    /** 后台抓帧暂存：工作台不在前台时抓到的帧，等回到前台再消费。 */
    @Volatile
    private var pendingResult: CaptureResult? = null

    /** 最近一次失败（结构化）。 */
    @Volatile
    var lastFailure: Failure? = null
        private set

    /** 最近一次失败文案（回调 null 时 UI 兜底读取）。 */
    @Volatile
    var lastMessage: String = ""
        private set

    /**
     * 注册一次性结果回调，返回注销句柄。Activity onStart 注册、onStop 注销，
     * 页面重建后新实例重新注册。回调参数为 null 表示本次抓帧失败（错误文案读 [lastFailure]）。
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
                    fail(FailKind.NO_SERVICE, 0, "无障碍服务未连接。请在系统设置 → 无障碍 → NymphAuto 中开启服务后重试。")
                    return@launch
                }
                val bmp = svc.screenshotBitmap()
                val code = svc.lastScreenshotError
                if (bmp == null || bmp.isRecycled) {
                    val kind = classify(code)
                    fail(kind, code, messageFor(kind, code))
                    return@launch
                }
                val pngHash = hashPng(bmp)
                if (pngHash == null) {
                    bmp.recycle()
                    fail(FailKind.ENCODE_FAILED, 0, "底图编码失败，请重试。")
                    return@launch
                }
                val unique = lastFrameHash == 0 || pngHash != lastFrameHash
                if (unique) lastFrameHash = pngHash
                val result = CaptureResult(bmp, bmp.width, bmp.height, unique)
                _state.value = CaptureState.Idle
                RunLog.i("SceneCapture", "抓帧成功 ${bmp.width}×${bmp.height} unique=$unique")
                withContext(Dispatchers.Main) {
                    if (callbacks.isEmpty()) {
                        // 工作台不在前台：暂存，等 onStart 消费（后台抓帧闭环）。
                        pendingResult?.bitmap?.takeIf { !it.isRecycled }?.recycle()
                        pendingResult = result
                        RunLog.i("SceneCapture", "工作台不在前台，帧已暂存待前台消费")
                    } else {
                        callbacks.forEach { runCatching { it(result) }.onFailure {
                            RunLog.e("SceneCapture", "抓帧回调异常：${it.javaClass.simpleName}: ${it.message}")
                        } }
                    }
                }
            } catch (t: Throwable) {
                RunLog.e("SceneCapture", "抓帧异常：${t.javaClass.simpleName}: ${t.message}")
                fail(FailKind.UNKNOWN, 0, "抓帧异常：${t.message ?: "未知错误"}，请重试。")
            } finally {
                inFlight.set(false)
            }
        }
    }

    /**
     * 取出后台暂存帧（工作台 onStart 注册回调后调用）。有则清空并返回，无则 null。
     * 调用方负责在应用后回收 Bitmap。
     */
    fun consumePending(): CaptureResult? {
        val r = pendingResult ?: return null
        pendingResult = null
        return r
    }

    /** 取消在途抓帧（仅作请求级取消标记；底层单飞锁由 finally 保证释放）。 */
    fun cancelCapture() {
        if (_state.value is CaptureState.Capturing) {
            _state.value = CaptureState.Idle
        }
    }

    /** 页面销毁：注销全部回调、释放暂存帧、回到空闲。 */
    fun release() {
        callbacks.clear()
        pendingResult?.bitmap?.takeIf { !it.isRecycled }?.recycle()
        pendingResult = null
        _state.value = CaptureState.Idle
    }

    /** 错误码 → 失败分类。 */
    private fun classify(code: Int): FailKind = when (code) {
        AutoClickService.SHOT_ERROR_BUSY -> FailKind.BUSY
        AutoClickService.SHOT_ERROR_TIMEOUT -> FailKind.TIMEOUT
        AutoClickService.SHOT_ERROR_UNSUPPORTED -> FailKind.UNSUPPORTED
        android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> FailKind.SECURE_WINDOW
        else -> FailKind.UNKNOWN
    }

    /** 失败分类 → 可执行文案（不再用「可能原因」笼统猜测）。 */
    private fun messageFor(kind: FailKind, code: Int): String = when (kind) {
        FailKind.SECURE_WINDOW ->
            "当前页面禁止截图（FLAG_SECURE，常见于支付/隐私/银行页）。请切换到目标界面后再抓帧。"
        FailKind.TIMEOUT ->
            "截图请求超时（系统截图通道繁忙）。请稍后重试；若持续失败，检查是否有录屏/投屏应用占用屏幕。"
        FailKind.BUSY ->
            "上一次截图尚未完成，请稍候再抓。"
        FailKind.UNSUPPORTED ->
            "当前系统版本不支持无障碍截图（需 Android 11 及以上）。"
        FailKind.NO_SERVICE ->
            "无障碍服务未连接。请在系统设置 → 无障碍 → NymphAuto 中开启服务后重试。"
        FailKind.ENCODE_FAILED -> "底图编码失败，请重试。"
        FailKind.UNKNOWN -> "抓帧失败（错误码 $code）。请重试；若持续失败，请检查无障碍服务与录屏占用。"
    }

    private fun fail(kind: FailKind, code: Int, message: String) {
        RunLog.w("SceneCapture", "抓帧失败[$kind] code=$code：$message")
        val f = Failure(kind, code, message)
        lastFailure = f
        lastMessage = message
        _state.value = CaptureState.Failed(message)
        scope.launch(Dispatchers.Main) {
            callbacks.forEach { runCatching { it(null) }.onFailure {
                RunLog.e("SceneCapture", "抓帧失败回调异常：${it.javaClass.simpleName}: ${it.message}")
            } }
        }
        // 回到空闲允许重试；Failed 快照已随回调分发，调用方从 lastFailure 读取结构。
        _state.value = CaptureState.Idle
    }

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
