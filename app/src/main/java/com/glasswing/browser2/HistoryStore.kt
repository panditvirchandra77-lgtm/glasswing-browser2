package com.glasswing.browser2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Tiny persistent history (newest first, max 300). No Room/kapt needed. */
object HistoryStore {
    private const val KEY = "items"
    private const val MAX = 300
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("gw_history", Context.MODE_PRIVATE)

    fun add(ctx: Context, url: String, title: String) {
        if (url.isBlank() || url.startsWith("about:")) return
        val arr = list(ctx)
        val out = JSONArray()
        out.put(JSONObject().put("url", url).put("title", title).put("t", System.currentTimeMillis()))
        for (i in 0 until arr.length()) {
            if (out.length() >= MAX) break
            val o = arr.getJSONObject(i)
            if (o.optString("url") != url) out.put(o)
        }
        prefs(ctx).edit().putString(KEY, out.toString()).apply()
    }

    fun list(ctx: Context): JSONArray = try { JSONArray(prefs(ctx).getString(KEY, "[]")) } catch (e: Exception) { JSONArray() }
    fun clear(ctx: Context) = prefs(ctx).edit().remove(KEY).apply()
}
