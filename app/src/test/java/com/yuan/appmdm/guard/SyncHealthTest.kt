package com.yuan.appmdm.guard

import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 33, 34], application = Application::class)
class SyncHealthTest {
    private lateinit var app: Context
    private lateinit var health: SyncHealth

    @Before fun reset() {
        app = RuntimeEnvironment.getApplication()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 4)
        health = SyncHealth(app)
        SyncHealth.running = true
    }

    @After fun finish() { SyncHealth.running = false }

    @Test fun runningTaskIsNotAHeartbeat() {
        assertTrue(health.summary().contains("尚未收到成功回执"))
        health.success(5)
        assertTrue(health.summary().contains("近期已收到回执"))
        SystemClock.sleep(120_001L)
        assertTrue(health.summary().contains("任务仍在，心跳已超时"))
        health.failure("网络故障")
        health.success(5)
        val recovered = health.summary()
        assertTrue(recovered.contains("上次中断"))
        assertTrue(recovered.contains("中断期间记录的心跳失败：1 次"))
        assertTrue(recovered.contains("连续失败 0 次"))
    }

    @Test fun foregroundRecoveryDoesNotOverwriteTheObservation() {
        health.success(30)
        SystemClock.sleep(130_000L)
        val previous = health.beforeConsole()
        health.success(30)
        assertTrue(previous.contains("心跳已超时"))
        assertTrue(health.summary().contains("近期已收到回执"))
    }

    @Test fun slowConfiguredPollingIsNotReportedAsTimeout() {
        health.success(3600)
        SystemClock.sleep(1_800_000L)
        assertTrue(health.summary().contains("近期已收到回执"))
        assertEquals(10_800_000L, SyncHealth.thresholdMs(3600))
        assertEquals(120_000L, SyncHealth.thresholdMs(5))
    }

    @Test fun bootHistoryIsScopedToCurrentBoot() {
        health.bootReceived(true)
        health.bootReceived(false)
        health.serviceEvent("服务已创建")
        health.success(30)
        val before = health.summary()
        assertTrue(before.contains("解锁前"))
        assertTrue(before.contains("开机完成"))
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 5)
        val after = SyncHealth(app).summary()
        assertFalse(after.contains("本次开机事件"))
        assertTrue(after.contains("本次开机尚未成功"))
    }

    @Test fun serviceErrorDoesNotCountAsNetworkFailure() {
        health.serviceError(SecurityException("sensitive"))
        val summary = health.summary()
        assertTrue(summary.contains("SecurityException"))
        assertFalse(summary.contains("sensitive"))
        assertTrue(summary.contains("连续失败 0 次"))
    }

    @Test @Config(sdk = [33, 34]) fun distinguishesVivoCleanupFromInstallAndCrash() {
        val requested = ApplicationExitInfo.REASON_USER_REQUESTED
        assertEquals("清理器停止", SyncHealth.exitLabel(requested, "stop due to single-cleaner"))
        assertEquals("应用安装或更新", SyncHealth.exitLabel(requested, "stop due to installPackageLI"))
        assertEquals("系统低内存回收", SyncHealth.exitLabel(ApplicationExitInfo.REASON_LOW_MEMORY, null))
        assertEquals("Java / Kotlin 崩溃", SyncHealth.exitLabel(ApplicationExitInfo.REASON_CRASH, null))
        assertEquals("用户或系统请求停止", SyncHealth.exitLabel(requested, null))
    }

    @Test @Config(sdk = [28]) fun legacyExitHistoryDegradesGracefully() {
        assertTrue(health.previousExit().contains("系统不提供进程退出记录"))
    }
}
