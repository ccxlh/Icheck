package caileinet.check

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Logger.init(this)
        WirelessAdb.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        // 监控常驻通知：低重要性，不发声
        nm.createNotificationChannel(
            NotificationChannel(MonitorService.CHANNEL, "应用监控", NotificationManager.IMPORTANCE_LOW)
        )
        // 配对通知：高重要性，确保下拉可见
        nm.createNotificationChannel(
            NotificationChannel(AdbPairingService.CHANNEL, "无线调试配对", NotificationManager.IMPORTANCE_HIGH)
        )
    }
}