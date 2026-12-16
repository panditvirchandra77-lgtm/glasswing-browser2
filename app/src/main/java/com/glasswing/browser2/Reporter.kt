package com.glasswing.browser2

import android.content.Context
import android.os.Build
import android.provider.Settings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * HTTP fallback channel: browser app -> agent bridge.
 *
 * The OpenClaw gateway's /openclaw WebSocket speaks the node-handshake protocol,
 * which this simple client cannot complete. So we additionally report every page
 * (and poll for queued commands) over plain HTTP to the bridge endpoint derived
 * from the configured gateway URL:
 *
 *   gateway  https://host:8443/gw         ->  bridge  https://host:8443/gw-app/report
 *
 * Endpoints (see combined_server.py):
 *   POST {bridge}/report   {event,url,title,device,ua}
 *   GET  {bridge}/poll?device=<id>  -> {commands:[...]}
 */
object Reporter {
    /** Server hold time for long-poll. Keep under Funnel's idle timeout. */
    const val LONGPOLL_S = 25L
    const val MIN_GAP_MS = 400L

    // Uploads/reports (frames, screenshots, results). Own connection pool so a big
    // frame upload can never sit in front of the command channel.
    private val http = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    // Command channel: long-poll. HTTP/1.1 pinned (Funnel h2 multiplexing = head-of-line
    // blocking behind uploads), dedicated pool, read timeout > server hold time.
    private val cmdHttp = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(1, 60, TimeUnit.SECONDS))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(LONGPOLL_S + 15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val resultExec = Executors.newSingleThreadExecutor { r -> Thread(r, "gw-result").also { it.isDaemon = true } }

    private val JSON = "application/json; charset=utf-8".toMediaType()
    @Volatile private var started = false

    fun deviceId(ctx: Context): String {
        val prefs = ctx.getSharedPreferences("gw_device", Context.MODE_PRIVATE)
        var id = prefs.getString("id", null)
        if (id.isNullOrBlank()) {
            val androidId = try {
                Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
            } catch (e: Exception) { null }
            id = (androidId ?: "dev") + "-" + Integer.toHexString((Build.MODEL + Build.DEVICE).hashCode())
            prefs.edit().putString("id", id).apply()
        }
        return id
    }

    /** https://host:8443/gw  ->  https://host:8443/gw-app */
    private fun bridgeBase(ctx: Context): String {
        var u = Config.gatewayUrl(ctx).trim()
        if (u.isBlank()) return ""
        u = u.trimEnd('/')
        if (u.endsWith("/gw")) u = u.removeSuffix("/gw") + "/gw-app"
        else if (!u.endsWith("/gw-app")) u = u + "/gw-app"
        return u
    }

    fun report(ctx: Context, event: String, url: String, title: String) {
        val base = bridgeBase(ctx)
        if (base.isBlank()) return
        val body = JSONObject()
            .put("event", event)
            .put("url", url)
            .put("title", title.take(200000))
            .put("device", deviceId(ctx))
            .put("ua", Config.deviceUa(ctx))
            .toString()
        try {
            val req = Request.Builder().url("$base/report").post(body.toRequestBody(JSON)).build()
            http.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {}
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.close()
                }
            })
        } catch (e: Exception) {
            // best effort
        }
    }

    /** Upload a full screenshot (data URL or raw base64) to the bridge, uncapped. */
    fun uploadScreenshot(ctx: Context, dataUrl: String) {
        val base = bridgeBase(ctx)
        if (base.isBlank() || dataUrl.isBlank()) return
        try {
            val body = JSONObject().put("image", dataUrl).put("device", deviceId(ctx)).toString()
            val req = Request.Builder().url("$base/screenshot")
                .post(body.toRequestBody(JSON)).build()
            http.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {}
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.close()
                }
            })
        } catch (e: Exception) {
        }
    }

    /**
     * Long-poll loop for agent-queued commands. onCommand runs on this thread (off UI).
     * Server holds GET /poll?wait=N until a command is queued (or N seconds pass), so a
     * command reaches the phone in ~one network RTT instead of up to POLL_MS + stall.
     * Old servers that ignore `wait` still work: an empty instant reply backs off MIN_GAP_MS.
     */
    fun startPolling(ctx: Context, onCommand: (JSONObject) -> Unit) {
        if (started) return
        started = true
        val t = Thread({
            var backoff = 1000L
            while (started && Thread.currentThread() === pollThread) {
                val base = bridgeBase(ctx)
                if (base.isBlank()) { Thread.sleep(3000); continue }
                val t0 = System.currentTimeMillis()
                try {
                    val dev = deviceId(ctx)
                    val req = Request.Builder().url("$base/poll?device=$dev&wait=$LONGPOLL_S").get().build()
                    var got = 0
                    cmdHttp.newCall(req).execute().use { resp ->
                        val text = resp.body?.string() ?: ""
                        val arr: JSONArray = (if (text.isNotBlank()) JSONObject(text).optJSONArray("commands") else null) ?: JSONArray()
                        got = arr.length()
                        for (i in 0 until arr.length()) onCommand(arr.getJSONObject(i))
                    }
                    backoff = 1000L
                    if (got == 0 && System.currentTimeMillis() - t0 < MIN_GAP_MS) Thread.sleep(MIN_GAP_MS)
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    try { Thread.sleep(backoff) } catch (_: InterruptedException) { break }
                    backoff = (backoff * 2).coerceAtMost(8000L)
                }
            }
        }, "gw-poll")
        t.isDaemon = true
        pollThread = t
        t.start()
    }

    fun stopPolling() {
        started = false; pollThread?.interrupt(); pollThread = null
    }

    /** Send a command result to the bridge (POST /result), falling back to /report. */
    fun postResult(ctx: Context, id: String, payload: JSONObject) {
        val base = bridgeBase(ctx); if (base.isBlank()) return
        resultExec.execute {
            val dev = deviceId(ctx)
            val body = JSONObject(payload.toString()).put("id", id).put("device", dev).toString().take(400000)
            try {
                http.newCall(Request.Builder().url("$base/result").post(body.toRequestBody(JSON)).build()).execute().use { r ->
                    if (r.code == 404) report(ctx, "result", "id=$id", payload.toString().take(200000))
                }
            } catch (e: Exception) {
                report(ctx, "result", "id=$id", payload.toString().take(200000))
            }
        }
    }

    @Volatile private var pollThread: Thread? = null

    /** Mirror frame upload (JPEG bytes). Synchronous; call from the mirror thread. Drops on failure. */
    fun uploadFrame(ctx: Context, jpeg: ByteArray): Boolean {
        val base = bridgeBase(ctx)
        if (base.isBlank()) return false
        return try {
            val b64 = android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)
            val body = JSONObject().put("image", "data:image/jpeg;base64,$b64")
                .put("device", deviceId(ctx)).put("kind", "mirror").put("t", System.currentTimeMillis()).toString()
            val req = Request.Builder().url("$base/screenshot").post(body.toRequestBody(JSON)).build()
            http.newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) { false }
    }
}
