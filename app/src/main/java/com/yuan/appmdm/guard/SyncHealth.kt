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
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.RequiresApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** On-device diagnostics only. A running process is not evidence of successful communication. */
class SyncHealth(private val context: Context) {
    private val store = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("sync_health", Context.MODE_PRIVATE)
    private val boot by lazy {
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
            .getOrDefault(-1)
    }

    fun bootReceived(locked: Boolean) {
        val phase = if (locked) "locked" else "unlocked"
        store.edit().putLong(phase, System.currentTimeMillis()).putInt(phase + "Boot", boot).apply()
    }

    fun serviceEvent(state: String) {
        store.edit().putString("service", state).putInt("serviceBoot", boot)
            .putLong("serviceAt", System.currentTimeMillis()).apply()
    }

    fun attempt() = store.edit().putLong("attempt", System.currentTimeMillis()).apply()

    fun success(period: Int) {
        val now = System.currentTimeMillis()
        val previous = store.getLong("success", 0)
        val elapsed = SystemClock.elapsedRealtime()
        val age = ageMs(previous, now, elapsed)
        val change = store.edit().putLong("success", now).putLong("successElapsed", elapsed)
            .putInt("successBoot", boot).putInt("period", period).putInt("failures", 0)
        if (age != null && age > thresholdMs(store.getInt("period", period))) {
            // Preserve evidence of the gap even after opening the console produces a new heartbeat.
            change.putLong("gapStart", previous).putLong("gapEnd", now)
                .putInt("gapFailures", store.getInt("failures", 0))
        }
        change.apply()
    }

    private fun ageMs(previous: Long, now: Long, elapsed: Long): Long? {
        if (previous <= 0L) return null
        val stamp = store.getLong("successElapsed", -1)
        if (boot >= 0 && store.getInt("successBoot", -1) == boot && stamp in 0..elapsed)
            return elapsed - stamp
        return (now - previous).takeIf { it >= 0 }
    }

    fun failure(reason: String) = store.edit().putString("reason", reason)
        .putLong("failure", System.currentTimeMillis())
        .putInt("failures", store.getInt("failures", 0) + 1).apply()

    fun serviceError(e: Exception) = serviceEvent("服务异常 · " + e.javaClass.simpleName)

