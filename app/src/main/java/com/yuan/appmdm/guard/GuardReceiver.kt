package com.yuan.appmdm.guard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class GuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            // Both callbacks can arrive for one update. MIUI can accept the service
            // request but refuse promotion, then kill the process asynchronously.
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "${context.packageName}.ACTION_INSTALL_RESULT" -> return

            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                SyncHealth(context).bootReceived(locked = intent.action == Intent.ACTION_LOCKED_BOOT_COMPLETED)
                val config = GuardConfig(context)
                config.applyDeviceOwnerPolicies()
                config.applyLauncherIconVisibility(config.showIcon)
                TrackerService.start(context, refreshInventory = true)
            }
            "${context.packageName}.ACTION_WATCHDOG" -> {
                // A stale alarm from the replaced package must not cold-start a service.
                if (SyncHealth.running) TrackerService.start(context, wake = true)
            }
        }
    }
}
