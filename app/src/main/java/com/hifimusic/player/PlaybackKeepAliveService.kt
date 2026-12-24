package com.hifimusic.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.net.wifi.WifiManager

/** Keeps the app process and local HTTP audio server alive while the display is off. */
class PlaybackKeepAliveService : Service() {
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { releaseLocks(); stopForeground(true); stopSelf(); return START_NOT_STICKY }
            else -> {
                startForeground(NOTIFICATION_ID, notification())
                acquireLocks()
            }
        }
        return START_STICKY
    }

    private fun acquireLocks() {
        if (cpuLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HiFiMusic:PlaybackCpu").apply { setReferenceCounted(false); acquire() }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "HiFiMusic:PlaybackWifi").apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLocks() {
        try { if (cpuLock?.isHeld == true) cpuLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        cpuLock = null; wifiLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "音乐后台播放", NotificationManager.IMPORTANCE_LOW).apply {
                description = "保持 HiFi Music 与局域网音箱的连接"
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("HiFi Music 正在播放")
            .setContentText("正在通过局域网向 DLNA 音箱传输音乐")
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() { releaseLocks(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.hifimusic.player.action.START_PLAYBACK"
        const val ACTION_STOP = "com.hifimusic.player.action.STOP_PLAYBACK"
        private const val CHANNEL_ID = "hifi_playback"
        private const val NOTIFICATION_ID = 4107
    }
}
