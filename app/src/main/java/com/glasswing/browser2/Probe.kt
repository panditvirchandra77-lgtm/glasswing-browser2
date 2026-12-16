package com.glasswing.browser2

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.time.Duration

/**
 * Probe mode (spec priority from section 0): report what a target portal
 * actually returns — HTTP status, key headers (server, Akamai reference,
 * block page markers), so the block cause can be proven on the real phone net.
 */
object Probe {
    fun run(ctx: Context, url: String): JSONObject {
        val result = JSONObject()
            .put("url", url)
            .put("ua", Config.deviceUa(ctx))
        val client = OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(15))
            .readTimeout(Duration.ofSeconds(15))
            .build()
        try {
            val req = Request.Builder().url(url)
                .header("User-Agent", Config.deviceUa(ctx))
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-IN,en;q=0.9")
                .build()
            val resp = client.newCall(req).execute()
            result.put("status", resp.code)
            val h = resp.headers
            result.put("server", h.get("Server") ?: "")
            result.put("akamai_ref", h.get("Akamai-Grn") ?: h.get("X-Akamai-Transformed") ?: "")
            result.put("via", h.get("Via") ?: "")
            result.put("cf_ray", h.get("CF-RAY") ?: "")
            result.put("location", h.get("Location") ?: "")
            val body = resp.body?.string() ?: ""
            result.put("body_len", body.length)
            val markers = listOf("Access Denied", "blocked", "geo", "geoblock", "Reference #", "not available in your", "captcha", "cf-chl")
            val found = markers.filter { body.contains(it, ignoreCase = true) }
            result.put("block_markers", found.joinToString(","))
            result.put("snippet", body.take(600))
        } catch (e: Exception) {
            result.put("error", e.message ?: e.toString())
        }
        return result
    }
}
