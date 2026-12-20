package com.yuan.appmdm.guard

import android.Manifest
import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import java.util.UUID

const val DEFAULT_LOCK_SCREEN_INFO = "当前设备受监管"

data class RemoteSyncConfig(
    val pollIntervalSec: Int = 30,
    val reportIntervalMin: Int = 15,
    val historyRetentionDays: Int = 30,
    val showIcon: Boolean = true,
    val allowUninstall: Boolean = false,
    val allowDeviceAppUninstall: Boolean = true,
    val lockScreenInfo: String = DEFAULT_LOCK_SCREEN_INFO,
    val forceLocateSeq: Int = 0,
    val locateCompletedSeq: Int = -1,
    val latestVersionCode: Int = 1,
    val latestVersionName: String = "1.0.0",
    val apkDownloadUrl: String = "",
    val updateNote: String = "",
    val fenceExpiresAt: Long = 0,
    val serverTime: Long = 0,
    val screenRequestId: String = ""
)

class GuardConfig(private val context: Context) {
    // 兼容 Direct Boot 锁屏前存储，避免重启未解锁时读不到配置
    private val storageContext: Context = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        context.createDeviceProtectedStorageContext()
    } else {
        context
    }

    private val prefs: SharedPreferences =
        storageContext.getSharedPreferences("yuan_guard_prefs", Context.MODE_PRIVATE)
    private val dpm: DevicePolicyManager =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val adminComponent = ComponentName(context, YuanDeviceAdminReceiver::class.java)

    val deviceId: String
        @SuppressLint("HardwareIds")
        get() {
            val saved = prefs.getString("device_id", null)
            if (!saved.isNullOrBlank()) return saved
            val androidId = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            }.getOrNull().orEmpty()
            val generated = if (androidId.isNotBlank() && androidId != "9774d56d682e549c") {
                "and_$androidId"
            } else {
                "dev_${UUID.randomUUID().toString().replace("-", "").take(16)}"
            }
            prefs.edit().putString("device_id", generated).apply()
            return generated
        }

    val deviceName: String
        get() = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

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

    var allowUninstall: Boolean
        get() = prefs.getBoolean("allow_uninstall", false)
        set(value) = prefs.edit().putBoolean("allow_uninstall", value).apply()

    var allowDeviceAppUninstall: Boolean
        get() = prefs.getBoolean("allow_device_app_uninstall", true)
        private set(value) = prefs.edit().putBoolean("allow_device_app_uninstall", value).apply()

    var lockScreenInfo: String
        get() = prefs.getString("lock_screen_info", null)?.takeUnless { it.isBlank() } ?: DEFAULT_LOCK_SCREEN_INFO
        private set(value) = prefs.edit().putString("lock_screen_info", value).apply()

    var lastHandledLocateSeq: Int
        get() = prefs.getInt("last_handled_locate_seq", 0)
        set(value) = prefs.edit().putInt("last_handled_locate_seq", value).apply()

    var lastAutoReportAt: Long
        get() = prefs.getLong("last_auto_report_at", 0L)
        set(value) = prefs.edit().putLong("last_auto_report_at", value).apply()

    var lastLocationSummary: String
        get() = prefs.getString("last_location_summary", "尚未上报").orEmpty()
        set(value) = prefs.edit().putString("last_location_summary", value).apply()

    fun isDeviceOwner(): Boolean = try {
        dpm.isDeviceOwnerApp(context.packageName)
    } catch (_: RuntimeException) {
        false
    }

    fun applyDeviceOwnerPolicies() {
        if (!isDeviceOwner()) return

        // 1. 静默授予全部定位与后台定位权限
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            permissions.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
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

        // 清除旧版本设置的全局应用管理限制，恢复其他应用的卸载入口。
        runCatching {
            dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_APPS_CONTROL)
        }.onFailure {
            android.util.Log.w("GuardConfig", "清除旧版应用管理限制失败", it)
        }

        // 3. 加入锁定任务白名单并应用卸载限制与锁屏提示文案
        runCatching {
            dpm.setLockTaskPackages(adminComponent, arrayOf(context.packageName))
        }
        applyUninstallPolicy(allowUninstall)
        applyDeviceAppUninstallPolicy(allowDeviceAppUninstall)
        applyLockScreenInfo(lockScreenInfo)
    }

    fun applyDeviceAppUninstallPolicy(allow: Boolean) {
        if (isDeviceOwner() && runCatching {
                if (allow) {
                    dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_UNINSTALL_APPS)
                } else {
                    dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_UNINSTALL_APPS)
                }
            }.onFailure {
                android.util.Log.w("GuardConfig", "应用设备卸载策略失败", it)
            }.isFailure
        ) return
        allowDeviceAppUninstall = allow
    }

    fun applyUninstallPolicy(allow: Boolean) {
        allowUninstall = allow
        if (!isDeviceOwner()) return
        runCatching {
            dpm.setUninstallBlocked(adminComponent, context.packageName, !allow)
        }
    }

    fun applyLockScreenInfo(info: String) {
        val message = info.ifBlank { DEFAULT_LOCK_SCREEN_INFO }
        if (isDeviceOwner() && runCatching {
                dpm.setDeviceOwnerLockScreenInfo(adminComponent, message)
            }.isFailure
        ) return
        lockScreenInfo = message
    }

    fun applyLauncherIconVisibility(visible: Boolean) {
        if (!visible && AppManagement.needsRecoveryAccess(context)) return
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
                runCatching { dpm.setUninstallBlocked(adminComponent, context.packageName, false) }
                runCatching { dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_APPS_CONTROL) }
                runCatching { dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_UNINSTALL_APPS) }
                runCatching { dpm.setDeviceOwnerLockScreenInfo(adminComponent, null) }
                dpm.clearDeviceOwnerApp(context.packageName)
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
