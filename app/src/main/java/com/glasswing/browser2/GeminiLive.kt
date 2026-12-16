package com.glasswing.browser2

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini Live (bidiGenerateContent) real-time voice core.
 *
 * Mirrors the Ranbhoomi Shatranj "Kore" pattern: mic PCM -> Live WS, the model
 * calls browser tools (navigate/click/fill/type/query), we execute them through
 * CommandBus and reply, and Gemini streams AUDIO back which we play. On-screen
 * transcriptions feed Narration.
 */
object GeminiLive {
    private const val TAG = "GeminiLive"
    private const val WS = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    private const val MODEL = "gemini-3.1-flash-live-preview"
    private const val VOICE = "Kore"
    private const val SAMPLE_RATE = 16000

    @Volatile private var ws: WebSocket? = null
    private var mic: AudioRecord? = null
    private var micThread: Thread? = null
    @Volatile private var running = AtomicBoolean(false)
    private var track: AudioTrack? = null
    private val main = Handler(Looper.getMainLooper())

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // stream indefinitely
            .build()
    }

    fun isRunning() = running.get()

    @SuppressLint("MissingPermission")
    fun start(ctx: Context, key: String, onFeed: (String) -> Unit) {
        if (running.getAndSet(true)) return
        onFeed("Gemini Live connecting...")
        val req = Request.Builder().url("$WS?key=${java.net.URLEncoder.encode(key, "UTF-8")}").build()
        val sock = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "WS open")
                webSocket.send(setupJson().toString())
                startMic(ctx, onFeed)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                handle(text, onFeed)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WS fail: ${t.message}")
                if (running.getAndSet(false)) stopMic()
                main.post { onFeed("Gemini Live error: ${t.message}") }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (running.getAndSet(false)) stopMic()
            }
        })
        ws = sock
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try { ws?.close(1000, "bye") } catch (_: Exception) {}
        ws = null
        stopMic()
    }

    private fun setupJson(): JSONObject {
        val tools = JSONArray()
        fun decl(name: String, desc: String, props: JSONObject, req: JSONArray) {
            tools.put(JSONObject()
                .put("name", name)
                .put("description", desc)
                .put("parameters", JSONObject().put("type", "OBJECT").put("properties", props).put("required", req)))
        }
        decl("navigate", "Open a URL in the browser", JSONObject().put("url", JSONObject().put("type", "STRING")), JSONArray().put("url"))
        decl("click", "Tap an element by CSS selector", JSONObject().put("selector", JSONObject().put("type", "STRING")), JSONArray().put("selector"))
        decl("clickText", "Tap an element containing visible text", JSONObject().put("text", JSONObject().put("type", "STRING")), JSONArray().put("text"))
        decl("fill", "Set a form field value by selector", JSONObject()
            .put("selector", JSONObject().put("type", "STRING"))
            .put("value", JSONObject().put("type", "STRING")), JSONArray().put("selector").put("value"))
        decl("type", "Type text into a focused field", JSONObject().put("text", JSONObject().put("type", "STRING")), JSONArray().put("text"))
        decl("query", "Read text of the first element matching selector", JSONObject().put("selector", JSONObject().put("type", "STRING")), JSONArray().put("selector"))
        decl("dump", "Dump visible page text", JSONObject(), JSONArray())

        return JSONObject().put("setup", JSONObject()
            .put("model", "models/$MODEL")
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject()
                    .put("voiceConfig", JSONObject()
                        .put("prebuiltVoiceConfig", JSONObject().put("voiceName", VOICE)))))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(
                JSONObject().put("text",
                    "You are Glasswing, Jeetu's AI browser assistant on his phone. " +
                    "You hear his voice, use the browser tools to act on the current page " +
                    "(navigate/click/clickText/fill/type/query/dump), and reply briefly in Hindi/Hinglish. " +
                    "Never invent a URL or send credentials. If a tool result is empty, say so and ask."))))
            .put("tools", JSONObject().put("functionDeclarations", tools))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject()))
    }

    private fun handle(text: String, onFeed: (String) -> Unit) {
        val m = try { JSONObject(text) } catch (_: Exception) { return }
        if (m.has("setupComplete")) {
            main.post { onFeed("Gemini Live ready — bolo") }
            return
        }
        val sc = m.optJSONObject("serverContent")
        if (sc != null) {
            val modelTurn = sc.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts") ?: JSONArray()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                val data = p.optJSONObject("inlineData") ?: continue
                val b64 = data.optString("data", "")
                if (b64.isNotEmpty()) playPcm(Base64.decode(b64, Base64.DEFAULT))
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                main.post { onFeed("🗣 $it") }
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                main.post { onFeed("👤 $it") }
            }
        }
        val tc = m.optJSONObject("toolCall") ?: return
        val calls = tc.optJSONArray("functionCalls") ?: return
        val resp = JSONArray()
        for (i in 0 until calls.length()) {
            val c = calls.optJSONObject(i) ?: continue
            val id = c.optString("id", "")
            val name = c.optString("name", "")
            val args = c.optJSONObject("args") ?: JSONObject()
            val result = try { runTool(name, args) } catch (e: Exception) { "error:${e.message}" }
            resp.put(JSONObject().put("id", id).put("name", name)
                .put("response", JSONObject().put("result", result)))
        }
        ws?.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", resp)).toString())
    }

    private fun runTool(name: String, args: JSONObject): Any? {
        return when (name) {
            "navigate" -> CommandBus.execute("navigate", JSONObject().put("url", args.optString("url", "")))
            "click" -> CommandBus.execute("dom.click", JSONObject().put("selector", args.optString("selector", "")))
            "clickText" -> CommandBus.execute("dom.clickText", JSONObject().put("text", args.optString("text", "")))
            "fill" -> CommandBus.execute("dom.fill", JSONObject()
                .put("selector", args.optString("selector", "")).put("value", args.optString("value", "")))
            "type" -> CommandBus.execute("dom.fill", JSONObject()
                .put("selector", args.optString("selector", "input")).put("value", args.optString("text", "")))
            "query" -> CommandBus.execute("dom.query", JSONObject().put("selector", args.optString("selector", "")))
            "dump" -> CommandBus.execute("dom.dump", JSONObject())
            else -> "unknown tool: $name"
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMic(ctx: Context, onFeed: (String) -> Unit) {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBuf, SAMPLE_RATE / 2)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        } catch (e: Exception) { Log.w(TAG, "AudioRecord: ${e.message}"); main.post { onFeed("Mic error: ${e.message}") }; return }
        mic = rec
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); mic = null; main.post { onFeed("Mic init failed") }; return }
        rec.startRecording()
        micThread = Thread {
            val buf = ByteArray(bufSize)
            while (running.get()) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    val chunk = ByteArray(n)
                    System.arraycopy(buf, 0, chunk, 0, n)
                    ws?.send(JSONObject().put("realtimeInput", JSONObject()
                        .put("mediaChunks", JSONArray().put(JSONObject()
                            .put("mimeType", "audio/pcm;rate=$SAMPLE_RATE")
                            .put("data", Base64.encodeToString(chunk, Base64.NO_WRAP))))).toString())
                }
            }
        }.apply { name = "gemini-mic"; isDaemon = true; start() }
    }

    private fun stopMic() {
        micThread?.let { if (it.isAlive) it.interrupt() }
        micThread = null
        try { mic?.stop() } catch (_: Exception) {}
        try { mic?.release() } catch (_: Exception) {}
        mic = null
        try { track?.stop() } catch (_: Exception) {}
        try { track?.release() } catch (_: Exception) {}
        track = null
    }

    private fun playPcm(pcm: ByteArray) {
        if (track == null) {
            val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack(AudioManager.STREAM_MUSIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, SAMPLE_RATE), AudioTrack.MODE_STREAM)
            t.play()
            track = t
        }
        track?.write(pcm, 0, pcm.size)
    }
}
