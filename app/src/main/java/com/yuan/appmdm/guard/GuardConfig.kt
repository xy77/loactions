package com.yuan.appmdm.guard

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager

data class RemoteSyncConfig(
    val pollIntervalSec: Int = 30,
    val reportIntervalMin: Int = 15,
    val historyRetentionDays: Int = 30,
    val showIcon: Boolean = true,
    val forceLocateSeq: Int = 0,
    val latestVersionCode: Int = 1,
    val latestVersionName: String = "1.0.0",
    val apkDownloadUrl: String = "",
    val updateNote: String = ""
)

class GuardConfig(private val context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("yuan_guard_prefs", Context.MODE_PRIVATE)
    private val dpm: DevicePolicyManager =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val adminComponent = ComponentName(context, YuanDeviceAdminReceiver::class.java)

    var apiUrl: String
        get() = prefs.getString("api_url", BuildConfig.DEFAULT_API_URL)?.trim().orEmpty()
        set(value) = prefs.edit().putString("api_url", value.trim()).apply()

    var deviceSecret: String
        get() = prefs.getString("device_secret", BuildConfig.DEFAULT_DEVICE_SECRET)?.trim().orEmpty()
        set(value) = prefs.edit().putString("device_secret", value.trim()).apply()

    var pollIntervalSec: Int
        get() = prefs.getInt("poll_interval_sec", 30).coerceIn(5, 3600)
        set(value) = prefs.edit().putInt("poll_interval_sec", value.coerceIn(5, 3600)).apply()

    var reportIntervalMin: Int
        get() = prefs.getInt("report_interval_min", 15).coerceIn(1, 1440)
        set(value) = prefs.edit().putInt("report_interval_min", value.coerceIn(1, 1440)).apply()

    var historyRetentionDays: Int
        get() = prefs.getInt("history_retention_days", 30).coerceIn(1, 90)
        set(value) = prefs.edit().putInt("history_retention_days", value.coerceIn(1, 90)).apply()

    var showIcon: Boolean
        get() = prefs.getBoolean("show_icon", true)
        set(value) = prefs.edit().putBoolean("show_icon", value).apply()

    var lastHandledLocateSeq: Int
        get() = prefs.getInt("last_handled_locate_seq", 0)
        set(value) = prefs.edit().putInt("last_handled_locate_seq", value).apply()

    var lastAutoReportAt: Long
        get() = prefs.getLong("last_auto_report_at", 0L)
        set(value) = prefs.edit().putLong("last_auto_report_at", value).apply()

    var lastLocationSummary: String
        get() = prefs.getString("last_location_summary", "尚未上报").orEmpty()
        set(value) = prefs.edit().putString("last_location_summary", value).apply()

    fun isDeviceOwner(): Boolean {
        return dpm.isDeviceOwnerApp(context.packageName)
    }

    fun applyDeviceOwnerPolicies() {
        if (!isDeviceOwner()) return
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            permissions.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        for (perm in permissions) {
            runCatching {
                dpm.setPermissionGrantState(
                    adminComponent,
                    context.packageName,
                    perm,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            }
        }
        runCatching {
            dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_OUTGOING_CALLS)
        }
    }

    fun applyLauncherIconVisibility(visible: Boolean) {
        showIcon = visible
        val aliasName = ComponentName(context, "${context.packageName}.LauncherAlias")
        val targetState = if (visible) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        val currentState = context.packageManager.getComponentEnabledSetting(aliasName)
        if (currentState != targetState) {
            context.packageManager.setComponentEnabledSetting(
                aliasName,
                targetState,
                PackageManager.DONT_KILL_APP
            )
        }
    }

    fun releaseDeviceOwnerAndRestoreIcon(): Boolean {
        return try {
            applyLauncherIconVisibility(true)
            if (isDeviceOwner()) {
                dpm.clearDeviceOwnerApp(context.packageName)
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}