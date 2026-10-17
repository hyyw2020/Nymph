package com.pureclick.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor

class AutoClickService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        engine = GestureEngine(this)
    }

    override fun onUnbind(intent: Intent): Boolean {
        instance = null
        engine = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        engine = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    override fun onInterrupt() {
    }

    suspend fun screenshotBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        var attempt = 0
        while (attempt < 2) {
            val done = CompletableDeferred<Bitmap?>()
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    Executor { it.run() },
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            try {
                                val hardware = screenshot.hardwareBuffer
                                val wrapped = Bitmap.wrapHardwareBuffer(hardware, screenshot.colorSpace)
                                val software = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                                try {
                                    wrapped?.recycle()
                                } catch (e: Exception) {
                                }
                                hardware.close()
                                done.complete(software)
                            } catch (e: Exception) {
                                done.complete(null)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            done.complete(null)
                        }
                    }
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

    companion object {
        @Volatile
        var instance: AutoClickService? = null
            private set

        @Volatile
        var engine: GestureEngine? = null
            private set

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            return try {
                val expected = ComponentName(context, AutoClickService::class.java).flattenToString()
                val raw = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                raw.split(':').any { it.equals(expected, ignoreCase = true) }
            } catch (e: Exception) {
                false
            }
        }
    }
}
