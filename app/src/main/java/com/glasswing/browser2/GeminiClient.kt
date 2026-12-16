package com.glasswing.browser2

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Minimal Gemini client (Generative Language API).
 *
 * Used by the "Gemini core" voice/brain path: text generation via generateContent.
 * The API key is stored in app settings (Config.geminiKey) and never baked into
 * the APK. Voice streaming (Live/BidiGenerateContent) plugs in on top of this
 * once a key with billing/free-tier access is confirmed.
 */
object GeminiClient {
    private const val TAG = "Gemini"
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
    private val jsonType = "application/json".toMediaType()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /** Call generateContent, return the first candidate text or null. */
    fun generate(ctx: Context, prompt: String, model: String = "gemini-3.1-flash-live-preview"): String? {
        val key = Config.geminiKey(ctx)
        if (key.isBlank()) return null
        val body = JSONObject()
            .put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            ))
        val req = Request.Builder()
            .url("$BASE/models/$model:generateContent?key=$key")
            .post(body.toString().toRequestBody(jsonType))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    Log.w(TAG, "generateContent HTTP ${resp.code}: ${text.take(160)}")
                    return null
                }
                val j = JSONObject(text)
                j.getJSONArray("candidates")
                    .optJSONObject(0)?.getJSONObject("content")
                    ?.getJSONArray("parts")?.optJSONObject(0)
                    ?.optString("text", null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "generateContent error: ${e.message}")
            null
        }
    }
}
