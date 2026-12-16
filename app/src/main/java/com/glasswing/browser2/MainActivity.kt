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
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.os.Looper
import android.view.MotionEvent
import androidx.activity.result.contract.ActivityResultContracts
import android.media.projection.MediaProjectionManager
import android.util.Log

/**
 * Glasswing Browser 2: the same browser UI as Glasswing Browser, with the whole agent
 * layer removed (no bridge JS, no gateway, no command bus, no mirror, no mic, no
 * background service). Desktop site now really lays the page out at desktop width.
 */
class MainActivity : AppCompatActivity(), CommandHandler {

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

    // ---- combo: agent link + live voice commentary ----
    private val web: WebView get() = current?.web ?: throw IllegalStateException("no active tab")
    private var narrationOn: Boolean
        get() = prefs.getBoolean("narration_on", true)
        set(v) { prefs.edit().putBoolean("narration_on", v).apply() }
    private var voiceRecording = false
    private companion object { const val REQ_RECORD_AUDIO = 42 }

    // Fresh MediaProjection consent every session (live screen to the agent).
    private val mirrorConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK && r.data != null) {
            MirrorService.start(this, r.resultCode, r.data!!)
            log("mirror: consent ok, starting")
            Narration.narrate("Live screen mirror on", true)
        } else {
            log("mirror: consent denied/cancelled")
        }
    }

    fun log(msg: String) {
        Log.d("GlasswingBrowser2", msg)
        statusView.post { statusView.text = msg }
    }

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
        // Combo: agent link + live voice commentary (Glasswing brain events).
        CommandBus.attach(this)
        Narration.init(this)
        Narration.onFeed = { runOnUiThread { renderFeed() } }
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

        // Combo: window.glasswing DOM bridge for the agent brain (document-start).
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try { WebViewCompat.addDocumentStartJavaScript(w, BridgeJs.SCRIPT, setOf("*")) } catch (_: Exception) {}
        }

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
                // Hide the bridge on sensitive origins; fall back if document-start not supported.
                SensitiveGuard.apply(view, url, Config.sensitiveHosts(this@MainActivity))
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) view.evaluateJavascript(BridgeJs.SCRIPT, null)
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
        // Combo: Glasswing brain (agent link) + live voice commentary + voice talk + live screen.
        m.add(0, 9, 0, "Glasswing brain" + if (AgentService.isRunning) " (ON)" else " (OFF)")
        m.add(0, 10, 0, "Narration/commentary").setCheckable(true).isChecked = narrationOn
        m.add(0, 11, 0, "Voice talk")
        m.add(0, 12, 0, if (MirrorService.isRunning) "Live screen (ON)" else "Live screen")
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
                9 -> toggleBrain()
                10 -> { narrationOn = !narrationOn; Narration.setEnabled(narrationOn); Toast.makeText(this, if (narrationOn) "Narration ON" else "Narration OFF", Toast.LENGTH_SHORT).show() }
                11 -> toggleVoiceTalk()
                12 -> if (MirrorService.isRunning) { MirrorService.stop(this); Toast.makeText(this, "Live screen OFF", Toast.LENGTH_SHORT).show() } else requestMirror()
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

    // ---------- combo: agent command handler (dom / input / screen / mic) ----------
    private val ui = android.os.Handler(Looper.getMainLooper())

    override fun execute(cmd: String, args: JSONObject): Any? {
        return when (cmd) {
            "ping" -> "pong"
            "page.info" -> onUi { JSONObject().put("url", web.url).put("title", web.title)
                .put("tab", current?.id).put("desktop", current?.desktop == true)
                .put("canBack", web.canGoBack()).put("canForward", web.canGoForward()) }
            "page.text" -> evalSync(args.optString("selector", "").ifBlank { "body" }
                .let { "window.glasswing ? window.glasswing.textOf(${jsStr(it)}) : 'NOBRIDGE'" })
            "dom.query" -> evalSync("window.glasswing ? JSON.stringify(window.glasswing.query(${jsStr(args.optString("selector",""))}, ${args.optBoolean("all", false)})) : 'NOBRIDGE'")
            "dom.click" -> evalSync("window.glasswing ? JSON.stringify(window.glasswing.click(${jsStr(args.optString("selector",""))})) : 'NOBRIDGE'")
            "dom.clickText" -> evalSync("window.glasswing ? JSON.stringify(window.glasswing.clickText(${jsStr(args.optString("text",""))})) : 'NOBRIDGE'")
            "dom.dump" -> evalSync("window.glasswing ? JSON.stringify(window.glasswing.dump(${jsStr(args.optString("selector",""))}, ${args.optInt("max",120)})) : 'NOBRIDGE'")
            "page.eval" -> evalSync("window.glasswing ? JSON.stringify(window.glasswing.eval(${jsStr(args.optString("js",""))})) : 'NOBRIDGE'")
            "dom.fill" -> evalSync("window.glasswing ? JSON.stringify(window.glasswing.fill(${jsStr(args.optString("selector",""))}, ${jsStr(args.optString("value",""))})) : 'NOBRIDGE'")
            "page.goto" -> { onUi { web.loadUrl(args.optString("url","")) }; "navigating" }
            "page.back" -> onUi { if (web.canGoBack()) { web.goBack(); "back" } else "no history" }
            "page.forward" -> onUi { if (web.canGoForward()) { web.goForward(); "forward" } else "no forward" }
            "page.reload" -> { onUi { web.reload() }; "reloading" }
            "page.desktop" -> onUi { current?.let { setDesktop(it, args.optBoolean("on", true)) }; "desktop=${current?.desktop}" }
            "tab.new" -> onUi { newTab(args.optString("url", "https://www.google.com")).id }
            "tab.list" -> onUi { JSONArray().apply { tabs.forEach { put(JSONObject().put("id", it.id).put("url", it.url)
                .put("title", it.title).put("current", it === current).put("desktop", it.desktop)) } } }
            "tab.switch" -> onUi { switchTab(args.optInt("id")); "tab=${current?.id}" }
            "tab.close" -> onUi { closeTab(args.optInt("id", current?.id ?: -1)); "closed" }
            "history.list" -> HistoryStore.list(this).let { a -> JSONArray().apply { for (i in 0 until minOf(a.length(), args.optInt("max", 50))) put(a.get(i)) } }
            "input.tap" -> { tap(args.optInt("x",0).toFloat(), args.optInt("y",0).toFloat()); "tapped" }
            "input.scroll" -> { scroll(args.optInt("dy", 300)); "scrolled" }
            "input.type" -> injectText(args.optString("text", ""), args.optString("selector", ""))
            "screen.screenshot" -> { val d = ScreenCapture.capture(this); Reporter.uploadScreenshot(this, d); d }
            "screen.mirror.start" -> { onUi { requestMirror() }; "consent dialog shown on phone (user must tap Start)" }
            "screen.mirror.stop" -> { MirrorService.stop(this); "mirror stopped" }
            "screen.mirror.status" -> JSONObject().put("running", MirrorService.isRunning).put("error", MirrorService.lastError)
            "mic.start" -> { MicRecorder.start(this); "mic recording" }
            "mic.stop" -> MicRecorder.stop()
            "probe.run" -> Probe.run(this, args.optString("url", onUi { web.url } ?: ""))
            else -> throw IllegalArgumentException("unknown cmd: $cmd")
        }
    }

    private fun jsStr(s: String): String = JSONObject.quote(s)

    private fun <T> onUi(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: T? = null
        var err: Throwable? = null
        val latch = CountDownLatch(1)
        ui.post { try { result = block() } catch (e: Throwable) { err = e } finally { latch.countDown() } }
        if (!latch.await(5, TimeUnit.SECONDS)) throw IllegalStateException("UI timeout")
        err?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /** Evaluate JS on the WebView thread and return the value synchronously. */
    private fun evalSync(js: String): Any? {
        var out: String? = null
        val latch = CountDownLatch(1)
        ui.post {
            try {
                web.evaluateJavascript(js) { v ->
                    out = v?.let {
                        if (it.length >= 2 && it.startsWith("\"") && it.endsWith("\"")) {
                            try { JSONObject("{\"v\":$it}").getString("v") } catch (e: Exception) { it }
                        } else it
                    }
                    latch.countDown()
                }
            } catch (e: Exception) { out = "ERR:${e.message}"; latch.countDown() }
        }
        latch.await(8, TimeUnit.SECONDS)
        return out ?: "TIMEOUT"
    }

    // ---------- native MotionEvent injection (canvas/SPA fallback) ----------
    private fun tap(x: Float, y: Float) = onUi {
        val now = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, x, y, 0)
        web.dispatchTouchEvent(down)
        web.dispatchTouchEvent(up)
        down.recycle(); up.recycle()
    }

    private fun scroll(dy: Int) = onUi { web.scrollBy(0, dy) }

    private fun injectText(text: String, selector: String): String {
        if (selector.isNotBlank()) {
            return evalSync("window.glasswing ? JSON.stringify(window.glasswing.fill(${jsStr(selector)}, ${jsStr(text)})) : 'NOBRIDGE'").toString()
        }
        onUi {
            val kcm = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
            kcm.getEvents(text.toCharArray())?.forEach { web.dispatchKeyEvent(it) }
        }
        return "typed"
    }

    // ---------- mirror ----------
    private fun requestMirror() {
        if (MirrorService.isRunning) { log("mirror already running"); return }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mirrorConsent.launch(mpm.createScreenCaptureIntent())  // fresh consent every session
    }

    // ---------- live commentary feed ----------
    private fun renderFeed() {
        val v = findViewById<TextView>(R.id.narrationFeed) ?: return
        val lines = Narration.lines()
        v.text = if (lines.isEmpty()) "" else lines.joinToString("\n")
        v.post { v.scrollTo(0, v.bottom) }
    }

    // ---------- Glasswing brain (agent link) ----------
    private fun toggleBrain() {
        if (AgentService.isRunning) {
            startService(Intent(this, AgentService::class.java).setAction(AgentService.ACTION_STOP))
            log("brain off")
            Narration.narrate("Glasswing brain off", true)
        } else {
            if (Config.gatewayUrl(this).isBlank()) { showBrainSettings(); return }
            startService(Intent(this, AgentService::class.java))
            log("brain on")
            Narration.narrate("Glasswing brain connected", true)
        }
    }

    private fun toggleVoiceTalk() {
        if (voiceRecording) {
            stopVoice()
        } else {
            // RECORD_AUDIO is a dangerous runtime permission -> ask first, record on grant.
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
                return
            }
            startVoice()
        }
    }

    private fun startVoice() {
        val gemKey = Config.geminiKey(this)
        if (gemKey.isNotBlank()) {
            // Gemini Live real-time voice core: hear -> think -> browser tool -> speak.
            try {
                GeminiLive.start(this, gemKey) { feed -> Narration.narrate(feed, false) }
                voiceRecording = true
                Narration.narrate("Gemini Live... bolo", true)
                log("gemini live: started")
            } catch (e: Exception) {
                voiceRecording = false
                Narration.narrate("Gemini Live fail: ${e.message}", false)
                log("gemini live error: ${e.message}")
            }
        } else {
            // Fallback: local mic recorder (agent transcribes on the box side).
            try {
                MicRecorder.start(this)
                voiceRecording = true
                Narration.narrate("Listening... bolo", true)
                log("mic recording")
            } catch (e: Exception) {
                voiceRecording = false
                Narration.narrate("Mic fail: ${e.message}", false)
                log("mic error: ${e.message}")
            }
        }
    }

    private fun stopVoice() {
        voiceRecording = false
        if (GeminiLive.isRunning()) {
            GeminiLive.stop()
            Narration.narrate("Gemini Live stopped", false)
            log("gemini live: stopped")
        } else {
            val path = try { MicRecorder.stop() } catch (e: Exception) { "mic-error:${e.message}" }
            Narration.narrate("Voice note ready", false)
            log("mic stopped: $path")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                startVoice()
            } else {
                Narration.narrate("Mic permission denied", true)
                log("mic permission denied")
            }
        }
    }

    private fun showBrainSettings() {
        val urlEt = EditText(this).apply { setText(Config.gatewayUrl(this@MainActivity)); hint = "Gateway URL (e.g. https://host:8443/gw)" }
        val tokenEt = EditText(this).apply { setText(Config.gatewayToken(this@MainActivity)); hint = "Gateway token" }
        val gemEt = EditText(this).apply { setText(Config.geminiKey(this@MainActivity)); hint = "Gemini API key (optional)" }
        val box = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(48, 24, 48, 0); addView(urlEt); addView(tokenEt); addView(gemEt) }
        AlertDialog.Builder(this).setTitle("Glasswing brain")
            .setView(box)
            .setPositiveButton("Save & connect") { _, _ ->
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(this@MainActivity).edit()
                    .putString("gateway_url", urlEt.text.toString().trim())
                    .putString("gateway_token", tokenEt.text.toString().trim())
                    .putString("gemini_key", gemEt.text.toString().trim())
                    .apply()
                startService(Intent(this, AgentService::class.java))
                Narration.narrate("Brain connecting...", true)
                log("brain: starting agent link")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        // Activity gone = WebViews gone, so nothing left to relay: stop service too.
        // (Minimize / screen off does NOT reach here; the service keeps the relay alive then.)
        if (isFinishing) RelayService.stop(this)
        CommandBus.detach(this)
        Narration.shutdown()
        tabs.forEach { try { it.web.destroy() } catch (_: Exception) {} }
        tabs.clear(); current = null
        super.onDestroy()
    }
}
