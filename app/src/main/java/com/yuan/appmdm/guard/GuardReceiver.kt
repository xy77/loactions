package com.yuan.appmdm.guard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

class GuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val config = GuardConfig(context)

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                config.applyDeviceOwnerPolicies()
                config.applyLauncherIconVisibility(config.showIcon)
                runCatching { TrackerService.start(context, refreshInventory = true) }
            }
            "${context.packageName}.ACTION_WATCHDOG" -> runCatching { TrackerService.start(context, wake = true) }
            "${context.packageName}.ACTION_INSTALL_RESULT" -> {
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                if (status == PackageInstaller.STATUS_SUCCESS) {
                    TrackerService.start(context)
                }
            }
        }
    }
}
