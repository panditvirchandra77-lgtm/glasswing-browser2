package com.glasswing.browser2

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Live voice commentary + on-screen narration for the combo app.
 *
 * The agent (Glasswing brain) sends `narration` events with a text line. We
 * speak it out loud (TTS) and append it to the on-screen feed so the user both
 * hears and sees what the brain is doing. A single toggle (narration on/off)
 * controls whether commentary is spoken; the feed always reflects the latest
 * lines while the feed view is visible.
 */
object Narration {
    private const val TAG = "GlasswingBrowser2"
    private const val MAX_FEED = 8

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var enabled = true

    /** Latest feed lines, newest last. UI thread reads this. */
    private val feed = CopyOnWriteArrayList<String>()

    /** Called on the main thread when a new line is appended. */
    @Volatile var onFeed: (() -> Unit)? = null

    fun init(ctx: Context) {
        if (tts != null) return
        tts = TextToSpeech(ctx.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                tts?.language = Locale.forLanguageTag("hi-IN")
                Log.d(TAG, "TTS ready (hi-IN)")
            } else {
                Log.w(TAG, "TTS init failed: $status")
            }
        }
    }

    fun shutdown() {
        tts?.stop(); tts?.shutdown(); tts = null; ready = false
    }

    fun setEnabled(on: Boolean) { enabled = on; if (!on) tts?.stop() }
    fun isEnabled(): Boolean = enabled

    fun lines(): List<String> = feed.toList()

    /**
     * Append a commentary line. If [speak] and narration is enabled, read it aloud.
     * Must be called off the main thread is fine; UI callback is posted by caller.
     */
    fun narrate(text: String, speak: Boolean = true) {
        val t = text.trim()
        if (t.isEmpty()) return
        feed.add(t)
        while (feed.size > MAX_FEED) feed.removeAt(0)
        if (speak && enabled) {
            val engine = tts
            if (engine != null && ready) {
                engine.speak(t, TextToSpeech.QUEUE_ADD, null, "gw2-${System.nanoTime()}")
            } else {
                Log.d(TAG, "TTS not ready; queued text only in feed: ${t.take(40)}")
            }
        }
        onFeed?.invoke()
    }

    fun clear() { feed.clear(); onFeed?.invoke() }
}
