package com.yuan.appmdm.guard

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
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
    private var loopJob: Job? = null
    private lateinit var guardConfig: GuardConfig
    private lateinit var collector: LocationCollector
    private lateinit var silentUpdater: SilentUpdater

    override fun onCreate() {
        super.onCreate()
        guardConfig = GuardConfig(this)
        collector = LocationCollector(this)
        silentUpdater = SilentUpdater(this)
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        guardConfig.applyDeviceOwnerPolicies()
        scheduleWatchdogAlarm()
        startHeartbeatLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (loopJob?.isActive != true) {
            startHeartbeatLoop()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        scheduleWatchdogAlarm()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scheduleWatchdogAlarm()
        loopJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleWatchdogAlarm() {
        val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(this, GuardReceiver::class.java).apply {
            action = "${packageName}.ACTION_WATCHDOG"
        }
        val pi = PendingIntent.getBroadcast(
            this,
            3001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val triggerAt = SystemClock.elapsedRealtime() + 60_000L
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }
    }

    private fun startHeartbeatLoop() {
        loopJob?.cancel()
        loopJob = serviceScope.launch {
            while (isActive) {
                runCatching {
                    val remote = collector.syncConfig(guardConfig)
                    if (remote != null) {
                        guardConfig.pollIntervalSec = remote.pollIntervalSec
                        guardConfig.reportIntervalMin = remote.reportIntervalMin
                        guardConfig.historyRetentionDays = remote.historyRetentionDays

                        if (guardConfig.showIcon != remote.showIcon) {
                            guardConfig.applyLauncherIconVisibility(remote.showIcon)
                        }
                        if (guardConfig.allowUninstall != remote.allowUninstall) {
                            guardConfig.applyUninstallPolicy(remote.allowUninstall)
                        }
                        if (guardConfig.lockScreenInfo != remote.lockScreenInfo) {
                            guardConfig.applyLockScreenInfo(remote.lockScreenInfo)
                        }

                        if (remote.forceLocateSeq > guardConfig.lastHandledLocateSeq) {
                            guardConfig.lastHandledLocateSeq = remote.forceLocateSeq
                            collector.reportLocation(guardConfig, "manual")
                        }

                        if (remote.latestVersionCode > BuildConfig.VERSION_CODE &&
                            remote.apkDownloadUrl.startsWith("http")
                        ) {
                            silentUpdater.downloadAndInstallSilently(
                                remote.apkDownloadUrl,
                                remote.latestVersionCode
                            )
                        }
                    }

                    val now = System.currentTimeMillis()
                    val intervalMs = guardConfig.reportIntervalMin * 60_000L
                    if (guardConfig.lastAutoReportAt == 0L || now - guardConfig.lastAutoReportAt >= intervalMs) {
                        collector.reportLocation(guardConfig, "auto")
                    }
                }
                delay(guardConfig.pollIntervalSec * 1000L)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "系统同步服务",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_yuan_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("系统后台同步运行中")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "yuan_guard_sync_channel"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, TrackerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }
    }
}