package com.yuan.appmdm.guard

import android.app.Activity
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

class TrackerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null
    private lateinit var guardConfig: GuardConfig
    private lateinit var collector: LocationCollector
    private lateinit var silentUpdater: SilentUpdater
    private val heartbeatWake = Channel<Unit>(Channel.CONFLATED)
    private var inventoryJob: Job? = null
    private var updateJob: Job? = null
    private val manualLocateLock = Mutex()
    @Volatile private var refreshInventory = true
    @Volatile private var fenceUntilElapsed = 0L
    @Volatile private var nextInventoryAt = 0L
    private var nextFenceAt = 0L
    private var screenRequestId = ""
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshInventory = true
            heartbeatWake.trySend(Unit)
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            createNotificationChannel()
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: RuntimeException) {
            SyncHealth(this).serviceError(e)
            stopSelf()
            return
        }
        guardConfig = GuardConfig(this)
        collector = LocationCollector(this)
        silentUpdater = SilentUpdater(this)
        ContextCompat.registerReceiver(
            this, unlockReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        started = true
        SyncHealth(this).serviceEvent("服务已创建")
        try {
            guardConfig.applyDeviceOwnerPolicies()
        } catch (e: RuntimeException) {
            SyncHealth(this).serviceError(e)
        }
        scheduleWatchdogAlarm()
        startHeartbeatLoop()
        serviceScope.launch { pollLocateCommands() }
    }

    private var started = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!started) return START_NOT_STICKY
        if (intent?.getBooleanExtra("inventory", false) == true) refreshInventory = true
        if (intent?.getBooleanExtra("wake", false) == true || refreshInventory) {
            heartbeatWake.trySend(Unit)
        }
        scheduleWatchdogAlarm()
        if (loopJob?.isActive != true) {
            startHeartbeatLoop()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (started) scheduleWatchdogAlarm()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (started) scheduleWatchdogAlarm()
        SyncHealth.running = false
        loopJob?.cancel()
        serviceScope.cancel()
        if (started) {
            SyncHealth(this).serviceEvent("服务已停止")
            unregisterReceiver(unlockReceiver)
        }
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
        val watchSec = if (SystemClock.elapsedRealtime() < fenceUntilElapsed) 30 else guardConfig.pollIntervalSec.coerceAtLeast(60)
        val triggerAt = SystemClock.elapsedRealtime() + watchSec * 1000L
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }
    }

    private fun startHeartbeatLoop() {
        loopJob?.cancel()
        val health = SyncHealth(this)
        SyncHealth.running = true
        loopJob = serviceScope.launch {
            while (isActive) {
                val cycleStarted = SystemClock.elapsedRealtime()
                var retryLocate = false
                var reported = false
                var wakeLock: PowerManager.WakeLock? = null
                try {
                    val power = getSystemService(PowerManager::class.java)
                    wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:heartbeat")
                    wakeLock.acquire(85_000L)
                    val remote = collector.syncConfig(guardConfig)
                    if (remote != null) {
                        guardConfig.pollIntervalSec = remote.pollIntervalSec
                        guardConfig.reportIntervalMin = remote.reportIntervalMin
                        guardConfig.historyRetentionDays = remote.historyRetentionDays

                        val pendingLocate = remote.forceLocateSeq > maxOf(0, remote.locateCompletedSeq) &&
                            (remote.locateCompletedSeq >= 0 || remote.forceLocateSeq > guardConfig.lastHandledLocateSeq)
                        if (pendingLocate) {
                            val result = checkLocateCommand(remote.forceLocateSeq)
                            reported = result == true
                            retryLocate = result == false
                        }

                        if (guardConfig.showIcon != remote.showIcon) {
                            guardConfig.applyLauncherIconVisibility(remote.showIcon)
                        }
                        if (guardConfig.allowUninstall != remote.allowUninstall) {
                            guardConfig.applyUninstallPolicy(remote.allowUninstall)
                        }
                        if (guardConfig.allowDeviceAppUninstall != remote.allowDeviceAppUninstall) {
                            guardConfig.applyDeviceAppUninstallPolicy(remote.allowDeviceAppUninstall)
                        }
                        if (guardConfig.lockScreenInfo != remote.lockScreenInfo) {
                            guardConfig.applyLockScreenInfo(remote.lockScreenInfo)
                        }

                        val fenceMs = (remote.fenceExpiresAt - remote.serverTime).coerceAtLeast(0)
                        val hadFence = fenceUntilElapsed > SystemClock.elapsedRealtime()
                        fenceUntilElapsed = SystemClock.elapsedRealtime() + fenceMs
                        if (!hadFence && fenceMs > 0) scheduleWatchdogAlarm()

                        if (guardConfig.isDeviceOwner()) {
                            if (screenRequestId != remote.screenRequestId) {
                                screenRequestId = remote.screenRequestId
                                ScreenShareService.showRequest(this@TrackerService, screenRequestId)
                            }
                            updateInventory()
                        }

                    }

                    val now = System.currentTimeMillis()
                    val intervalMs = guardConfig.reportIntervalMin * 60_000L
                    val elapsed = SystemClock.elapsedRealtime()
                    val autoDue = guardConfig.lastAutoReportAt == 0L || now - guardConfig.lastAutoReportAt >= intervalMs
                    if (!reported && !retryLocate && autoDue) {
                        reported = collector.reportLocation(guardConfig, "auto")
                        nextFenceAt = elapsed + 30_000L
                    }
                    if (!reported && !retryLocate && !autoDue && elapsed < fenceUntilElapsed && elapsed >= nextFenceAt) {
                        collector.reportLocation(guardConfig, "fence")
                        nextFenceAt = elapsed + 30_000L
                    }
                    if (remote != null && remote.latestVersionCode > BuildConfig.VERSION_CODE &&
                        remote.apkDownloadUrl.startsWith("http") && updateJob?.isActive != true &&
                        getSystemService(android.os.UserManager::class.java).isUserUnlocked
                    ) {
                        updateJob = serviceScope.launch {
                            silentUpdater.downloadAndInstallSilently(remote.apkDownloadUrl, remote.latestVersionCode)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    health.serviceError(e)
                } finally {
                    wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
                }
                val wakeIn = when {
                    retryLocate -> 10_000L
                    SystemClock.elapsedRealtime() < fenceUntilElapsed -> {
                        val period = minOf(guardConfig.pollIntervalSec * 1000L, 30_000L)
                        (cycleStarted + period - SystemClock.elapsedRealtime()).coerceAtLeast(1_000L)
                    }
                    else -> guardConfig.pollIntervalSec * 1000L
                }
                withTimeoutOrNull(wakeIn) { heartbeatWake.receive() }
            }
        }.also { job ->
            job.invokeOnCompletion { if (loopJob === job) SyncHealth.running = false }
        }
    }

    private suspend fun checkLocateCommand(heartbeatSeq: Int = 0): Boolean? {
        if (!manualLocateLock.tryLock()) return null
        try {
            val seq = collector.pollLocate(guardConfig) ?: heartbeatSeq.takeIf { it > 0 } ?: return false
            if (seq == 0) return null
            val power = getSystemService(PowerManager::class.java)
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:manual-locate")
            lock.acquire(65_000L)
            try {
                return collector.reportLocation(guardConfig, "manual", seq).also { ok ->
                    if (ok) guardConfig.lastHandledLocateSeq = seq
                }
            } finally {
                if (lock.isHeld) runCatching { lock.release() }
            }
        } finally {
            manualLocateLock.unlock()
        }
    }

    private suspend fun pollLocateCommands() {
        while (serviceScope.isActive) {
            val retry = try {
                checkLocateCommand() == false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("TrackerService", "定位指令检查失败", e)
                true
            }
            delay(if (retry) 15_000L else 5_000L)
        }
    }

    private fun updateInventory() {
        val now = SystemClock.elapsedRealtime()
        if (inventoryJob?.isActive == true || (!refreshInventory && now < nextInventoryAt)) return
        refreshInventory = false
        nextInventoryAt = now + 60_000L
        inventoryJob = serviceScope.launch {
            try {
                val snapshot = DeviceInventory(this@TrackerService).snapshot() ?: return@launch
                if (collector.postDevice(guardConfig, "device_inventory", snapshot) != null) {
                    nextInventoryAt = SystemClock.elapsedRealtime() + 5 * 60_000L
                    val apps = AppManagement(this@TrackerService)
                    apps.onInventoryUploaded()
                    if (apps.enabled && serviceScope.isActive && getSystemService(NotificationManager::class.java).areNotificationsEnabled())
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(apps.pending))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("TrackerService", "应用列表同步失败 · " + e.javaClass.simpleName)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Yuan 定位与设备管理",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(pending: Boolean = false): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_yuan_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(if (pending) "定位与设备管理运行中，有应用请求待确认" else "定位与设备管理运行中，点按查看同步状态")
            .setContentIntent(PendingIntent.getActivity(this, 1001, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "yuan_guard_sync_channel"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context, wake: Boolean = false, refreshInventory: Boolean = false): Boolean {
            if (context !is Activity && Build.VERSION.SDK_INT >= 28 &&
                context.getSystemService(ActivityManager::class.java).isBackgroundRestricted) {
                SyncHealth(context).serviceEvent("系统限制后台启动")
                return false
            }
            if (!SyncHealth.hasLocation(context)) {
                SyncHealth(context).serviceEvent("缺少定位权限，服务未启动")
                return false
            }
            val intent = Intent(context, TrackerService::class.java)
                .putExtra("wake", wake).putExtra("inventory", refreshInventory)
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: RuntimeException) {
                SyncHealth(context).serviceError(e)
                false
            }
        }
    }
}
