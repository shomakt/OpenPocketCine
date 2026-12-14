package com.opencapture.openpocketcine.multiview

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * sony-build: keeps Multiview's camera links alive while the app is in the background.
 *
 * Without it the phone freezes the app a few seconds after it leaves the screen: the Sony bodies
 * close their PTP/IP session and the Pockets' pictures stall, so every return meant a reconnect.
 * While Multiview is open this foreground service holds the process, a Wi-Fi lock (no Wi-Fi power
 * save while streaming) and a CPU lock. Closing Multiview stops it.
 */
@android.annotation.SuppressLint("WakelockTimeout")
class MultiviewKeepAlive : Service() {
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = notification()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(ID, notification)
            }
        }.onFailure {
            multiviewLog("multiview: keep-alive refused ${it.javaClass.simpleName} ${it.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (wifiLock == null) {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = runCatching { wifi.createWifiLock(mode, "PocketCine:multiview").apply { setReferenceCounted(false); acquire() } }.getOrNull()
            // Low latency applies only with the screen on in front; high-perf covers the background.
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) runCatching {
                highPerf = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PocketCine:multiview-bg")
                    .apply { setReferenceCounted(false); acquire() }
            }
        }
        if (cpuLock == null) {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            cpuLock = runCatching { power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketCine:multiview").apply { setReferenceCounted(false); acquire() } }.getOrNull()
        }
        multiviewLog("multiview: keep-alive on wifiLock=${wifiLock?.isHeld} cpuLock=${cpuLock?.isHeld}")
        return START_NOT_STICKY
    }

    private var highPerf: WifiManager.WifiLock? = null

    override fun onDestroy() {
        runCatching { wifiLock?.release() }
        runCatching { highPerf?.release() }
        runCatching { cpuLock?.release() }
        wifiLock = null
        highPerf = null
        cpuLock = null
        multiviewLog("multiview: keep-alive off")
        super.onDestroy()
    }

    private fun notification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Multiview", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Keeps the cameras connected while Multiview is open"
                    setShowBadge(false)
                },
            )
        }
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(applicationInfo.icon)
            .setContentTitle("Multiview")
            .setContentText("Cameras stay connected")
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val ID = 4711
        private const val CHANNEL = "multiview-keepalive"

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, MultiviewKeepAlive::class.java)) }
                .onFailure { multiviewLog("multiview: keep-alive start failed ${it.javaClass.simpleName} ${it.message}") }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, MultiviewKeepAlive::class.java)) }
        }
    }
}
