package com.yuan.appmdm.guard

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var guardConfig: GuardConfig
    private lateinit var tvStatus: TextView
    private lateinit var tvVersion: TextView
    private lateinit var etApiUrl: EditText
    private lateinit var etDeviceSecret: EditText

    private val tapTimestamps = ArrayDeque<Long>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        guardConfig = GuardConfig(this)
        val root = buildUi()
        setContentView(root)

        bindEscapeVersionClicks()

        val uri: Uri? = intent?.data
        if (uri?.scheme == BuildConfig.URL_SCHEME && uri.host == "escape") {
            showEscapeDialog()
            return
        }

        requestBasicRuntimePermissionsIfNeeded()
        runCatching {
            if (guardConfig.isDeviceOwner()) {
                guardConfig.applyDeviceOwnerPolicies()
            }
            TrackerService.start(this)
        }
        refreshStatusText()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val uri = intent.data
        if (uri?.scheme == BuildConfig.URL_SCHEME && uri.host == "escape") {
            showEscapeDialog()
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
                TrackerService.start(this@MainActivity)
                refreshStatusText()
                Toast.makeText(this@MainActivity, "配置已保存", Toast.LENGTH_SHORT).show()
            }
        }

        val btnReportNow = Button(this).apply {
            text = "立即采集并上报一次定位"
            setOnClickListener {
                guardConfig.apiUrl = etApiUrl.text.toString().trim()
                guardConfig.deviceSecret = etDeviceSecret.text.toString().trim()
                tvStatus.append("\n正在定位并上报...")
                lifecycleScope.launch {
                    val ok = LocationCollector(this@MainActivity).reportLocation(guardConfig, "manual")
                    refreshStatusText()
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "上报成功" else "上报失败（检查定位/网络/密钥）",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        val btnToggleIcon = Button(this).apply {
            text = "切换桌面图标显隐"
            setOnClickListener {
                val nextVisible = !guardConfig.showIcon
                guardConfig.applyLauncherIconVisibility(nextVisible)
                refreshStatusText()
                Toast.makeText(
                    this@MainActivity,
                    if (nextVisible) "桌面图标已显示" else "桌面图标已隐藏（可通过 ${BuildConfig.URL_SCHEME}://admin 唤起）",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        tvVersion = TextView(this).apply {
            text = "版本 v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
            textSize = 13f
            setTextColor(Color.parseColor("#6B7280"))
            gravity = Gravity.CENTER
            setPadding(0, 64, 0, 24)
        }

        container.addView(title)
        container.addView(tvStatus)
        container.addView(TextView(this).apply { text = "云函数地址:"; setPadding(0, 12, 0, 4) })
        container.addView(etApiUrl)
        container.addView(TextView(this).apply { text = "通信密钥:"; setPadding(0, 16, 0, 4) })
        container.addView(etDeviceSecret)
        container.addView(btnSave)
        container.addView(btnReportNow)
        container.addView(btnToggleIcon)
        container.addView(tvVersion)

        scroll.addView(container)
        return scroll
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
                showEscapeDialog()
            } else if (tapTimestamps.size >= 5) {
                Toast.makeText(
                    this,
                    "再点 ${10 - tapTimestamps.size} 次打开超级管理员退出验证",
                    Toast.LENGTH_SHORT
                ).show()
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
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(android.Manifest.permission.POST_NOTIFICATIONS)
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
            append("最近定位: ${guardConfig.lastLocationSummary}")
        }
    }
}
