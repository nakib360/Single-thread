package com.nakib.singlethread

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON" &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        if (!Prefs.enabled(context)) return
        // If VPN consent is still held (or Always-on VPN is set), we can
        // restart silently. Otherwise the user opens the app once.
        if (VpnService.prepare(context) == null) {
            runCatching { ThreadVpnService.start(context) }
        }
    }
}
