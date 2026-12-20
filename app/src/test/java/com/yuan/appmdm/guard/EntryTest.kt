package com.yuan.appmdm.guard

import android.app.Application
import android.app.NotificationManager
import android.content.pm.PackageInstaller
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.ViewGroup
import android.widget.EditText
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], application = Application::class)
class EntryTest {
    private fun field(activity: MainActivity): EditText {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val root = content.getChildAt(0) as ViewGroup
        assertEquals(1, root.childCount)
        return root.getChildAt(0) as EditText
    }

    @Test fun emptyFieldDoesNotFocusOrStartAnything() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val input = field(activity)
        assertFalse(input.hasFocus())
        assertNull(input.hint)
        assertEquals("", input.text.toString())
        assertFalse(input.isSaveEnabled)
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
        controller.pause().stop().destroy()
    }

    @Test fun onlyExactPasswordOpensPrivateConsole() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val input = field(activity)
        input.requestFocus()
        for (wrong in listOf("2","00","10","0x"," 0")) {
            input.setText(wrong)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(shadowOf(activity).nextStartedActivity)
        }
        input.setText("0")
        shadowOf(Looper.getMainLooper()).idle()
        val next = shadowOf(activity).nextStartedActivity
        assertEquals(ComponentName(activity, ConsoleActivity::class.java), next.component)
        assertFalse(activity.packageManager.getActivityInfo(next.component!!, 0).exported)
        assertEquals("", input.text.toString())
        assertNull(shadowOf(activity).nextStartedActivity)
        controller.pause().stop().restart().start().resume()
        assertFalse(field(activity).hasFocus())
        controller.pause().stop().destroy()
    }

    @Test fun deepLinkAndNotificationCannotSkipGate() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("deviceguard://escape"))
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        val activity = controller.get()
        assertNull(shadowOf(activity).nextStartedActivity)
        val input = field(activity)
        input.requestFocus()
        input.setText("8")
        controller.newIntent(Intent().putExtra(ScreenShareService.EXTRA_REQUEST_ID, "request-id"))
        assertEquals("", input.text.toString())
        assertFalse(input.hasFocus())
        assertNull(shadowOf(activity).nextStartedActivity)
        input.requestFocus()
        input.setText("0")
        shadowOf(Looper.getMainLooper()).idle()
        val next = shadowOf(activity).nextStartedActivity
        assertEquals("request-id", next.getStringExtra(ScreenShareService.EXTRA_REQUEST_ID))
        assertNull(next.data)
        controller.pause().stop().destroy()
    }

    @Test fun consoleFinishesOnBackgroundOrRestoration() {
        val restored = Robolectric.buildActivity(ConsoleActivity::class.java).create(Bundle())
        assertTrue(restored.get().isFinishing)
        restored.destroy()
        val controller = Robolectric.buildActivity(ConsoleActivity::class.java).setup()
        controller.pause().stop()
        assertTrue(controller.get().isFinishing)
        controller.destroy()
    }

    @Test fun updateBroadcastsAndStaleAlarmDoNotLaunchForegroundServiceOrPrompt() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.POST_NOTIFICATIONS)
        val receiver = GuardReceiver()
        val manager = app.getSystemService(NotificationManager::class.java)
        SyncHealth.running = false
        receiver.onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        receiver.onReceive(app, Intent("${app.packageName}.ACTION_INSTALL_RESULT")
            .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS))
        receiver.onReceive(app, Intent("${app.packageName}.ACTION_WATCHDOG"))
        assertNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(app).nextStartedActivity)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun malformedHeaderDoesNotCrash() {
        val app = RuntimeEnvironment.getApplication()
        val config = GuardConfig(app)
        config.deviceSecret = "invalid\nheader"
        config.apiUrl = "https://test.invalid/"
        assertNull(runBlocking { LocationCollector(app).postDevice(config, "device_sync", JSONObject()) })
        assertTrue(SyncHealth(app).summary().contains("密钥格式无效"))
    }

    @Test fun crashDetailsOmitMessagesAndKeepFrame() {
        val app = RuntimeEnvironment.getApplication()
        val error = IllegalStateException("private", IllegalArgumentException("sensitive"))
        CrashDetails.record(app, error)
        val data = CrashDetails.read(app)!!
        assertEquals("java.lang.IllegalArgumentException", data.getString("type"))
        assertTrue(data.getString("frames").contains("EntryTest.kt"))
        assertFalse(data.toString().contains("sensitive"))
        assertFalse(data.toString().contains("private"))
    }
}
