package com.yuan.appmdm.guard

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent

class YuanDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        GuardConfig(context).applyDeviceOwnerPolicies()
        TrackerService.start(context)
    }
}
