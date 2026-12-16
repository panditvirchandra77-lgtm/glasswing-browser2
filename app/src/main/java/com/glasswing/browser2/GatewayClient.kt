package com.glasswing.browser2

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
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
 */
class GatewayClient(
    private val ctx: Context,
    private val handler: CommandHandler,
    private val onLog: (String) -> Unit
) {
    private var ws: WebSocket? = null

    private val http = OkHttpClient.Builder()
        // Funnel/Tailscale TLS proxy negotiates h2 and drops the WS upgrade -> pin HTTP/1.1.
        .protocols(listOf(Protocol.HTTP_1_1))
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build()

    fun connect() {
        val base = Config.gatewayUrl(ctx)
        if (base.isBlank()) { onLog("No gateway URL set"); return }
        val token = Config.gatewayToken(ctx)
        val url = wsUrl(base)
        onLog("Connecting: $url")
        val req = Request.Builder()
            .url(url)
            .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
            .build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(socket: WebSocket, response: Response) {
                onLog("WS open")
                socket.send(JSONObject().put("hello", "glasswing-browser").toString())
            }
            override fun onMessage(socket: WebSocket, text: String) = handleCommand(socket, text)
            override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                onLog("WS fail: ${t.message}")
            }
            override fun onClosed(socket: WebSocket, code: Int, reason: String) {
                onLog("WS closed: $code $reason")
            }
        })
    }

    fun disconnect() { ws?.close(1000, "bye"); ws = null }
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
