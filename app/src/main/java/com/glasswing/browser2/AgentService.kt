package com.glasswing.browser2

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Long-lived foreground service that owns the agent link (HTTP poll + WS).
 * Keeps the process un-frozen while the browser is minimised, so commands
 * from the cloud agent are picked up and run against the (still alive) WebView.
 *
 * FGS type: specialUse (no time cap; dataSync is capped at 6h/day on targetSdk 35+).
 */
class AgentService : Service() {
    private var gateway: GatewayClient? = null
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "gw-cmd").also { it.isDaemon = true } }
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        CommandBus.appCtx = applicationContext
        goForeground()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_RECONNECT -> { Reporter.stopPolling(); if (Config.useWs(this)) reconnect() }
            else -> if (gateway == null && Config.useWs(this)) reconnect()
        }
        // Single transport: long-poll. (WS to /openclaw can't do the node handshake; off by default.)
        Reporter.startPolling(this) { cmd -> worker.execute { runQueued(cmd) } }
        if (wake == null) {
            // Partial wake lock only while the link is up; keeps poll ticking with screen off.
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "glasswing:agent").apply { setReferenceCounted(false); acquire() }
        }
        return START_STICKY
    }

    private fun reconnect() {
        gateway?.disconnect()
        gateway = GatewayClient(this, object : CommandHandler {
            override fun execute(cmd: String, args: JSONObject): Any? = CommandBus.execute(cmd, args)
        }) { msg -> Log.d("GlasswingBrowser", msg) }.also { it.connect() }
    }

    private fun runQueued(cmd: JSONObject) {
        val name = cmd.optString("cmd", cmd.optString("action", ""))
        if (name.isBlank()) return
        val args = cmd.optJSONObject("args") ?: JSONObject()
        val id = cmd.optString("id", "")
        val out = try {
            JSONObject().put("ok", true).put("result", CommandBus.execute(name, args) ?: JSONObject.NULL)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.toString())
        }
        if (id.isNotBlank()) Reporter.postResult(this, id, out)
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel(CH, "Agent link", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, AgentService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setContentTitle("Glasswing connected")
            .setContentText("Agent can send commands to this browser")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Disconnect", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else
            startForeground(NOTIF_ID, n)
    }

    override fun onDestroy() {
        isRunning = false
        gateway?.disconnect(); gateway = null
        Reporter.stopPolling()
        worker.shutdownNow()
        try { wake?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        const val CH = "gw_agent"
        const val NOTIF_ID = 2002
        const val ACTION_STOP = "com.glasswing.browser2.STOP"
        const val ACTION_RECONNECT = "com.glasswing.browser2.RECONNECT"
        @Volatile var isRunning = false

        fun start(ctx: Context, reconnect: Boolean = false) {
            val i = Intent(ctx, AgentService::class.java)
            if (reconnect) i.action = ACTION_RECONNECT
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }
}
