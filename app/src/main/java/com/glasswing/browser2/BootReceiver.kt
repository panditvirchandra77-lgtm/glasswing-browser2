package com.glasswing.browser2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restart the agent link after reboot / app update (specialUse FGS is allowed from BOOT_COMPLETED). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (Config.gatewayUrl(ctx).isBlank()) return
        try { AgentService.start(ctx) } catch (_: Exception) {}
    }
}
