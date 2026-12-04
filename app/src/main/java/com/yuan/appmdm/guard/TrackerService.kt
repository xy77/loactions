package com.yuan.appmdm.guard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class TrackerService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var heartbeatJob: Job? = null
    private var locationLoopJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannelAndForeground()
        val config = GuardConfig(this)
        config.applyDeviceOwnerPolicies()
        startLoops(config)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannelAndForeground()
        val config = GuardConfig(this)
        config.applyDeviceOwnerPolicies()
        if (intent?.getBooleanExtra(EXTRA_FORCE_NOW, false) == true) {
            serviceScope.launch {
                LocationCollector(this@TrackerService).reportLocation(config, "manual")
            }
        }
        return START_STICKY
    }

    private fun startLoops(config: GuardConfig) {
        val collector = LocationCollector(this)
        val updater = SilentUpdater(this)

        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                val remote = collector.syncConfig(config)
                if (remote != null) {
                    config.pollIntervalSec = remote.pollIntervalSec
                    config.reportIntervalMin = remote.reportIntervalMin
                    config.historyRetentionDays = remote.historyRetentionDays
                    config.applyLauncherIconVisibility(remote.showIcon)

                    if (remote.forceLocateSeq > config.lastHandledLocateSeq) {
                        config.lastHandledLocateSeq = remote.forceLocateSeq
                        collector.reportLocation(config, "manual")
                    }

                    if (remote.latestVersionCode > BuildConfig.VERSION_CODE && remote.apkDownloadUrl.isNotBlank()) {
                        updater.checkAndInstallIfNeeded(config, remote)
                    }
                }
                delay(config.pollIntervalSec * 1000L)
            }
        }

        locationLoopJob?.cancel()
        locationLoopJob = serviceScope.launch {
            while (isActive) {
                val intervalMs = config.reportIntervalMin * 60_000L
                val elapsed = System.currentTimeMillis() - config.lastAutoReportAt
                if (elapsed >= intervalMs) {
                    collector.reportLocation(config, "auto")
                }
                delay(15_000L)
            }
        }
    }

    private fun ensureChannelAndForeground() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("后台守护运行中")
            .setSmallIcon(R.drawable.ic_yuan_launcher)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        heartbeatJob?.cancel()
        locationLoopJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "yuan_guard_silent_channel"
        private const val NOTIFICATION_ID = 10086
        const val EXTRA_FORCE_NOW = "extra_force_now"

        fun start(context: Context, forceNow: Boolean = false) {
            val intent = Intent(context, TrackerService::class.java).apply {
                putExtra(EXTRA_FORCE_NOW, forceNow)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
