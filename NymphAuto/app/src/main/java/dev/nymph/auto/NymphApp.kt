package dev.nymph.auto

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import dev.nymph.auto.log.LogStore

class NymphApp : Application() {

    override fun onCreate() {
        super.onCreate()
        LogStore.init(this) // 日志文件持久化（无网络，仅本机）
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_STATUS,
                "运行状态",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "显示当前脚本执行状态"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_STATUS = "status"
    }
}
