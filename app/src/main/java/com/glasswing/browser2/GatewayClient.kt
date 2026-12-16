package com.glasswing.browser2

import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.TimeUnit

/**
 * Persistent WebSocket client: app -> agent gateway.
 *
 * Protocol (JSON lines, both directions):
 *   Agent -> app   {"id":"<reqId>","cmd":"<name>","args":{...}}
 *   app   -> agent {"id":"<reqId>","ok":true|false,"result":...,"error":"..."}
 *
 * Commands: dom.query, dom.click, dom.fill, page.info, page.text, page.goto,
 *           input.tap, input.scroll, input.type, screen.screenshot, screen.mirror.start,
 *           screen.mirror.stop, mic.start, mic.stop, probe.run, ping
 *
 * Resilience: auto-reconnect with backoff on any failure/close, plus a JSON
 * heartbeat every 15s so the tunnel stays warm and dead links are detected fast.
 */
class GatewayClient(
    private val ctx: Context,
    private val handler: CommandHandler,
    private val onLog: (String) -> Unit
) {
    private var ws: WebSocket? = null
    private val main = Handler(Looper.getMainLooper())
    private var heartbeat: Timer? = null
    @Volatile private var stopped = false
    private var retries = 0

    private val http = OkHttpClient.Builder()
        // Funnel/Tailscale TLS proxy negotiates h2 and drops the WS upgrade -> pin HTTP/1.1.
        .protocols(listOf(Protocol.HTTP_1_1))
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build()

    fun connect() {
        if (stopped) return
        val base = Config.gatewayUrl(ctx)
        if (base.isBlank()) { onLog("No gateway URL set"); return }
        val token = Config.gatewayToken(ctx)
        val url = wsUrl(base)
        onLog("Connecting: $url (try ${retries + 1})")
        val req = Request.Builder()
            .url(url)
            .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
            .build()
        try {
            ws = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(socket: WebSocket, response: Response) {
                    retries = 0
                    onLog("WS open")
                    socket.send(JSONObject().put("hello", "glasswing-browser").toString())
                    startHeartbeat(socket)
                }
                override fun onMessage(socket: WebSocket, text: String) = handleCommand(socket, text)
                override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                    onLog("WS fail: ${t.message}")
                    stopHeartbeat()
                    scheduleReconnect()
                }
                override fun onClosed(socket: WebSocket, code: Int, reason: String) {
                    onLog("WS closed: $code $reason")
                    stopHeartbeat()
                    scheduleReconnect()
                }
            })
        } catch (e: Exception) {
            onLog("connect err: ${e.message}")
            scheduleReconnect()
        }
    }

    private fun startHeartbeat(socket: WebSocket) {
        stopHeartbeat()
        heartbeat = Timer("gw-hb", true).also { t ->
            t.scheduleAtFixedRate(object : TimerTask() {
                override fun run() {
                    try { if (ws === socket) socket.send("{\"cmd\":\"ping\"}") } catch (_: Exception) {}
                }
            }, 15000, 15000)
        }
    }

    private fun stopHeartbeat() { heartbeat?.cancel(); heartbeat = null }

    private fun scheduleReconnect() {
        if (stopped) return
        val delay = (minOf(retries, 5) + 1) * 2000L  // 2,4,6,8,10,10...s
        retries++
        onLog("reconnect in ${delay}ms (try $retries)")
        main.postDelayed({ if (!stopped) connect() }, delay)
    }

    fun disconnect() {
        stopped = true
        stopHeartbeat()
        ws?.close(1000, "bye")
        ws = null
    }
    fun isConnected(): Boolean = ws != null

    private fun wsUrl(base: String): String {
        var u = base.trim()
        u = when {
            u.startsWith("https://") -> "wss://" + u.removePrefix("https://")
            u.startsWith("http://") -> "ws://" + u.removePrefix("http://")
            u.startsWith("ws://") || u.startsWith("wss://") -> u
            else -> "wss://$u"
        }
        if (!u.endsWith("/openclaw") && !u.contains("/openclaw")) u = u.trimEnd('/') + "/openclaw"
        return u
    }

    private fun handleCommand(socket: WebSocket, text: String) {
        val reply: JSONObject
        try {
            val o = JSONObject(text)
            val id = o.optString("id", "")
            val cmd = o.optString("cmd", "")
            val args = o.optJSONObject("args") ?: JSONObject()
            reply = try {
                val result = handler.execute(cmd, args)
                JSONObject().put("id", id).put("ok", true).put("result", result)
            } catch (e: Exception) {
                JSONObject().put("id", id).put("ok", false).put("error", e.message ?: e.toString())
            }
        } catch (e: Exception) {
            onLog("bad cmd: ${e.message}")
            return
        }
        socket.send(reply.toString())
    }
}
