package com.glasswing.browser2

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Process-wide command router. The transports (HTTP poll, WebSocket) live in
 * AgentService and survive the Activity; the WebView executor (MainActivity)
 * attaches/detaches here. If no executor is attached when a command arrives,
 * we bring MainActivity to the front and wait for it to attach.
 */
object CommandBus {
    private val lock = ReentrantLock()
    private val attached = lock.newCondition()
    @Volatile private var handler: CommandHandler? = null
    @Volatile var appCtx: Context? = null

    fun attach(h: CommandHandler) = lock.withLock { handler = h; attached.signalAll() }
    fun detach(h: CommandHandler) = lock.withLock { if (handler === h) handler = null }
    fun isAttached() = handler != null

    /** Must be called off the main thread (executors block on UI latches). */
    fun execute(cmd: String, args: JSONObject): Any? {
        // Service-level commands that need no WebView.
        when (cmd) {
            "ping" -> return "pong"
            // Live voice commentary + on-screen narration (Glasswing brain events).
            "narration" -> {
                Narration.narrate(args.optString("text", ""), args.optBoolean("speak", true))
                return JSONObject().put("ok", true)
            }
            "narration.clear" -> { Narration.clear(); return JSONObject().put("ok", true) }
            "narration.on" -> { Narration.setEnabled(args.optBoolean("on", true)); return JSONObject().put("ok", true) }
            "agent.status" -> return JSONObject()
                .put("ui_attached", isAttached())
                .put("mirror", MirrorService.isRunning)
                .put("a11y", UiAccessibilityService.isRunning)
            // v1.5: fast ref-addressed UI control via the accessibility service
            // (no uiautomator dump, no coordinate taps). Works with any app.
            "ui.snap" -> {
                val s = UiAccessibilityService.instance
                    ?: throw IllegalStateException("accessibility service not enabled (settings > accessibility)")
                return JSONArray(s.snapJson())
            }
            "ui.tap" -> {
                val s = UiAccessibilityService.instance
                    ?: throw IllegalStateException("accessibility service not enabled")
                return s.tapRef(args.optString("ref", ""))
            }
            "ui.type" -> {
                val s = UiAccessibilityService.instance
                    ?: throw IllegalStateException("accessibility service not enabled")
                return s.typeRef(args.optString("ref", ""), args.optString("text", ""))
            }
            "ui.back", "ui.home" -> {
                val s = UiAccessibilityService.instance
                    ?: throw IllegalStateException("accessibility service not enabled")
                return s.global(cmd.substringAfter("ui."))
            }
        }
        var h = handler
        if (h == null) {
            bringToFront()
            lock.withLock {
                var waited = 0L
                while (handler == null && waited < 12_000) {
                    attached.await(500, TimeUnit.MILLISECONDS); waited += 500
                }
                h = handler
            }
        }
        val exec = h ?: throw IllegalStateException(
            "browser UI not available (grant 'Display over other apps' so the app can reopen itself)")
        return exec.execute(cmd, args)
    }

    private fun bringToFront() {
        val ctx = appCtx ?: return
        try {
            ctx.startActivity(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } catch (e: Exception) {
            Log.w("GlasswingBrowser", "bringToFront blocked: ${e.message}")
        }
    }
}
