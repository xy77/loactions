package com.yuan.appmdm.guard

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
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
    val provider: String
)

class LocationCollector(private val context: Context) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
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
    suspend fun collectBestLocation(timeoutMs: Long = 12_000L): CollectedLocation? =
        withContext(Dispatchers.Main) {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return@withContext null

            val fresh = withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    val mainHandler = Handler(Looper.getMainLooper())
                    var settled = false

                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            if (settled) return
                            settled = true
                            mainHandler.removeCallbacksAndMessages(null)
                            runCatching { lm.removeUpdates(this) }
                            if (cont.isActive) {
                                cont.resume(
                                    CollectedLocation(
                                        lat = location.latitude,
                                        lng = location.longitude,
                                        accuracy = location.accuracy.toDouble(),
                                        provider = location.provider ?: "fused"
                                    )
                                )
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                        override fun onProviderEnabled(provider: String) {}
                        override fun onProviderDisabled(provider: String) {}
                    }

                    val providers = listOfNotNull(
                        LocationManager.GPS_PROVIDER.takeIf { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) },
                        LocationManager.NETWORK_PROVIDER.takeIf { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
                    )

                    if (providers.isEmpty()) {
                        if (cont.isActive) cont.resume(null)
                        return@suspendCancellableCoroutine
                    }

                    for (p in providers) {
                        runCatching {
                            lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper())
                        }
                    }

                    cont.invokeOnCancellation {
                        mainHandler.removeCallbacksAndMessages(null)
                        runCatching { lm.removeUpdates(listener) }
                    }
                }
            }

            if (fresh != null) return@withContext fresh

            val lastKnown = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .mapNotNull { provider -> runCatching { lm.getLastKnownLocation(provider) }.getOrNull() }
                .maxByOrNull { it.time }

            lastKnown?.let {
                CollectedLocation(
                    lat = it.latitude,
                    lng = it.longitude,
                    accuracy = it.accuracy.toDouble(),
                    provider = "${it.provider ?: "last"}_cache"
                )
            }
        }

    suspend fun syncConfig(config: GuardConfig): RemoteSyncConfig? = withContext(Dispatchers.IO) {
        val baseUrl = config.apiUrl
        val secret = config.deviceSecret
        if (baseUrl.isBlank() || secret.isBlank()) return@withContext null

        val sep = if (baseUrl.contains("?")) "&" else "?"
        val encodedId = URLEncoder.encode(config.deviceId, "UTF-8")
        val encodedName = URLEncoder.encode(config.deviceName, "UTF-8")
        val url = "${baseUrl}${sep}action=device_sync&device_id=$encodedId&device_name=$encodedName"
        val request = Request.Builder()
            .url(url)
            .get()
            .addHeader("X-Device-Secret", secret)
            .build()

        runCatching {
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bodyStr = resp.body?.string().orEmpty()
                val root = JSONObject(bodyStr)
                if (!root.optBoolean("ok", false)) return@use null
                val d = root.optJSONObject("data") ?: return@use null
                RemoteSyncConfig(
                    pollIntervalSec = d.optInt("poll_interval_sec", config.pollIntervalSec).coerceIn(5, 3600),
                    reportIntervalMin = d.optInt("report_interval_min", config.reportIntervalMin).coerceIn(1, 1440),
                    historyRetentionDays = d.optInt("history_retention_days", config.historyRetentionDays).coerceIn(1, 90),
                    showIcon = d.optBoolean("show_icon", config.showIcon),
                    allowUninstall = d.optBoolean("allow_uninstall", config.allowUninstall),
                    lockScreenInfo = d.optString("lock_screen_info", ""),
                    forceLocateSeq = d.optInt("force_locate_seq", 0),
                    latestVersionCode = d.optInt("latest_version_code", BuildConfig.VERSION_CODE),
                    latestVersionName = d.optString("latest_version_name", BuildConfig.VERSION_NAME),
                    apkDownloadUrl = d.optString("apk_download_url", ""),
                    updateNote = d.optString("update_note", "")
                )
            }
        }.getOrNull()
    }

    suspend fun reportLocation(config: GuardConfig, triggerType: String): Boolean = withContext(Dispatchers.IO) {
        val baseUrl = config.apiUrl
        val secret = config.deviceSecret
        if (baseUrl.isBlank() || secret.isBlank()) return@withContext false

        val loc = collectBestLocation() ?: return@withContext false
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
            put("trigger_type", triggerType)
            put("timestamp", nowMs)
        }

        val sep = if (baseUrl.contains("?")) "&" else "?"
        val url = "${baseUrl}${sep}action=device_report"
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url(url)
            .post(body)
            .addHeader("X-Device-Secret", secret)
            .build()

        val ok = runCatching {
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val resJson = JSONObject(resp.body?.string().orEmpty())
                resJson.optBoolean("ok", false)
            }
        }.getOrDefault(false)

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
        ok
    }
}