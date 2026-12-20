package com.yuan.appmdm.guard

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Process
import android.os.UserManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

class DeviceInventory(private val context: Context) {
    fun hasUsageAccess(): Boolean = try {
        val appOps = context.getSystemService(AppOpsManager::class.java)
        appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
        ) == AppOpsManager.MODE_ALLOWED
    } catch (_: RuntimeException) {
        false
    }

    @Suppress("DEPRECATION")
    fun snapshot(): JSONObject? {
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) return null

        val now = System.currentTimeMillis()
        val since = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val usage = if (hasUsageAccess()) runCatching {
            context.getSystemService(UsageStatsManager::class.java).queryAndAggregateUsageStats(since, now)
        }.getOrNull() else null

        val pm = context.packageManager
        val apps = JSONArray()
        for (pkg in pm.getInstalledPackages(0).take(2000)) {
            val app = pkg.applicationInfo ?: continue
            apps.put(JSONObject().apply {
                put("package_name", pkg.packageName)
                put("label", runCatching { pm.getApplicationLabel(app).toString() }.getOrDefault(pkg.packageName))
                put("version_name", pkg.versionName.orEmpty())
                put("system", app.flags and ApplicationInfo.FLAG_SYSTEM != 0)
                put("foreground_ms", usage?.get(pkg.packageName)?.totalTimeInForeground ?: 0L)
            })
        }
        return JSONObject().apply {
            put("apps", apps)
            put("usage_allowed", usage != null)
            put("usage_since", since)
        }
    }
}
