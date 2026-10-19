package dev.nymph.auto.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor

/**
 * 无障碍服务桥接：手势注入的承载体 + 截图 + 节点树 + 全局动作。
 *
 * 设计要点：
 * - instance 静态持有仅用于跨组件（RunnerService）发现服务，**执行前必须重新校验**，
 *   防止服务解绑重连后 GestureEngine 持有失效实例（PureClick 的已知缺口 R4）。
 * - takeScreenshot 仅 API 30+；更低版本明确返回 null 由上层降级。
 */
class AutoClickService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        serviceInfo = serviceInfo?.apply {
            flags = flags or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
    }

    override fun onUnbind(intent: Intent): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* 由 NodeFinder 主动查询 */ }

    override fun onInterrupt() { /* 无语音反馈，无需处理 */ }

    /**
     * 最近一次截图失败的错误码（0=成功或未失败）。
     * ERROR_TAKE_SCREENSHOT_SECURE_WINDOW 表示当前窗口带 FLAG_SECURE
     * （截图黑帧）——能力矩阵据此判 RESTRICTED 档。
     */
    @Volatile
    var lastScreenshotError: Int = 0
        private set

    /** 无障碍截图（API 30+）。最多重试 1 次，3s 超时。 */
    suspend fun screenshotBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        var attempt = 0
        while (attempt < 2) {
            val done = CompletableDeferred<Bitmap?>()
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    Executor { it.run() },
                    object : TakeScreenshotCallback {
                        override fun onSuccess(result: ScreenshotResult) {
                            lastScreenshotError = 0
                            try {
                                val hardware = result.hardwareBuffer
                                val wrapped = Bitmap.wrapHardwareBuffer(hardware, result.colorSpace)
                                val software = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                                runCatching { wrapped?.recycle() }
                                hardware.close()
                                done.complete(software)
                            } catch (e: Exception) {
                                done.complete(null)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            // 外传错误码：secure 窗口（黑帧）与普通失败要区分——
                            // 前者判能力矩阵 RESTRICTED 档，后者走熔断重试
                            lastScreenshotError = errorCode
                            done.complete(null)
                        }
                    },
                )
            } catch (e: Exception) {
                return null
            }
            val bmp = withTimeoutOrNull(3000L) { done.await() }
            if (bmp != null) return bmp
            attempt++
            if (attempt < 2) delay(400L)
        }
        return null
    }

    /** 全局动作：返回/主页/任务/通知/锁屏等。 */
    fun global(action: Int): Boolean = performGlobalAction(action)

    /** 当前前台窗口根节点。 */
    fun rootInActiveWindow(): AccessibilityNodeInfo? =
        runCatching { rootInActiveWindow }.getOrNull()

    /**
     * 屏幕真实尺寸与旋转。
     *
     * 注意（Android 12 崩溃根因）：不能用 `Context.getDisplay()`——Service 是
     * 非 UI context，该方法在 Android 12 抛 UnsupportedOperationException
     * （低版本抛出的时机更晚，靠 runCatching 掩盖了）。正确做法：
     *  1. API 30+：WindowManager.maximumWindowMetrics.bounds（与 display context 无关）
     *  2. 回退：defaultDisplay.getRealMetrics（弃用但 Service 下可用）
     *  3. 兜底：前台窗口根节点的屏幕 bounds（无障碍服务下最可靠）
     */
    fun frame(): Frame? {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return null
        val size = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                val b = wm.maximumWindowMetrics.bounds
                if (b.width() > 0 && b.height() > 0) b.width() to b.height() else null
            } else null
        }.getOrNull() ?: runCatching {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            if (dm.widthPixels > 0 && dm.heightPixels > 0) dm.widthPixels to dm.heightPixels else null
        }.getOrNull() ?: runCatching {
            val r = Rect()
            rootInActiveWindow?.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) r.width() to r.height() else null
        }.getOrNull() ?: return null
        val rotation = runCatching {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.rotation
        }.getOrDefault(0)
        return Frame(size.first, size.second, rotation)
    }

    companion object {
        @Volatile
        var instance: AutoClickService? = null
            private set

        @Volatile
        private var serviceInfo: AccessibilityServiceInfo? = null

        /** 当前引擎实例是否有效（服务已连接）。 */
        fun live(): AutoClickService? = instance

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            return try {
                val expected = ComponentName(context, AutoClickService::class.java).flattenToString()
                val raw = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ) ?: return false
                raw.split(':').any { it.equals(expected, ignoreCase = true) }
            } catch (e: Exception) {
                false
            }
        }
    }
}

/** 屏幕帧信息。 */
data class Frame(val width: Int, val height: Int, val rotation: Int)

/** 节点 bounds → 中心点工具。 */
fun AccessibilityNodeInfo.centerInScreen(): Pair<Int, Int> {
    val r = Rect().also { getBoundsInScreen(it) }
    return (r.left + r.right) / 2 to (r.top + r.bottom) / 2
}
