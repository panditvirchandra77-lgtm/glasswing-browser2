package com.glasswing.browser2

import android.webkit.WebView

/**
 * Hides / removes window.glasswing on sensitive origins.
 *
 * Spec item 11: keep window.glasswing absent or re-nulled on sensitive origins.
 * We (a) do not inject the bridge on those hosts and (b) actively null any
 * leftover from a prior navigation.
 */
object SensitiveGuard {
    fun apply(view: WebView, url: String, sensitive: List<String>) {
        val host = hostOf(url)
        val isSensitive = sensitive.any { host.contains(it, ignoreCase = true) }
        if (isSensitive) {
            view.evaluateJavascript(
                "(function(){ try{ delete window.glasswing; }catch(e){} window.glasswing = undefined; })();",
                null
            )
        }
    }

    fun isSensitive(url: String, sensitive: List<String>): Boolean {
        val host = hostOf(url)
        return sensitive.any { host.contains(it, ignoreCase = true) }
    }

    private fun hostOf(url: String): String = try {
        android.net.Uri.parse(url).host ?: ""
    } catch (e: Exception) { "" }
}
