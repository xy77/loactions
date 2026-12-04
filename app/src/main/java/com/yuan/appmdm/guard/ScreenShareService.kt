package com.yuan.appmdm.guard

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

class ScreenShareService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var config: GuardConfig
    private lateinit var api: LocationCollector
    private var shareJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        config = GuardConfig(this)
        api = LocationCollector(this)
        createChannel(this)
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shareJob?.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra("id").orEmpty()
        val result = intent?.getParcelableExtra<Intent>("permission")
        if (shareJob?.isActive == true) return START_NOT_STICKY
        if (id.isBlank() || result == null || !config.isDeviceOwner()) {
            stopSelf()
            return START_NOT_STICKY
        }
        val stop = PendingIntent.getService(
            this, 3010, Intent(this, ScreenShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        startForeground(SHARING_NOTIFICATION, NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_yuan_launcher)
            .setContentTitle("正在向管理后台共享屏幕")
            .setOngoing(true)
            .addAction(0, "停止共享", stop)
            .build())
        getSystemService(NotificationManager::class.java).cancel(REQUEST_NOTIFICATION)
        shareJob = scope.launch { share(id, result) }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private suspend fun share(id: String, permission: Intent) {
        var projection: MediaProjection? = null
        var reader: ImageReader? = null
        var display: VirtualDisplay? = null
        val keyguard = getSystemService(KeyguardManager::class.java)
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                shareJob?.cancel()
            }
        }

        try {
            if (keyguard.isKeyguardLocked || screenRequest(id, "check") != true) return
            projection = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, permission)
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))

            val metrics = DisplayMetrics()
            getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
            val scale = (720.0 / maxOf(metrics.widthPixels, metrics.heightPixels)).coerceAtMost(1.0)
            val width = (metrics.widthPixels * scale).roundToInt().coerceAtLeast(1)
            val height = (metrics.heightPixels * scale).roundToInt().coerceAtLeast(1)
            val images = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader = images
            display = projection.createVirtualDisplay(
                "Yuan 屏幕共享", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, images.surface, null, null
            )

            var failures = 0
            var nextFrameAt = 0L
            var nextSessionCheckAt = 0L
            var capturing = true
            while (scope.isActive && config.isDeviceOwner() && !keyguard.isKeyguardLocked) {
                val now = SystemClock.elapsedRealtime()
                if (now >= nextFrameAt && !capturing) {
                    images.acquireLatestImage()?.close()
                    display?.surface = images.surface
                    capturing = true
                }
                val jpeg = if (capturing) withContext(Dispatchers.Default) { encodeFrame(images) } else null
                if (jpeg != null) {
                    display?.surface = null
                    capturing = false
                    nextFrameAt = SystemClock.elapsedRealtime() + 20_000L
                }
                if (keyguard.isKeyguardLocked) break
                if (jpeg != null || now >= nextSessionCheckAt) {
                    when (screenRequest(id, if (jpeg == null) "check" else "frame", jpeg)) {
                        false -> break
                        true -> failures = 0
                        null -> if (++failures >= 2) break
                    }
                    nextSessionCheckAt = SystemClock.elapsedRealtime() + 5_000L
                }
                delay(if (capturing) 1_000L else 5_000L)
            }
        } catch (e: RuntimeException) {
            android.util.Log.w("ScreenShareService", "屏幕采集结束", e)
        } finally {
            display?.release()
            reader?.close()
            projection?.unregisterCallback(callback)
            projection?.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            withContext(NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(3_000) { screenRequest(id, "end") }
            }
        }
    }

    private fun encodeFrame(reader: ImageReader): String? {
        return reader.acquireLatestImage()?.use { image ->
            val plane = image.planes[0]
            val paddedWidth = plane.rowStride / plane.pixelStride
            val bitmap = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            var cropped: Bitmap? = null
            try {
                bitmap.copyPixelsFromBuffer(plane.buffer)
                cropped = Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
                val bytes = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, 60, bytes)
                Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
            } finally {
                if (cropped !== bitmap) cropped?.recycle()
                bitmap.recycle()
            }
        }
    }

    private suspend fun screenRequest(id: String, op: String, jpeg: String? = null): Boolean? {
        val result = api.postDevice(config, "device_screen", JSONObject().apply {
            put("id", id)
            put("op", op)
            if (jpeg != null) put("jpeg", jpeg)
        })
        return result?.optJSONObject("data")?.optBoolean("active")
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "yuan_screen_share"
        private const val REQUEST_NOTIFICATION = 1010
        private const val SHARING_NOTIFICATION = 1011
        private const val ACTION_STOP = "com.yuan.appmdm.guard.STOP_SCREEN_SHARE"
        const val EXTRA_REQUEST_ID = "com.yuan.appmdm.guard.SCREEN_SHARE_REQUEST_ID"

        fun start(context: Context, id: String, permission: Intent) {
            ContextCompat.startForegroundService(context, Intent(context, ScreenShareService::class.java)
                .putExtra("id", id).putExtra("permission", permission))
        }

        private fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "屏幕共享", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }

        fun showRequest(context: Context, requestId: String) {
            val notifications = context.getSystemService(NotificationManager::class.java)
            if (requestId.isEmpty()) {
                notifications.cancel(REQUEST_NOTIFICATION)
                return
            }
            createChannel(context)
            val openApp = PendingIntent.getActivity(
                context, 3011, Intent(context, MainActivity::class.java).putExtra(EXTRA_REQUEST_ID, requestId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            notifications.notify(REQUEST_NOTIFICATION, NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_yuan_launcher)
                .setContentTitle("管理后台请求屏幕共享")
                .setContentText("轻触打开 Android 屏幕共享授权")
                .setContentIntent(openApp)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .build())
        }
    }
}
