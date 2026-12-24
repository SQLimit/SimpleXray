package com.simplexray.an.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Credential-protected settings are available after the first unlock. */
class WifiMonitorReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val source = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> "boot"
            Intent.ACTION_MY_PACKAGE_REPLACED -> "update"
            else -> return
        }
        WifiVpnMonitorService.recover(context, source)
    }
}
