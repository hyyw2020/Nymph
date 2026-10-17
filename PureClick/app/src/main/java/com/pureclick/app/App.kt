package com.pureclick.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(CHANNEL_STATUS, "运行状态", NotificationManager.IMPORTANCE_LOW)
            channel.description = "显示当前脚本执行状态"
            channel.setShowBadge(false)
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_STATUS = "status"
    }
}
