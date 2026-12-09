package com.glasswing.browser2

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Keeps the CDP relay alive while the app is minimized or the screen is off:
 *  - foreground service (specialUse) so Android 14-16 does not freeze/kill the process,
 *  - PARTIAL_WAKE_LOCK + low-latency Wi-Fi lock so sockets keep answering,
 *  - watchdog: if Tailscale reconnects and tun0 gets a new IP (or the socket dies), rebind.
 */
class RelayService : Service() {

    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    @Volatile private var watching = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg()
        acquireLocks()
        if (relay?.running != true) startRelayFromPrefs(this)
        startWatchdog()
        return START_STICKY
    }

    override fun onDestroy() {
        watching = false
        relay?.stop(); relay = null
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifi?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CH, "Agent CDP relay", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n: Notification = Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Agent CDP relay ON")
            .setContentText(relay?.bindAddress?.let { "$it:${PORT}" } ?: "Tailscale ka wait")
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NID, n)
        }
    }

    private fun acquireLocks() {
        if (wake == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "glasswing:cdp-relay").apply {
                setReferenceCounted(false); acquire()
            }
        }
        if (wifi == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifi = wm.createWifiLock(mode, "glasswing:cdp-relay").apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun startWatchdog() {
        if (watching) return
        watching = true
        Thread({
            while (watching) {
                try { Thread.sleep(10_000) } catch (_: InterruptedException) { break }
                val ip = CdpRelay.tailscaleIp()
                val r = relay
                if (ip != null && (r == null || !r.running || r.bindAddress != ip)) {
                    Log.i(TAG, "rebind: old=${r?.bindAddress} new=$ip")
                    startRelayFromPrefs(this)
                    try { startFg() } catch (_: Exception) {}
                }
            }
        }, "cdp-relay-watchdog").apply { isDaemon = true }.start()
    }

    companion object {
        private const val TAG = "RelayService"
        private const val CH = "cdp_relay"
        private const val NID = 9222
        const val PORT = 9222

        @Volatile var relay: CdpRelay? = null
            private set

        /** (Re)starts the relay socket from saved prefs. Returns null on success, else an error. */
        @Synchronized
        fun startRelayFromPrefs(ctx: Context): String? {
            val prefs = ctx.getSharedPreferences("gw2", Context.MODE_PRIVATE)
            val token = prefs.getString("cdp_token", null)
                ?: CdpRelay.newToken().also { prefs.edit().putString("cdp_token", it).apply() }
            val allow = (prefs.getString("cdp_allow", "100.77.172.18") ?: "")
                .split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            relay?.stop()
            val r = CdpRelay(PORT, token, allow)
            val err = r.start()
            relay = if (err == null) r else null
            return err
        }

        fun start(ctx: Context): String? {
            val err = startRelayFromPrefs(ctx)
            if (err != null) return err
            val i = Intent(ctx, RelayService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            return null
        }

        fun stop(ctx: Context) {
            relay?.stop(); relay = null
            ctx.stopService(Intent(ctx, RelayService::class.java))
        }
    }
}
