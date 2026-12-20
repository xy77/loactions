package com.yuan.appmdm.guard

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Local only. Never persist request/response bodies, credentials, coordinates or exception text. */
class SyncHealth(private val context: Context) {
    private val store = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("sync_health", Context.MODE_PRIVATE)

    fun attempt() = store.edit().putLong("attempt", System.currentTimeMillis()).apply()

    fun success(period: Int) {
        val now = System.currentTimeMillis()
        val previous = store.getLong("success", 0)
        val change = store.edit().putLong("success", now).putInt("failures", 0)
        if (previous > 0 && now - previous > maxOf(120, period * 3) * 1000L) {
            change.putLong("gapStart", previous).putLong("gapEnd", now)
        }
        change.apply()
    }

    fun failure(reason: String) = store.edit().putString("reason", reason)
        .putLong("failure", System.currentTimeMillis())
        .putInt("failures", store.getInt("failures", 0) + 1).apply()

    fun serviceError(e: Exception) = failure("服务 · " + e.javaClass.simpleName)

    private fun time(t: Long) = if (t == 0L) "暂无" else
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date(t))

    fun summary(): String = try {
        readSummary()
    } catch (e: RuntimeException) {
        "系统状态暂不可用 · ${e.javaClass.simpleName}"
    }

    private fun readSummary(): String = buildString {
        val power = context.getSystemService(PowerManager::class.java)
        val net = context.getSystemService(ConnectivityManager::class.java)
        val am = context.getSystemService(ActivityManager::class.java)
        val validated = net.activeNetwork?.let { net.getNetworkCapabilities(it) }
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val restricted = Build.VERSION.SDK_INT >= 28 && am.isBackgroundRestricted
        val notifications = context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        append("心跳任务：${if (running) "运行中" else "未运行"} · 连续失败 ${store.getInt("failures", 0)} 次\n")
        append("最近尝试：${time(store.getLong("attempt", 0))}\n")
        append("最近成功：${time(store.getLong("success", 0))}\n")
        if (store.contains("gapEnd")) {
            append("最近心跳间隔过长：${time(store.getLong("gapStart", 0))} 至 ${time(store.getLong("gapEnd", 0))}\n")
        }
        append("最近失败：${time(store.getLong("failure", 0))} ${store.getString("reason", "")}\n")
        append("网络${if (validated) "已验证" else "未验证"} · 后台${if (restricted) "受限" else "未报告限制"}")
        append(" · ${if (power.isPowerSaveMode) "省电模式" else "正常电源模式"}\n")
        append("定位权限${if (hasLocation(context)) "已授予" else "未授予"}")
        append(" · 通知${if (notifications) "已开启" else "已关闭"}")
        if (Build.VERSION.SDK_INT >= 29 && context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            != PackageManager.PERMISSION_GRANTED) append(" · 未授予后台定位")
        if (net.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED)
            append(" · 限制后台流量")
    }

    fun previousExit(): String {
        val crash = CrashDetails.read(context)
        val lastCrash = crash?.let {
            "本机异常 · v${it.optString("version")} · ${time(it.optLong("at"))}\n" +
                "${it.optString("type")}\n${it.optString("frames")}".trimEnd()
        }
        if (Build.VERSION.SDK_INT < 30) return lastCrash ?: "系统不提供进程退出记录"
        val item = runCatching {
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
        }.getOrNull() ?: return lastCrash ?: "暂无进程退出记录"
        val reason = when (item.reason) {
            ApplicationExitInfo.REASON_ANR -> "无响应"
            ApplicationExitInfo.REASON_CRASH -> "Java / Kotlin 崩溃"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃 · 信号 ${item.status}"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "用户操作"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变化"
            else -> "系统原因码 ${item.reason}"
        }
        val exit = "上次进程退出：${time(item.timestamp)} · $reason"
        return listOfNotNull(exit, lastCrash).joinToString("\n")
    }

    companion object {
        @Volatile var running = false
        @Volatile var dashboardVisible = false
        fun hasLocation(context: Context) = listOf(Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION).any {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    }
}
