package com.yuan.appmdm.guard

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Telephony
import android.telecom.TelecomManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class AppRequest(val id: String, val suspendApps: Boolean, val packages: List<String>)
data class AppReview(val task: AppRequest?, val labels: String)

/** Only a foreground, locally confirmed request may change packages. No policy is applied by sync. */
class AppManagement(private val context: Context) {
    private val config = GuardConfig(context)
    private val collector by lazy { LocationCollector(context) }
    private val pm = context.packageManager
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(context, YuanDeviceAdminReceiver::class.java)
    private val store = preferences(context)
    private val owned get() = store.getStringSet("owned", emptySet()).orEmpty().toMutableSet()
    val enabled get() = store.getBoolean("enabled", false)
    val pending get() = store.getBoolean("pending", false)
    val managedCount get() = owned.size

    private fun remember(names: Set<String>) {
        check(store.edit().putStringSet("owned", names.toSet()).commit()) { "无法保存应用恢复记录" }
    }

    private fun checkDevice() {
        check(config.isDeviceOwner()) { "仅限已激活 Device Owner 的受管设备" }
        check(config.showIcon) { "请先显示 Yuan 桌面图标，确保可以随时恢复应用" }
        check(config.apiUrl.startsWith("https://")) { "应用管理需要 HTTPS" }
    }

    @Suppress("DEPRECATION")
    private fun candidates(): Pair<Set<String>, Set<String>> {
        val protected = mutableSetOf(context.packageName)
        dpm.activeAdmins?.forEach { protected.add(it.packageName) }
        context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage?.let(protected::add)
        Telephony.Sms.getDefaultSmsPackage(context)?.let(protected::add)
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        pm.queryIntentActivities(home, 0).forEach { protected.add(it.activityInfo.packageName) }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val installed = pm.queryIntentActivities(launcher, 0).mapTo(mutableSetOf()) { it.activityInfo.packageName }
        val available = mutableSetOf<String>()
        val paused = mutableSetOf<String>()
        val mine = owned
        for (name in installed + mine) {
            if (!validName(name)) continue
            val info = try {
                pm.getPackageInfo(name, PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS)
            } catch (_: PackageManager.NameNotFoundException) { continue }
            val app = info.applicationInfo ?: continue
            if (app.flags and ApplicationInfo.FLAG_SUSPENDED != 0) {
                if (name in mine) paused.add(name)
                continue
            }
            if (name in protected || name !in installed || !app.enabled ||
                app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 ||
                info.services.orEmpty().any { it.permission in sensitivePermissions } ||
                info.receivers.orEmpty().any { it.permission == "android.permission.BIND_DEVICE_ADMIN" }) continue
            available.add(name)
        }
        return available to paused
    }

    private suspend fun send(op: String, body: JSONObject = JSONObject()): JSONObject? {
        val key = store.getString("binding", null) ?: (UUID.randomUUID().toString() +
            UUID.randomUUID().toString()).replace("-", "").also {
            check(store.edit().putString("binding", it).commit())
        }
        return collector.postDevice(config, "device_apps", body.put("op", op).put("binding", key))
            ?.optJSONObject("data")
    }

    private suspend fun disconnect() {
        if (withTimeoutOrNull(3000) { send("disconnect") } != null)
            store.edit().remove("disconnect").apply()
    }

    private suspend fun syncLocked() {
        checkDevice()
        if (store.getBoolean("disconnect", false)) {
            disconnect()
            check(!store.getBoolean("disconnect", false)) { "上次停止操作尚未同步，请检查网络并重试" }
        }
        val receipt = store.getString("receipt", null)
        if (receipt != null && send("report", JSONObject(receipt)) != null)
            store.edit().remove("receipt").apply()
        val (available, paused) = candidates()
        val state = send("sync", JSONObject().put("available", JSONArray(available.sorted().take(2000 - paused.size)))
            .put("paused", JSONArray(paused))) ?: error("应用管理连接失败，请检查云函数、网络和设备绑定")
        store.edit().putBoolean("pending", state.optBoolean("pending")).apply()
    }

    suspend fun onInventoryUploaded() {
        if (!enabled && !store.getBoolean("disconnect", false)) return
        lock.withLock {
            if (!enabled && store.getBoolean("disconnect", false)) disconnect()
            else if (enabled && config.showIcon) syncLocked()
        }
    }

