package com.glasswing.browser2

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager

/**
 * App configuration. Gateway host/port/token are user-editable in the settings screen.
 */
object Config {
    private fun prefs(ctx: Context): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(ctx)

    fun gatewayUrl(ctx: Context): String =
        prefs(ctx).getString("gateway_url", "") ?: ""

    fun gatewayToken(ctx: Context): String =
        prefs(ctx).getString("gateway_token", "") ?: ""

    /** Gemini API key (optional) for the built-in Gemini voice/brain core. */
    fun geminiKey(ctx: Context): String =
        prefs(ctx).getString("gemini_key", "") ?: ""

    // Origins where window.glasswing must be absent / re-nulled (sensitive portals).
    // Comma separated host substrings.
    fun sensitiveHosts(ctx: Context): List<String> =
        (prefs(ctx).getString("sensitive_hosts", DEFAULT_SENSITIVE) ?: DEFAULT_SENSITIVE)
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }

    /** Experimental WS transport; off until the gateway speaks our simple JSON protocol. */
    fun useWs(ctx: Context): Boolean = prefs(ctx).getBoolean("use_ws", false)

    fun deviceUa(ctx: Context): String =
        prefs(ctx).getString("device_ua", SYSTEM_UA) ?: SYSTEM_UA

    const val DEFAULT_SENSITIVE = "epfindia.gov.in,epfo.gov.in,passportindia.gov.in,incometax.gov.in,onlineservices.nsdl.com"

    /** Real Chrome UA — browser (not WebView) signature, per spec. */
    val SYSTEM_UA: String by lazy {
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}
