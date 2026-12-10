package com.yuan.appmdm.guard

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class BatterySnapshot(
    val level: Int,
    val isCharging: Boolean
)

data class CollectedLocation(
    val lat: Double,
    val lng: Double,
    val accuracy: Double,
    val provider: String,
    val elapsedRealtimeNanos: Long
)

class LocationCollector(private val context: Context) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    fun readBattery(): BatterySnapshot {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else 0
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return BatterySnapshot(pct, charging)
    }

    @SuppressLint("MissingPermission")
    private suspend fun collectBestLocation(maxCacheAgeMs: Long, timeoutMs: Long = 12_000L): CollectedLocation? =
        withContext(Dispatchers.Main) {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return@withContext null
            val providers = buildList {
                add(LocationManager.GPS_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
                if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            }
            var best: CollectedLocation? = null

            val fresh = withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    var settled = false

                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            if (settled) return
                            val fix = CollectedLocation(
                                lat = location.latitude,
                                lng = location.longitude,
                                accuracy = location.accuracy.toDouble(),
                                provider = location.provider ?: "fused",
                                elapsedRealtimeNanos = location.elapsedRealtimeNanos
                            )
                            if (fixAgeMs(fix.elapsedRealtimeNanos) > 30_000L) return
                            val previous = best
                            if (previous == null || fix.accuracy in 0.1..<previous.accuracy || previous.accuracy <= 0) {
                                best = fix
                            }
                            if (fix.accuracy !in 0.1..40.0) return
                            settled = true
                            runCatching { lm.removeUpdates(this) }
                            if (cont.isActive) cont.resume(fix)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                        override fun onProviderEnabled(provider: String) {}
                        override fun onProviderDisabled(provider: String) {}
                    }

                    var registered = false
                    for (p in providers) {
                        runCatching {
                            if (lm.isProviderEnabled(p)) {
                                lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper())
                                registered = true
                            }
                        }
                    }

                    cont.invokeOnCancellation {
                        Handler(Looper.getMainLooper()).post { runCatching { lm.removeUpdates(listener) } }
                    }
                    if (!registered && cont.isActive) cont.resume(null)
                }
            }

            if (fresh != null) return@withContext fresh
            best?.let { return@withContext it }

            val lastKnown = providers
                .mapNotNull { provider -> runCatching { lm.getLastKnownLocation(provider) }.getOrNull() }
                .filter { fixAgeMs(it.elapsedRealtimeNanos) <= maxCacheAgeMs }
                .maxByOrNull { it.elapsedRealtimeNanos }

            lastKnown?.let {
                CollectedLocation(
                    lat = it.latitude,
                    lng = it.longitude,
                    accuracy = it.accuracy.toDouble(),
                    provider = "${it.provider ?: "last"}_cache",
                    elapsedRealtimeNanos = it.elapsedRealtimeNanos
                )
            }
        }

    private fun fixAgeMs(elapsedRealtimeNanos: Long): Long =
        ((SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos) / 1_000_000L).coerceAtLeast(0)

    suspend fun postDevice(config: GuardConfig, action: String, payload: JSONObject): JSONObject? {
        val url = config.apiUrl.toHttpUrlOrNull()?.newBuilder()?.setQueryParameter("action", action)?.build()
            ?: return null
        if (config.deviceSecret.isBlank() || (action == "device_screen" && !url.isHttps)) return null
        payload.put("device_id", config.deviceId)
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addHeader("X-Device-Secret", config.deviceSecret)
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            if (!it.isSuccessful) return@use null
                            val root = JSONObject(it.body?.string().orEmpty())
                            val json = if (root.has("statusCode")) JSONObject(root.getString("body")) else root
                            json.takeIf { it.optBoolean("ok") }
                        }
                    }.getOrNull()
                    continuation.resume(result)
                }
            })
        }
    }

    suspend fun syncConfig(config: GuardConfig): RemoteSyncConfig? {
        val battery = readBattery()
        val d = postDevice(config, "device_sync", JSONObject().apply {
            put("device_name", config.deviceName)
            put("protocol_version", 2)
            put("app_version_code", BuildConfig.VERSION_CODE)
            put("app_version_name", BuildConfig.VERSION_NAME)
            put("battery", battery.level)
            put("is_charging", battery.isCharging)
        })?.optJSONObject("data") ?: return null
        return RemoteSyncConfig(
            pollIntervalSec = d.optInt("poll_interval_sec", config.pollIntervalSec).coerceIn(5, 3600),
            reportIntervalMin = d.optInt("report_interval_min", config.reportIntervalMin).coerceIn(1, 1440),
            historyRetentionDays = d.optInt("history_retention_days", config.historyRetentionDays).coerceIn(1, 90),
            showIcon = d.optBoolean("show_icon", config.showIcon),
            allowUninstall = d.optBoolean("allow_uninstall", config.allowUninstall),
            allowDeviceAppUninstall = d.optBoolean("allow_device_app_uninstall", config.allowDeviceAppUninstall),
            lockScreenInfo = d.optString("lock_screen_info").ifBlank { DEFAULT_LOCK_SCREEN_INFO },
            forceLocateSeq = d.optInt("force_locate_seq", 0),
            locateCompletedSeq = d.optInt("locate_completed_seq", -1),
            latestVersionCode = d.optInt("latest_version_code", BuildConfig.VERSION_CODE),
            latestVersionName = d.optString("latest_version_name", BuildConfig.VERSION_NAME),
            apkDownloadUrl = d.optString("apk_download_url", ""),
            updateNote = d.optString("update_note", ""),
            fenceExpiresAt = d.optLong("fence_expires_at"),
            serverTime = d.optLong("server_time"),
            screenRequestId = d.optString("screen_request_id")
        )
    }

    suspend fun pollLocate(config: GuardConfig): Int? =
        postDevice(config, "device_locate_poll", JSONObject())?.optJSONObject("data")?.optInt("seq")

    suspend fun reportLocation(config: GuardConfig, triggerType: String, locateSeq: Int = 0): Boolean {
        if (config.apiUrl.isBlank() || config.deviceSecret.isBlank()) return false
        val maxAge = when {
            triggerType == "fence" -> 30_000L
            locateSeq > 0 -> 120_000L
            else -> 300_000L
        }
        val loc = collectBestLocation(maxAge, if (locateSeq > 0) 35_000L else 12_000L)
        if (loc == null || fixAgeMs(loc.elapsedRealtimeNanos) > maxAge) {
            if (locateSeq <= 0) return false
            return postDevice(config, "device_locate_unavailable", JSONObject().put("locate_seq", locateSeq)) != null
        }
        val age = fixAgeMs(loc.elapsedRealtimeNanos)
        val bat = readBattery()
        val nowMs = System.currentTimeMillis()

        val payload = JSONObject().apply {
            put("device_id", config.deviceId)
            put("device_name", config.deviceName)
            put("lat", loc.lat)
            put("lng", loc.lng)
            put("accuracy", loc.accuracy)
            put("provider", loc.provider)
            put("battery", bat.level)
            put("is_charging", bat.isCharging)
            put("app_version_code", BuildConfig.VERSION_CODE)
            put("app_version_name", BuildConfig.VERSION_NAME)
            put("trigger_type", triggerType)
            put("timestamp", nowMs - age)
            put("fix_age_ms", age)
            put("locate_seq", locateSeq)
        }
        val ok = postDevice(config, "device_report", payload) != null

        if (ok) {
            if (triggerType == "auto") {
                config.lastAutoReportAt = nowMs
            }
            config.lastLocationSummary = String.format(
                Locale.US,
                "%.6f, %.6f (±%.0fm) · 电量 %d%%%s",
                loc.lat,
                loc.lng,
                loc.accuracy,
                bat.level,
                if (bat.isCharging) " 充电中" else ""
            )
        }
        return ok
    }
}
