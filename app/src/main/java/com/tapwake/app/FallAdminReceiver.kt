package com.tapwake.app

import android.app.admin.DeviceAdminReceiver
import android.content.Context

class FallAdminReceiver : DeviceAdminReceiver() {
    companion object {
        fun getComponentName(context: Context): android.content.ComponentName =
            android.content.ComponentName(context, FallAdminReceiver::class.java)
    }
}