package com.glasswing.browser2

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Glasswing Browser 2: the same browser UI as Glasswing Browser, with the whole agent
 * layer removed (no bridge JS, no gateway, no command bus, no mirror, no mic, no
 * background service). Desktop site now really lays the page out at desktop width.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var container: FrameLayout
    private lateinit var urlBar: EditText
    private lateinit var statusView: TextView
    private lateinit var progress: ProgressBar
    private lateinit var tabsBtn: Button
    private lateinit var topBar: View

    private val tabs = mutableListOf<Tab>()
    private var current: Tab? = null
    private var nextTabId = 1
    private var fullScreen = false

    private val prefs by lazy { getSharedPreferences("gw2", Context.MODE_PRIVATE) }
    private var desktopDefault: Boolean
        get() = prefs.getBoolean("desktop_default", false)
        set(v) { prefs.edit().putBoolean("desktop_default", v).apply() }

    private val home = "https://www.google.com"

    // ---- agent CDP relay (off by default) ----
    private var relay: CdpRelay?
        get() = RelayService.relay
        set(_) {}
    private var relayOn: Boolean
        get() = prefs.getBoolean("cdp_on", false)
        set(v) { prefs.edit().putBoolean("cdp_on", v).apply() }
    private val relayToken: String
        get() = prefs.getString("cdp_token", null) ?: CdpRelay.newToken().also { prefs.edit().putString("cdp_token", it).apply() }
    private var relayAllow: String
        get() = prefs.getString("cdp_allow", "100.77.172.18") ?: ""
        set(v) { prefs.edit().putString("cdp_allow", v).apply() }
    private val relayPort = 9222

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        container = findViewById(R.id.webContainer)
        urlBar = findViewById(R.id.urlBar)
        statusView = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        tabsBtn = findViewById(R.id.tabsBtn)
        topBar = findViewById(R.id.topBar)

        findViewById<Button>(R.id.backBtn).setOnClickListener { current?.web?.let { if (it.canGoBack()) it.goBack() } }
        findViewById<Button>(R.id.fwdBtn).setOnClickListener { current?.web?.let { if (it.canGoForward()) it.goForward() } }
        findViewById<Button>(R.id.reloadBtn).setOnClickListener { current?.web?.reload() }
        tabsBtn.setOnClickListener { showTabs() }
        findViewById<Button>(R.id.menuBtn).setOnClickListener { showMenu(it) }
        urlBar.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_GO || id == EditorInfo.IME_ACTION_DONE) { go(urlBar.text.toString()); true } else false
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val w = current?.web
                when {
                    fullScreen -> setFullScreen(false)
                    w != null && w.canGoBack() -> w.goBack()
                    tabs.size > 1 -> closeTab(current!!.id)
                    else -> finish()
                }
            }
        })

        if (relayOn) { WebView.setWebContentsDebuggingEnabled(true); startRelay(quiet = true) }
        newTab(intent?.dataString ?: home)
    }

    // ---------------- agent CDP relay ----------------
    private fun relayUrl(): String? = relay?.bindAddress?.let { "http://$it:$relayPort/$relayToken" }

    private fun startRelay(quiet: Boolean = false): Boolean {
        relayToken // make sure a token exists
        val err = RelayService.start(this)
        relay = RelayService.relay
        if (err != null) { if (!quiet) Toast.makeText(this, err, Toast.LENGTH_LONG).show(); return false }
        askNotificationPermission()
        return true
    }

    private fun stopRelay() {
        RelayService.stop(this); relay = null
        WebView.setWebContentsDebuggingEnabled(false)
    }

    private fun askNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
        }
    }

    private fun showRelayDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val info = TextView(this).apply { setTextIsSelectable(true) }
        val allowEt = EditText(this).apply { setText(relayAllow); hint = "Allowed IPs (comma), e.g. box 100.x" }
        box.addView(info); box.addView(TextView(this).apply { text = "\nAllowed IPs:" }); box.addView(allowEt)
        fun refresh() {
            info.text = if (relay?.running == true)
                "Status: ON (minimize karne par bhi chalega)\nCDP URL (token wala, password jaisa rakho):\n${relayUrl()}\n\nBox pe: volleybot handoff --cdp <URL>"
            else "Status: OFF\nTailscale ON rakho. ON karte hi WebView debugging + relay chalega."
        }
        refresh()
        val dlg = AlertDialog.Builder(this).setTitle("Agent CDP relay")
            .setView(box)
            .setPositiveButton(if (relay?.running == true) "Stop" else "Start", null)
            .setNeutralButton("Copy URL", null)
            .setNegativeButton("New token", null)
            .create()
        dlg.setOnShowListener {
            val pos = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
            pos.setOnClickListener {
                relayAllow = allowEt.text.toString().trim()
                if (relay?.running == true) { stopRelay(); relayOn = false }
                else {
                    WebView.setWebContentsDebuggingEnabled(true)
                    if (startRelay()) relayOn = true else WebView.setWebContentsDebuggingEnabled(false)
                }
                pos.text = if (relay?.running == true) "Stop" else "Start"
                refresh()
            }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val u = relayUrl()
                if (u == null) Toast.makeText(this, "Relay OFF hai", Toast.LENGTH_SHORT).show()
                else {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("cdp", u))
                    Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                }
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                prefs.edit().putString("cdp_token", CdpRelay.newToken()).apply()
                relayAllow = allowEt.text.toString().trim()
                if (relay?.running == true) startRelay()
                refresh()
            }
        }
        dlg.show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.dataString?.let { newTab(it) }
    }

    // ---------------- tabs ----------------
    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebView(): WebView {
        val w = WebView(this)
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        @Suppress("DEPRECATION") s.databaseEnabled = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.setSupportMultipleWindows(false)
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)

        w.setDownloadListener { url, _, _, _, _ ->
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
        }

        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url.toString()
                if (u.startsWith("http")) return false
                // intent:, tel:, upi:, etc. -> hand to the system
                return try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))); true } catch (e: Exception) { true }
            }
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                val t = tabOf(view)
                // Fallback for WebViews without document-start scripts.
                if (t?.desktop == true && t.desktopScript == null) view.evaluateJavascript(DesktopUa.SCRIPT, null)
                if (view === current?.web) urlBar.setText(url)
            }
            override fun onPageFinished(view: WebView, url: String) {
                val t = tabOf(view)
                if (t?.desktop == true && t.desktopScript == null) view.evaluateJavascript(DesktopUa.SCRIPT, null)
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                if (!isReload) HistoryStore.add(this@MainActivity, url, view.title ?: "")
                if (view === current?.web) urlBar.setText(url)
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                if (view !== current?.web) return
                progress.visibility = if (p in 1..99 && !fullScreen) View.VISIBLE else View.GONE
                progress.progress = p
            }
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (view === current?.web) statusView.text = title ?: ""
            }
        }
        return w
    }

    private fun tabOf(w: WebView): Tab? = tabs.firstOrNull { it.web === w }

    private fun newTab(url: String?): Tab {
        val t = Tab(nextTabId++, buildWebView())
        tabs.add(t)
        if (desktopDefault) applyDesktop(t, true)
        switchTab(t.id)
        if (!url.isNullOrBlank()) t.web.loadUrl(url)
        return t
    }

    private fun switchTab(id: Int) {
        val t = tabs.firstOrNull { it.id == id } ?: return
        current?.web?.let { container.removeView(it) }   // detach, don't destroy (keeps state)
        current = t
        (t.web.parent as? ViewGroup)?.removeView(t.web)
        container.addView(t.web, FrameLayout.LayoutParams(-1, -1))
        urlBar.setText(t.url)
        statusView.text = t.title
        tabsBtn.text = tabs.size.toString()
    }

    private fun closeTab(id: Int) {
        val t = tabs.firstOrNull { it.id == id } ?: return
        val idx = tabs.indexOf(t)
        tabs.remove(t)
        if (current === t) { container.removeView(t.web); current = null }
        t.web.stopLoading(); t.web.destroy()
        if (tabs.isEmpty()) newTab(home)
        else if (current == null) switchTab(tabs[(idx - 1).coerceAtLeast(0)].id)
        tabsBtn.text = tabs.size.toString()
    }

    /** Sets desktop mode on a tab without reloading. */
    private fun applyDesktop(t: Tab, on: Boolean) {
        t.desktop = on
        val s = t.web.settings
        s.userAgentString = if (on) DesktopUa.UA else null   // null = WebView's own mobile UA
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        t.web.setInitialScale(0)                              // let overview mode pick the fit-to-width zoom
        t.desktopScript?.remove(); t.desktopScript = null
        if (on && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try { t.desktopScript = WebViewCompat.addDocumentStartJavaScript(t.web, DesktopUa.SCRIPT, setOf("*")) }
            catch (_: Exception) {}
        }
    }

    private fun setDesktop(t: Tab, on: Boolean) {
        applyDesktop(t, on)
        t.web.reload()
    }

    // ---------------- full screen ----------------
    private fun setFullScreen(on: Boolean) {
        fullScreen = on
        topBar.visibility = if (on) View.GONE else View.VISIBLE
        statusView.visibility = if (on) View.GONE else View.VISIBLE
        if (on) progress.visibility = View.GONE
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
            Toast.makeText(this, "Back dabao full screen band karne ke liye", Toast.LENGTH_SHORT).show()
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun showTabs() {
        val labels = tabs.map { (if (it === current) "● " else "") + it.title.ifBlank { it.url }.take(60) }.toMutableList()
        labels.add("+ New tab")
        AlertDialog.Builder(this).setTitle("Tabs (${tabs.size})")
            .setItems(labels.toTypedArray()) { _, i -> if (i == tabs.size) newTab(home) else switchTab(tabs[i].id) }
            .setNeutralButton("Close current") { _, _ -> current?.let { closeTab(it.id) } }
            .show()
    }

    private fun showHistory() {
        val arr = HistoryStore.list(this)
        val items = (0 until arr.length()).map { arr.getJSONObject(it) }
        AlertDialog.Builder(this).setTitle("History")
            .setItems(items.map { it.optString("title").ifBlank { it.optString("url") }.take(70) }.toTypedArray()) { _, i ->
                current?.web?.loadUrl(items[i].optString("url"))
            }
            .setNeutralButton("Clear") { _, _ -> HistoryStore.clear(this) }
            .show()
    }

    private fun showMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        val m = pm.menu
        m.add(0, 1, 0, "New tab")
        m.add(0, 2, 0, "History")
        m.add(0, 3, 0, "Desktop site").setCheckable(true).isChecked = current?.desktop == true
        m.add(0, 4, 0, "Always desktop site").setCheckable(true).isChecked = desktopDefault
        m.add(0, 5, 0, "Full screen")
        m.add(0, 6, 0, "Fit page to screen")
        m.add(0, 7, 0, "Clear cookies & cache")
        m.add(0, 8, 0, "Agent CDP relay" + if (relay?.running == true) " (ON)" else "")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> newTab(home)
                2 -> showHistory()
                3 -> current?.let { t -> setDesktop(t, !t.desktop) }
                4 -> {
                    desktopDefault = !desktopDefault
                    current?.let { t -> if (t.desktop != desktopDefault) setDesktop(t, desktopDefault) }
                }
                5 -> setFullScreen(true)
                6 -> current?.web?.let { w -> var n = 0; while (n++ < 25 && w.zoomOut()) { /* zoom out to the overview limit */ } }
                7 -> {
                    CookieManager.getInstance().removeAllCookies(null)
                    current?.web?.clearCache(true)
                    Toast.makeText(this, "Cleared", Toast.LENGTH_SHORT).show()
                }
                8 -> showRelayDialog()
            }
            true
        }
        pm.show()
    }

    private fun go(input: String) {
        val q = input.trim(); if (q.isEmpty()) return
        val url = when {
            q.startsWith("http://") || q.startsWith("https://") -> q
            q.contains('.') && !q.contains(' ') -> "https://$q"
            else -> "https://www.google.com/search?q=" + Uri.encode(q)
        }
        current?.web?.loadUrl(url)
        current?.web?.requestFocus()
    }

    override fun onDestroy() {
        // Activity gone = WebViews gone, so nothing left to relay: stop service too.
        // (Minimize / screen off does NOT reach here; the service keeps the relay alive then.)
        if (isFinishing) RelayService.stop(this)
        tabs.forEach { try { it.web.destroy() } catch (_: Exception) {} }
        tabs.clear(); current = null
        super.onDestroy()
    }
}
