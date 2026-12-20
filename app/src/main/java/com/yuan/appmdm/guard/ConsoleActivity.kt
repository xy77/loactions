package com.yuan.appmdm.guard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.ArrayDeque

class ConsoleActivity : AppCompatActivity() {

    private lateinit var guardConfig: GuardConfig
    private lateinit var tvStatus: TextView
    private lateinit var diagnostics: TextView
    private lateinit var appStatus: TextView
    private lateinit var reviewButton: Button
    private lateinit var restoreButton: Button
    private val management by lazy { AppManagement(applicationContext) }
    private val health by lazy { SyncHealth(applicationContext) }
    private var statusJob: Job? = null
    private lateinit var beforeConsole: String
    private lateinit var tvVersion: TextView
    private lateinit var tapHint: TextView
    private var tapHintJob: Job? = null
    private lateinit var etApiUrl: EditText
    private lateinit var etDeviceSecret: EditText

    private val tapTimestamps = ArrayDeque<Long>()
    private var pendingScreenId = ""
    private var screenRequestJob: Job? = null
    private val screenPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = pendingScreenId
        pendingScreenId = ""
        val permission = result.data
        if (isFinishing || !::guardConfig.isInitialized) return@registerForActivityResult
        if (id.isNotEmpty() && result.resultCode == RESULT_OK && permission != null) {
            runCatching { ScreenShareService.start(this, id, permission) }.onFailure {
                Toast.makeText(this, "无法启动屏幕共享", Toast.LENGTH_SHORT).show()
            }
        } else if (id.isNotEmpty()) {
            lifecycleScope.launch {
                LocationCollector(this@ConsoleActivity).postDevice(guardConfig, "device_screen", JSONObject().apply {
                    put("op", "end")
                    put("id", id)
                })
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Do not restore an authenticated screen from a saved task after process death.
        if (savedInstanceState != null) {
            finish()
            return
        }
        guardConfig = GuardConfig(this)
        beforeConsole = health.beforeConsole()
        val root = buildUi()
        tapHint = TextView(this).apply {
            setTextColor(Color.WHITE)
            setPadding(28, 16, 28, 16)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E62E3035"))
                cornerRadius = 24f
            }
            visibility = android.view.View.GONE
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        setContentView(FrameLayout(this).apply {
            addView(root, FrameLayout.LayoutParams(-1, -1))
            addView(tapHint, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        })

        bindEscapeVersionClicks()

        val uri: Uri? = intent?.data
        if (uri?.scheme == BuildConfig.URL_SCHEME && uri.host == "escape") {
            showEscapeDialog()
            return
        }

        if (guardConfig.isDeviceOwner()) {
            try { guardConfig.applyDeviceOwnerPolicies() }
            catch (e: RuntimeException) { health.serviceError(e) }
        }
        if (!intent.hasExtra(ScreenShareService.EXTRA_REQUEST_ID)) requestBasicRuntimePermissionsIfNeeded()
        refreshStatusText()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (!isFinishing && requestCode == 2001 && SyncHealth.hasLocation(this) && !SyncHealth.running)
            TrackerService.start(this)
    }

    override fun onStop() {
        super.onStop()
        // The launcher stays below us, with an empty field, even when returning via Recents.
        if (!isFinishing) finish()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        SyncHealth.dashboardVisible = true
        refreshStatusText()
        if (SyncHealth.hasLocation(this) && (guardConfig.isDeviceOwner() || !SyncHealth.running))
            TrackerService.start(this, refreshInventory = guardConfig.isDeviceOwner())
        statusJob?.cancel()
        statusJob = lifecycleScope.launch {
            val exit = withContext(Dispatchers.IO) { health.previousExit() }
            while (true) {
                val summary = withContext(Dispatchers.IO) { health.summary() }
                diagnostics.text = listOf(beforeConsole, summary, exit).joinToString("\n")
                val hint = if (management.pending) "有待确认请求" else if (management.enabled) "已开启应用管理" else "未开启应用管理"
                appStatus.text = getString(R.string.app_management_status, management.managedCount, hint)
                delay(3000)
            }
        }
    }

    override fun onPause() {
        SyncHealth.dashboardVisible = false
        statusJob?.cancel()
        super.onPause()
    }

    override fun onPostResume() {
        super.onPostResume()
        if (isFinishing) return
        val requestId = intent.getStringExtra(ScreenShareService.EXTRA_REQUEST_ID) ?: return
        intent.removeExtra(ScreenShareService.EXTRA_REQUEST_ID)
        requestScreenPermission(requestId)
    }

    private fun requestScreenPermission(notificationRequestId: String? = null) {
        if (!guardConfig.isDeviceOwner() || pendingScreenId.isNotEmpty() || screenRequestJob?.isActive == true) return
        screenRequestJob = lifecycleScope.launch {
            val response = LocationCollector(this@ConsoleActivity).postDevice(
                guardConfig, "device_screen", JSONObject().put("op", "request")
            )
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            val id = response?.optJSONObject("data")?.optString("id").orEmpty()
            if (id.isEmpty() || (notificationRequestId != null && id != notificationRequestId)) {
                val message = if (response == null) "无法连接管理后台，请检查 HTTPS 地址与网络"
                else "当前没有待确认的屏幕共享请求"
                Toast.makeText(this@ConsoleActivity, message, Toast.LENGTH_SHORT).show()
                return@launch
            }
            pendingScreenId = id
            try {
                val manager = getSystemService(MediaProjectionManager::class.java)
                screenPermission.launch(manager.createScreenCaptureIntent())
            } catch (e: RuntimeException) {
                pendingScreenId = ""
                health.serviceError(e)
                Toast.makeText(this@ConsoleActivity, "无法打开系统共享授权", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun buildUi(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 56, 48, 64)
        }

        val title = TextView(this).apply {
            text = "${getString(R.string.app_name)} · 设备端控制台"
            textSize = 20f
            setTextColor(Color.parseColor("#111827"))
        }

        tvStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#374151"))
            setPadding(0, 24, 0, 24)
        }

        etApiUrl = EditText(this).apply {
            hint = "uniCloud 云函数 URL"
            setText(guardConfig.apiUrl)
            textSize = 14f
        }

        etDeviceSecret = EditText(this).apply {
            hint = "Device Secret (32位)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(guardConfig.deviceSecret)
            textSize = 14f
        }

        val btnSave = Button(this).apply {
            text = "保存配置并启动服务"
            setOnClickListener {
                guardConfig.apiUrl = etApiUrl.text.toString().trim()
                guardConfig.deviceSecret = etDeviceSecret.text.toString().trim()
                if (guardConfig.isDeviceOwner()) {
                    guardConfig.applyDeviceOwnerPolicies()
                }
                val started = TrackerService.start(this@ConsoleActivity, wake = true)
                refreshStatusText()
                Toast.makeText(this@ConsoleActivity, if (started) "已保存，正在同步" else "已保存，请检查同步诊断", Toast.LENGTH_SHORT).show()
            }
        }

        val btnReportNow = Button(this).apply {
            text = "立即采集并上报一次定位"
            setOnClickListener {
                guardConfig.apiUrl = etApiUrl.text.toString().trim()
                guardConfig.deviceSecret = etDeviceSecret.text.toString().trim()
                tvStatus.append("\n正在定位并上报...")
                lifecycleScope.launch {
                    val ok = LocationCollector(this@ConsoleActivity).reportLocation(guardConfig, "manual")
                    refreshStatusText()
                    Toast.makeText(
                        this@ConsoleActivity,
                        if (ok) "上报成功" else "上报失败（检查定位/网络/密钥）",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        val btnToggleIcon = Button(this).apply {
            text = "切换桌面图标显隐"
            setOnClickListener {
                if (guardConfig.showIcon && (management.enabled || management.managedCount > 0)) {
                    showAppResult("请先恢复全部应用并停止应用管理，以保留恢复入口")
                    return@setOnClickListener
                }
                val nextVisible = !guardConfig.showIcon
                guardConfig.applyLauncherIconVisibility(nextVisible)
                refreshStatusText()
                Toast.makeText(
                    this@ConsoleActivity,
                    if (nextVisible) "桌面图标已显示" else "桌面图标已隐藏，可用已授权的 USB 调试打开 Yuan",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        tvVersion = TextView(this).apply {
            text = "v${packageManager.getPackageInfo(packageName, 0).versionName ?: BuildConfig.VERSION_NAME}"
            textSize = 13f
            setTextColor(Color.parseColor("#6B7280"))
            gravity = Gravity.CENTER
            setPadding(0, 64, 0, 24)
        }

        container.addView(title)
        container.addView(tvStatus)
        fun caption(value: String) = TextView(this).apply {
            text = value
            textSize = 14f
            setTextColor(Color.parseColor("#374151"))
            setPadding(0, 10, 0, 12)
        }
        container.addView(caption("同步诊断 · 仅保存在本机"))
        diagnostics = caption("正在读取…").apply {
            setTextIsSelectable(true)
        }
        container.addView(diagnostics)
        container.addView(Button(this).apply {
            text = "重新尝试同步"
            setOnClickListener {
                if (!SyncHealth.hasLocation(this@ConsoleActivity)) requestBasicRuntimePermissionsIfNeeded()
                else TrackerService.start(this@ConsoleActivity, wake = true)
                refreshStatusText()
            }
        })
        appStatus = caption("")
        container.addView(appStatus)
        reviewButton = Button(this).apply {
            text = "查看应用管理请求"
            setOnClickListener {
                if (management.enabled) reviewApps()
                else AlertDialog.Builder(this@ConsoleActivity).setTitle("开启应用管理？")
                    .setMessage("向本设备的管理后台同步可管理和已禁用的应用包名。每次禁用或恢复都需要你在本机确认。可随时在本机停止并恢复。")
                    .setPositiveButton("开启并查看") { _, _ -> reviewApps() }
                    .setNegativeButton("取消", null).show()
            }
        }
        restoreButton = Button(this).apply {
            text = "恢复全部应用并停止应用管理"
            setOnClickListener {
                AlertDialog.Builder(this@ConsoleActivity).setTitle("恢复 Yuan 禁用的全部应用？")
                    .setMessage("本机恢复无需联网。联网后可再次主动开启应用管理。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("恢复并停止") { _, _ -> appAction { showAppResult(management.restoreLocally()) } }.show()
            }
        }
        container.addView(reviewButton)
        container.addView(restoreButton)
        container.addView(TextView(this).apply { text = "云函数地址:"; setPadding(0, 12, 0, 4) })
        container.addView(etApiUrl)
        container.addView(TextView(this).apply { text = "通信密钥:"; setPadding(0, 16, 0, 4) })
        container.addView(etDeviceSecret)
        container.addView(btnSave)
        container.addView(btnReportNow)
        container.addView(btnToggleIcon)
        container.addView(Button(this).apply {
            text = "设置应用使用情况访问权限"
            setOnClickListener {
                runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }.onFailure {
                    Toast.makeText(this@ConsoleActivity, "请在系统设置中查找使用情况访问权限", Toast.LENGTH_LONG).show()
                }
            }
        })
        container.addView(Button(this).apply {
            text = "响应后台屏幕共享请求"
            setOnClickListener { requestScreenPermission() }
        })
        container.addView(tvVersion)

        scroll.addView(container)
        return scroll
    }

    private fun appAction(block: suspend () -> Unit) {
        if (!reviewButton.isEnabled) return
        reviewButton.isEnabled = false
        restoreButton.isEnabled = false
        lifecycleScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                showAppResult(if (e is IllegalStateException) e.message ?: "请求失败" else "操作失败，请检查本机权限和网络")
            } finally {
                reviewButton.isEnabled = true
                restoreButton.isEnabled = true
            }
        }
    }

    private fun showAppResult(message: String) {
        if (!isFinishing && !isDestroyed)
            AlertDialog.Builder(this).setTitle("应用管理").setMessage(message).setPositiveButton("知道了", null).show()
    }

    private fun reviewApps() = appAction {
        val review = management.review()
        val task = review.task
        if (task == null) showAppResult("已同步应用状态，暂无待确认的请求。")
        else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            val action = if (task.suspendApps) "禁用" else "恢复"
            val explanation = if (task.suspendApps) "暂停后将无法启动这些应用或接收其通知，应用数据会保留。" else "恢复后可再次启动这些应用。"
            AlertDialog.Builder(this).setTitle("管理员请求$action ${task.packages.size} 个应用")
                .setMessage("$explanation\n\n${review.labels}")
                .setNeutralButton("稍后", null)
                .setNegativeButton("拒绝") { _, _ -> appAction { showAppResult(management.respond(task, false)) } }
                .setPositiveButton("确认$action") { _, _ -> appAction { showAppResult(management.respond(task, true)) } }
                .show()
        }
    }

    private fun bindEscapeVersionClicks() {
        tvVersion.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            while (tapTimestamps.isNotEmpty() && now - tapTimestamps.first() > 2000L) {
                tapTimestamps.removeFirst()
            }
            tapTimestamps.addLast(now)
            if (tapTimestamps.size >= 10) {
                tapTimestamps.clear()
                tapHintJob?.cancel()
                tapHint.visibility = android.view.View.GONE
                showEscapeDialog()
            } else if (tapTimestamps.size >= 5) {
                tapHint.text = "再点 ${10 - tapTimestamps.size} 次打开超级管理员退出验证"
                tapHint.visibility = android.view.View.VISIBLE
                tapHintJob?.cancel()
                tapHintJob = lifecycleScope.launch {
                    delay(1_000)
                    tapHint.visibility = android.view.View.GONE
                }
            }
        }
    }

    private fun showEscapeDialog() {
        val salt = EscapeCodeGenerator.currentHourSalt()
        val input = EditText(this).apply {
            hint = "输入 6 位动态退出码（校验盐: $salt）"
        }

        AlertDialog.Builder(this)
            .setTitle("超级管理员退出验证")
            .setMessage("当前 Device Owner 状态: ${if (guardConfig.isDeviceOwner()) "已激活" else "未激活"}\n当前小时盐值: $salt")
            .setView(input)
            .setPositiveButton("解除并退出") { _, _ ->
                val code = input.text.toString()
                if (EscapeCodeGenerator.verify(code, guardConfig.deviceSecret)) {
                    val released = guardConfig.releaseDeviceOwnerAndRestoreIcon()
                    refreshStatusText()
                    Toast.makeText(
                        this,
                        if (released) "已解除设备管理员并恢复图标，可正常卸载" else "解除失败，请检查设备状态",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(this, "动态退出码错误", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun requestBasicRuntimePermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 2001)
        }
    }

    private fun refreshStatusText() {
        tvStatus.text = buildString {
            append("包名: ${packageName}\n")
            append("Device Owner: ${if (guardConfig.isDeviceOwner()) "已激活 (MDM)" else "未激活"}\n")
            append("桌面图标显示: ${if (guardConfig.showIcon) "显示" else "隐藏"}\n")
            append("心跳间隔: ${guardConfig.pollIntervalSec}s | 上报间隔: ${guardConfig.reportIntervalMin}min\n")
            append("使用情况访问权限: ${if (DeviceInventory(this@ConsoleActivity).hasUsageAccess()) "已授权" else "待授权"}\n")
            append("最近定位: ${guardConfig.lastLocationSummary}")
        }
    }
}