    suspend fun review(): AppReview = withContext(Dispatchers.IO) {
        lock.withLock {
            syncLocked()
            store.edit().putBoolean("enabled", true).apply()
            val result = send("review") ?: error("无法读取管理请求")
            val task = result.optJSONObject("task") ?: return@withLock AppReview(null, "")
            val id = task.getString("id")
            val names = task.getJSONArray("packages")
            require(id.matches(Regex("[a-f0-9]{32}")) && names.length() in 1..100)
            val packages = List(names.length()) { names.getString(it) }
            require(packages.distinct().size == packages.size && packages.all(::validName))
            val labels = packages.joinToString("\n\n") { name ->
                val label = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString()
                        .filterNot { it.isISOControl() || it in '\u202a'..'\u202e' }.take(60)
                }.getOrDefault("已卸载")
                "$label\n$name"
            }
            AppReview(AppRequest(id, task.getBoolean("suspend"), packages), labels)
        }
    }

    private fun suspended(name: String) = try {
        dpm.isPackageSuspended(admin, name)
    } catch (_: PackageManager.NameNotFoundException) { false }

    private fun applyChange(names: List<String>, pause: Boolean): List<String> {
        val mine = owned
        val allowed = if (pause) candidates().first else mine.toSet()
        val eligible = names.filter { it in allowed && it != context.packageName }
        val alreadyRestored = if (pause) emptySet() else eligible.filterNot { suspended(it) }.toSet()
        val targets = eligible.filterNot { it in alreadyRestored }
        // Write recovery information before making the system call, including for a partial batch.
        if (pause) {
            mine.addAll(eligible)
            remember(mine)
        }
        val rejected = if (targets.isEmpty()) emptySet() else
            dpm.setPackagesSuspended(admin, targets.toTypedArray(), pause).toSet()
        val success = mutableSetOf<String>()
        for (name in eligible) {
            val actual = runCatching { suspended(name) }.getOrNull() ?: continue
            if (!actual || (pause && name in rejected)) mine.remove(name)
            if (name !in rejected && actual == pause) success.add(name)
        }
        remember(mine)
        return names.filterNot { it in success }
    }

    suspend fun respond(task: AppRequest, accept: Boolean): String = withContext(Dispatchers.IO) {
        lock.withLock {
            checkDevice()
            check(enabled) { "应用管理已停止" }
            val result = send(if (accept) "claim" else "decline", JSONObject().put("id", task.id))
                ?: error("请求可能已撤销、过期或网络不可用，请重新查看")
            store.edit().putBoolean("pending", false).apply()
            if (!accept) return@withLock "已拒绝请求"
            val confirmed = result.getJSONObject("task")
            val names = confirmed.getJSONArray("packages")
            check(confirmed.getString("id") == task.id && confirmed.getString("state") == "running" &&
                confirmed.getBoolean("suspend") == task.suspendApps && names.length() == task.packages.size &&
                task.packages.indices.all { names.getString(it) == task.packages[it] }) { "请求内容已变更" }
            val failed = runCatching { applyChange(task.packages, task.suspendApps) }.getOrDefault(task.packages)
            val receipt = JSONObject().put("id", task.id).put("failed", JSONArray(failed))
            val saved = store.edit().putString("receipt", receipt.toString()).commit()
            val sent = send("report", receipt) != null
            if (sent) store.edit().remove("receipt").apply()
            "成功 ${task.packages.size - failed.size} 项，失败 ${failed.size} 项" +
                (if (sent) "" else if (saved) "，回执待重试" else "，回执未保存") + (if (failed.isEmpty()) "" else "\n" + failed.joinToString("\n"))
        }
    }

    suspend fun restoreLocally(): String = withContext(Dispatchers.IO) {
        lock.withLock {
            check(config.isDeviceOwner()) { "设备管理权限不可用" }
            val wasEnabled = enabled
            val names = owned.toList()
            val failures = applyChange(names, false)
            if (failures.isNotEmpty()) return@withLock "未完全恢复，请重试：\n" + failures.joinToString("\n")
            if (wasEnabled) {
                store.edit().putBoolean("enabled", false).putBoolean("pending", false)
                    .putBoolean("disconnect", true).remove("receipt").apply()
                disconnect()
            }
            "已停止应用管理，已恢复 ${names.size} 项" +
                if (store.getBoolean("disconnect", false)) "。云端状态待联网后更新" else ""
        }
    }

    companion object {
        private fun preferences(context: Context) = context.createDeviceProtectedStorageContext()
            .getSharedPreferences("yuan_app_management", Context.MODE_PRIVATE)
        fun needsRecoveryAccess(context: Context): Boolean {
            val prefs = preferences(context)
            return prefs.getBoolean("enabled", false) || !prefs.getStringSet("owned", emptySet()).isNullOrEmpty()
        }
        private val lock = Mutex()
        private val pkg = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        private fun validName(s: String) = s.length <= 255 && pkg.matches(s)
        private val sensitivePermissions = setOf("BIND_VPN_SERVICE", "BIND_ACCESSIBILITY_SERVICE",
            "BIND_INPUT_METHOD", "BIND_INCALL_SERVICE", "BIND_AUTOFILL_SERVICE", "BIND_DEVICE_ADMIN",
            "BIND_NOTIFICATION_LISTENER_SERVICE", "BIND_TELECOM_CONNECTION_SERVICE").map {
            "android.permission.$it"
        }.toSet()
    }
}