    private fun time(t: Long) = if (t == 0L) "暂无" else
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date(t))

    private fun bootSummary(): String {
        if (boot < 0) return "本机未提供开机编号，无法核对开机记录"
        val stages = listOf("locked" to "解锁前", "unlocked" to "开机完成").mapNotNull { (key, name) ->
            if (store.getInt(key + "Boot", -1) == boot) "$name ${time(store.getLong(key, 0))}" else null
        }
        if (stages.isNotEmpty()) return "本次开机事件：" + stages.joinToString(" · ")
        val updated = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }
            .getOrDefault(0L)
        return if (updated > System.currentTimeMillis() - SystemClock.elapsedRealtime())
            "本版安装于开机之后，本次无法验证开机启动" else "本次开机未记录到系统广播"
    }

    fun summary(): String = try {
        readSummary()
    } catch (e: RuntimeException) {
        "系统状态暂不可用 · ${e.javaClass.simpleName}"
    }

    private fun heartbeatStatus(): String {
        val last = store.getLong("success", 0)
        val age = ageMs(last, System.currentTimeMillis(), SystemClock.elapsedRealtime())
        val failures = store.getInt("failures", 0)
        return when {
            !running -> "任务未运行"
            last == 0L -> "尚未收到成功回执"
            boot >= 0 && store.contains("successBoot") && store.getInt("successBoot", -1) != boot -> "本次开机尚未成功"
            age == null -> "请核对系统时间"
            age > thresholdMs(store.getInt("period", 30)) -> "任务仍在，心跳已超时"
            failures > 0 -> "最近请求失败"
            else -> "近期已收到回执"
        }
    }

    // Capture the state before entering the console can trigger another sync.
    fun beforeConsole(): String {
        val stamp = time(store.getLong("success", 0))
        return "进入控制台前：${heartbeatStatus()} · 最近成功 $stamp"
    }

    private fun readSummary(): String = buildString {
        val status = heartbeatStatus()
        val failures = store.getInt("failures", 0)
        val last = store.getLong("success", 0)
        append("心跳：$status · 连续失败 $failures 次\n")
        append("最近尝试：${time(store.getLong("attempt", 0))}\n")
        append("最近成功：${time(last)}\n")
        if (store.contains("gapEnd")) {
            append("上次中断：${time(store.getLong("gapStart", 0))} 至 ${time(store.getLong("gapEnd", 0))}\n")
            if (store.contains("gapFailures"))
                append("中断期间记录的心跳失败：${store.getInt("gapFailures", 0)} 次\n")
        }
        if (store.contains("failure"))
            append("最近失败：${time(store.getLong("failure", 0))} ${store.getString("reason", "")}\n")
        append(bootSummary()).append('\n')
        if (store.contains("serviceAt")) {
            val label = if (boot >= 0 && store.getInt("serviceBoot", -1) != boot) "上次开机期间" else "服务记录"
            append("$label：${time(store.getLong("serviceAt", 0))} · ${store.getString("service", "")}\n")
        }
        append("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n")
        // Some OEMs restrict individual system queries. Keep the rest of the report available.
        val conditions = listOf(
            condition("网络未验证", "网络已验证", "网络状态未知") {
                val net = context.getSystemService(ConnectivityManager::class.java)
                net.activeNetwork?.let { net.getNetworkCapabilities(it) }
                    ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            },
            if (Build.VERSION.SDK_INT >= 28) condition("系统未报告后台限制", "后台受限", "后台限制未知") {
                context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
            } else "后台限制未知",
            condition("普通电源模式", "省电模式", "电源状态未知") {
                context.getSystemService(PowerManager::class.java).isPowerSaveMode
            },
            condition("定位权限未授予", "定位权限已授予", "定位权限未知") { hasLocation(context) },
            condition("通知已关闭", "通知已开启", "通知状态未知") {
                context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
            }
        )
        append(conditions.joinToString(" · "))
        if (Build.VERSION.SDK_INT >= 29 && context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            != PackageManager.PERMISSION_GRANTED) append(" · 未授予后台定位")
        if (runCatching { context.getSystemService(ConnectivityManager::class.java).restrictBackgroundStatus }
                .getOrNull() == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED) append(" · 限制后台流量")
    }

    private fun condition(no: String, yes: String, unknown: String, check: () -> Boolean) =
        try { if (check()) yes else no } catch (_: RuntimeException) { unknown }

    fun previousExit(): String {
        val crash = CrashDetails.read(context)
        val lastCrash = crash?.let {
            "本机异常 · v${it.optString("version")} · ${time(it.optLong("at"))}\n" +
                "${it.optString("type")}\n${it.optString("frames")}".trimEnd()
        }
        val history = if (Build.VERSION.SDK_INT >= 30) runCatching {
            val entries = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 10)
            val recent = entries.firstOrNull()
            if (recent == null) "暂无进程退出记录" else {
                val counts = entries.groupingBy { exitLabel(it.reason, it.description) }
                    .eachCount().entries.joinToString("，") { "${it.key} ${it.value} 次" }
                val signal = if (recent.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) " · 信号 ${recent.status}" else ""
                "上次进程退出：${time(recent.timestamp)} · ${exitLabel(recent.reason, recent.description)}$signal" +
                    if (entries.size > 1) "\n最近 ${entries.size} 次退出：$counts" else ""
            }
        }.getOrDefault("系统退出记录暂不可用") else "系统不提供进程退出记录"
        return listOfNotNull(history, lastCrash).joinToString("\n")
    }

    companion object {
        @Volatile var running = false
        @Volatile var dashboardVisible = false
        internal fun thresholdMs(seconds: Int) = maxOf(120L, seconds * 3L) * 1000L

        @RequiresApi(30)
        internal fun exitLabel(reason: Int, description: String?): String = when (reason) {
            ApplicationExitInfo.REASON_ANR -> "无响应"
            ApplicationExitInfo.REASON_CRASH -> "Java / Kotlin 崩溃"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "系统低内存回收"
            ApplicationExitInfo.REASON_USER_REQUESTED -> when {
                description?.contains("single-cleaner", true) == true -> "清理器停止"
                description?.contains("installPackageLI", true) == true -> "应用安装或更新"
                else -> "用户或系统请求停止"
            }
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变化"
            else -> "系统原因码 $reason"
        }
        fun hasLocation(context: Context) = listOf(Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION).any {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    }
}
