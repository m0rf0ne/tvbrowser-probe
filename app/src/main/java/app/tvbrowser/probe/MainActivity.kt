package app.tvbrowser.probe

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * Phase-0-Prototyp: prüft auf einem echten Android-TV-Gerät die Kernrisiken
 * (native Eingabe vs. JS, Vollbild, iframes, Renderer-Abstürze, Browser-Erkennung, DRM).
 */
class MainActivity : Activity() {

    companion object {
        const val START_URL = "https://appassets.androidplatform.net/assets/start.html"
        private const val TAG = "TVBProbe"
    }

    private val main = Handler(Looper.getMainLooper())
    private val logBuffer = LogBuffer(400)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.GERMAN)

    private lateinit var root: FrameLayout
    lateinit var webView: WebView
        private set
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var cursor: CursorView
    private lateinit var panel: LinearLayout
    private lateinit var panelText: TextView
    private lateinit var qrView: ImageView
    private lateinit var toast: TextView
    private lateinit var injector: Injector

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var server: RemoteServer? = null
    private var nsd: NsdHelper? = null
    private var remoteUrlForDisplay = ""
    private var clientCount = 0
    private var everConnected = false

    val settings = ProbeSettings()
    private var lastUrl = START_URL
    private val crashTimes = ArrayDeque<Long>()
    private var defaultUa = ""
    private var defaultXrwList: Set<String>? = null
    private var helperJs = ""
    private var bridgeOk = false
    private var docStartOk = false

    private val frames = LinkedHashMap<JavaScriptReplyProxy, FrameInfo>()
    private var pendingLoc: ((JSONObject) -> Unit)? = null
    private var pendingDiag: ((JSONObject) -> Unit)? = null
    private var loginSearch: LoginSearch? = null

    /** Zugangsdaten werden nur im Speicher gehalten, nie geloggt und nur an EINEN passenden Frame geschickt. */
    private class LoginSearch(val user: String, val pass: String, val submit: Boolean, val reply: (Boolean, String) -> Unit) {
        val candidates = mutableListOf<Pair<FrameInfo, JSONObject>>()
        var sent = false
        var diag: JSONObject? = null
    }
    private var pendingFocus: ((String?) -> Unit)? = null
    private val prefs by lazy { getSharedPreferences("probe", MODE_PRIVATE) }

    private var okLongHandled = false

    private val assetLoader by lazy {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
    }

    // ------------------------------------------------------------------ Lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings.pageZoom = prefs.getInt("pageZoom", 100)
        helperJs = assets.open("tvb-helper.js").bufferedReader().use { it.readText() }
        buildUi()
        WebView.setWebContentsDebuggingEnabled(true) // chrome://inspect über adb
        createWebView()
        injector = Injector(this, cursor) { targetView() }
        log("Start: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        log("WebView: ${WebViewCompat.getCurrentWebViewPackage(this)?.versionName ?: "unbekannt"}")
        log("Features: documentStartScript=$docStartOk, webMessageListener=$bridgeOk")
        startServer()
        load(intent?.dataString ?: START_URL)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.dataString?.let { load(it) }
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onPause() {
        CookieManager.getInstance().flush() // Anmeldung überlebt App-Neustart
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        nsd?.unregister()
        server?.stop()
        webView.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun buildUi() {
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        fullscreenContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK); visibility = View.GONE
        }
        cursor = CursorView(this)
        qrView = ImageView(this)
        panelText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f; setPadding(0, dp(16), 0, 0)
            setLineSpacing(0f, 1.2f)
        }
        val title = TextView(this).apply {
            text = "TV Browser Probe"; setTextColor(Color.WHITE); textSize = 24f
            setPadding(0, 0, 0, dp(12))
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xF0141B2D.toInt())
            setPadding(dp(28), dp(24), dp(28), dp(24))
            addView(title)
            addView(qrView, LinearLayout.LayoutParams(dp(240), dp(240)))
            addView(panelText, LinearLayout.LayoutParams(dp(300), wrap))
        }
        toast = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f
            setBackgroundColor(0xE0141B2D.toInt()); setPadding(dp(16), dp(10), dp(16), dp(10))
            visibility = View.GONE
        }
        root.addView(fullscreenContainer, FrameLayout.LayoutParams(match, match))
        root.addView(cursor, FrameLayout.LayoutParams(match, match))
        root.addView(panel, FrameLayout.LayoutParams(wrap, wrap, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(40)
        })
        root.addView(toast, FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.START).apply {
            setMargins(dp(32), 0, dp(32), dp(28))
        })
        setContentView(root)
        updatePanel()
    }

    private fun updatePanel() {
        val conn = when {
            server == null -> "Fernbedienungs-Server startet …"
            remoteUrlForDisplay.isEmpty() -> "Kein Netzwerk gefunden"
            else -> "Mit dem iPhone scannen\n(gleiches WLAN)\n\n$remoteUrlForDisplay"
        }
        panelText.text = "$conn\n\nVerbundene Fernbedienungen: $clientCount\n\n" +
            "TV-Fernbedienung:\nPfeile = Mauszeiger · OK = Klick\nOK lang = dieses Panel · Zurück = zurück"
    }

    private fun togglePanel(show: Boolean? = null) {
        val visible = show ?: (panel.visibility != View.VISIBLE)
        panel.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private val hideToast = Runnable { toast.visibility = View.GONE }
    fun showToast(msg: String) {
        toast.text = msg
        toast.visibility = View.VISIBLE
        main.removeCallbacks(hideToast)
        main.postDelayed(hideToast, 3500)
    }

    fun log(msg: String) {
        val line = "${timeFmt.format(Date())}  $msg"
        logBuffer.add(line)
        Log.i(TAG, msg)
        server?.broadcast(JSONObject().put("type", "LOG").put("line", line))
    }

    // ------------------------------------------------------------------ WebView

    fun targetView(): View = customView ?: webView

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView() {
        val wv = WebView(this)
        webView = wv
        root.addView(wv, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val s = wv.settings
        if (defaultUa.isEmpty()) defaultUa = s.userAgentString
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = settings.requireGesture
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.setSupportMultipleWindows(false) // window.open lädt im selben Tab (Pop-up-Kontrolle)
        s.javaScriptCanOpenWindowsAutomatically = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.allowFileAccess = false
        s.userAgentString = computeUa()
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        applyXrw()
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        wv.webViewClient = client
        wv.webChromeClient = chrome
        installHelper(wv)
        wv.requestFocus()
    }

    // Die X-Requested-With-API ist in androidx.webkit als intern markiert (kann künftig entfallen) –
    // für den Erkennungstest bewusst trotzdem genutzt.
    @SuppressLint("RestrictedApi")
    private fun applyXrw() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) return
        val s = webView.settings
        if (defaultXrwList == null) defaultXrwList = WebSettingsCompat.getRequestedWithHeaderOriginAllowList(s)
        WebSettingsCompat.setRequestedWithHeaderOriginAllowList(
            s, if (settings.suppressXrw) emptySet() else (defaultXrwList ?: emptySet())
        )
    }

    private fun computeUa(): String = when (settings.uaMode) {
        "clean" -> defaultUa.replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "")
        "desktop" -> {
            val major = Regex("Chrome/(\\d+)").find(defaultUa)?.groupValues?.get(1) ?: "131"
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36"
        }
        else -> defaultUa
    }

    private fun installHelper(wv: WebView) {
        bridgeOk = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        if (bridgeOk) {
            WebViewCompat.addWebMessageListener(wv, "tvbBridge", setOf("*")) { _, message, sourceOrigin, isMainFrame, replyProxy ->
                val data = message.data ?: return@addWebMessageListener
                onBridgeMessage(data, sourceOrigin.toString(), isMainFrame, replyProxy)
            }
        }
        docStartOk = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (docStartOk) WebViewCompat.addDocumentStartJavaScript(wv, helperJs, setOf("*"))
    }

    fun load(raw: String) {
        val url = normalizeUrl(raw) ?: run { showToast("Ungültige URL"); return }
        lastUrl = url
        webView.loadUrl(url)
    }

    private fun normalizeUrl(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val uri = Uri.parse(s)
        if ((uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrEmpty()) return s
        if (uri.scheme == null && !s.contains(' ') && s.contains('.')) return "https://$s"
        if (uri.scheme != null && uri.scheme != "http" && uri.scheme != "https" && !s.contains(' ') && s.contains("://")) return null
        return "https://www.google.com/search?q=" + URLEncoder.encode(s, "UTF-8")
    }

    private fun recreateWebView() {
        val now = SystemClock.elapsedRealtime()
        crashTimes.addLast(now)
        while (crashTimes.isNotEmpty() && now - crashTimes.first() > 60_000) crashTimes.removeFirst()
        hideCustomViewInternal()
        val old = webView
        root.removeView(old)
        old.destroy()
        frames.clear()
        createWebView()
        val url = if (crashTimes.size >= 3) {
            showToast("Seite stürzt wiederholt ab – zurück zur Startseite"); START_URL
        } else lastUrl
        webView.loadUrl(url)
    }

    private val client = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            assetLoader.shouldInterceptRequest(request.url)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            when (uri.scheme) {
                "http", "https", "about", "data", "blob", "javascript" -> return false
                "intent" -> {
                    val fallback = try {
                        Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME).getStringExtra("browser_fallback_url")
                    } catch (e: Exception) { null }
                    if (fallback != null && (fallback.startsWith("http://") || fallback.startsWith("https://"))) {
                        log("intent:// mit Fallback → $fallback"); view.loadUrl(fallback)
                    } else {
                        log("Blockiert: Seite wollte App öffnen (intent://) – Hinweis auf App-Zwang?")
                        showToast("Seite möchte eine App öffnen – blockiert")
                    }
                    return true
                }
                else -> {
                    log("Blockiert: Schema ${uri.scheme}:// (${uri.toString().take(80)})")
                    showToast("Link zu externer App blockiert")
                    return true
                }
            }
        }

        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
            frames.clear()
            lastUrl = url
            broadcastStatus()
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (!docStartOk) view.evaluateJavascript(helperJs, null)
            broadcastStatus()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) {
                log("Ladefehler ${error.errorCode}: ${error.description} (${request.url})")
                showToast("Seite lädt nicht: ${error.description} – Zurück oder ↻")
            }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) {
                log("HTTP ${response.statusCode} auf Hauptseite ${request.url} – bei 403/429 evtl. Browser-/Bot-Erkennung")
            }
        }

        @SuppressLint("WebViewClientOnReceivedSslError")
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel() // FR-020: niemals stillschweigend akzeptieren
            log("TLS-Fehler (abgebrochen): primaryError=${error.primaryError} ${error.url}")
            showToast("Unsichere Verbindung blockiert")
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            val info = if (Build.VERSION.SDK_INT >= 26) "didCrash=${detail.didCrash()} prio=${detail.rendererPriorityAtExit()}" else ""
            log("RENDERER BEENDET: $info – WebView wird neu erstellt")
            showToast("Seite abgestürzt (Speicher?) – wird neu geladen")
            main.post { recreateWebView() }
            return true
        }
    }

    private val chrome = object : WebChromeClient() {
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null) { callback.onCustomViewHidden(); return }
            customView = view
            customViewCallback = callback
            fullscreenContainer.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            fullscreenContainer.visibility = View.VISIBLE
            webView.visibility = View.INVISIBLE
            togglePanel(false)
            log("Vollbild aktiv (onShowCustomView)")
            broadcastStatus()
        }

        override fun onHideCustomView() {
            hideCustomViewInternal()
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            val res = request.resources.toList()
            if (settings.grantProtectedMedia && res.contains(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID)) {
                request.grant(arrayOf(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID))
                log("DRM: Zugriff auf geschützte Medien (Widevine) gewährt für ${request.origin}")
            } else {
                request.deny()
                log("Berechtigung verweigert: $res für ${request.origin}")
            }
        }

        override fun onConsoleMessage(m: ConsoleMessage): Boolean {
            if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                log("JS-Fehler: ${m.message().take(160)}")
            }
            return true
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            broadcastStatus()
        }
    }

    private fun hideCustomViewInternal() {
        val v = customView ?: return
        fullscreenContainer.removeView(v)
        fullscreenContainer.visibility = View.GONE
        customView = null
        customViewCallback = null
        webView.visibility = View.VISIBLE
        webView.requestFocus()
        log("Vollbild beendet")
        broadcastStatus()
    }

    private fun exitCustomView() {
        val cb = customViewCallback
        if (cb != null) cb.onCustomViewHidden()
        hideCustomViewInternal()
    }

    // ------------------------------------------------------------------ JS-Bridge / Frames

    private fun onBridgeMessage(data: String, origin: String, isMain: Boolean, proxy: JavaScriptReplyProxy) {
        val o = try { JSONObject(data) } catch (e: Exception) { return }
        val f = frames.getOrPut(proxy) { FrameInfo(proxy, origin, isMain) }
        f.lastSeen = SystemClock.elapsedRealtime()
        val where = if (isMain) "Hauptframe" else "iframe $origin"
        when (o.optString("t")) {
            "hello" -> {
                f.href = o.optString("href")
                if (isMain && settings.pageZoom != 100) post(f, JSONObject().put("cmd", "zoom").put("v", settings.pageZoom))
            }
            "videos" -> {
                val before = f.videos
                val wasPaused = f.state?.optBoolean("paused", true)
                f.videos = o.optInt("n")
                f.maxArea = o.optDouble("maxArea", 0.0)
                f.state = o.optJSONObject("state")
                f.href = o.optString("href", f.href)
                if (before == 0 && f.videos > 0) log("Video erkannt: $where")
                if (f.state?.optBoolean("paused", true) != wasPaused || before != f.videos) broadcastStatus()
                else if (f === videoFrame()) broadcastStatus()
            }
            "result" -> {
                val ok = o.optBoolean("ok")
                log("${o.optString("cmd")} [$where]: ${if (ok) "OK" else "FEHLER " + o.optString("err")}")
                if (!ok) showToast("${o.optString("cmd")}: ${o.optString("err")}")
                if (o.has("state")) f.state = o.optJSONObject("state")
                broadcastStatus()
            }
            "loc" -> { pendingLoc?.invoke(o); pendingLoc = null }
            "diag" -> { pendingDiag?.invoke(o); pendingDiag = null }
            "loginform" -> loginSearch?.let { if (!it.sent) it.candidates.add(f to o) }
            "logindiag" -> loginSearch?.let { it.diag = o }
            "field" -> server?.broadcast(JSONObject().put("type", "FIELD").put("on", o.optBoolean("on"))
                .put("kind", o.optString("kind")).put("search", o.optBoolean("search")).put("label", o.optString("label")))
            "focus" -> { val cb = pendingFocus; pendingFocus = null; cb?.invoke(if (o.isNull("kind")) null else o.optString("kind")) }
            "login" -> onLoginFilled(o)
            "log" -> log("[$where] ${o.optString("msg")}")
        }
    }

    private fun liveFrames(): List<FrameInfo> {
        val now = SystemClock.elapsedRealtime()
        return frames.values.filter { now - it.lastSeen < 10_000 }
    }

    private fun videoFrame(): FrameInfo? =
        liveFrames().filter { it.videos > 0 }.maxByOrNull { it.maxArea }

    private fun mainFrame(): FrameInfo? = liveFrames().firstOrNull { it.isMain }

    private fun post(f: FrameInfo, o: JSONObject) {
        try { f.proxy.postMessage(o.toString()) } catch (e: Exception) { log("postMessage fehlgeschlagen: ${e.message}") }
    }

    /** Fallback ohne WebMessageListener: nur Hauptframe, Ergebnis asynchroner Aufrufe geht verloren. */
    private fun evalTop(o: JSONObject) {
        webView.evaluateJavascript("window.__tvb && window.__tvb.handle(${o})", null)
    }

    private fun sendVideo(action: String, arg: Double = 0.0): Boolean {
        val msg = JSONObject().put("cmd", "video").put("action", action).put("arg", arg)
        if (action == "exitfs" || action == "restore") {
            val all = liveFrames()
            if (all.isEmpty()) evalTop(msg) else all.forEach { post(it, msg) }
            return true
        }
        val f = videoFrame()
        if (f == null) {
            if (!bridgeOk) { evalTop(msg); return true }
            log("$action: kein <video> auf der Seite gefunden (evtl. Canvas/Plugin-Player oder Frame ohne Helper)")
            showToast("Kein Video gefunden")
            return false
        }
        post(f, msg)
        return true
    }

    private fun locateVideo(cb: (Float, Float) -> Unit) {
        if (customView != null) { cb(root.width / 2f, root.height / 2f); return }
        val f = videoFrame() ?: run { showToast("Kein Video gefunden"); log("Tap aufs Video: kein Video"); return }
        var done = false
        pendingLoc = { o ->
            done = true
            if (o.has("err")) log("Video-Position: ${o.optString("err")}")
            else {
                val dpr = o.optDouble("dpr", 1.0); val vs = o.optDouble("vs", 1.0)
                val x = ((o.optDouble("x") + o.optDouble("w") / 2 - o.optDouble("vl")) * dpr * vs).toFloat()
                val y = ((o.optDouble("y") + o.optDouble("h") / 2 - o.optDouble("vt")) * dpr * vs).toFloat()
                cursor.moveTo(x, y)
                cb(x, y)
            }
        }
        post(f, JSONObject().put("cmd", "locate"))
        main.postDelayed({
            if (!done) { pendingLoc = null; log("Video-Position: keine Antwort (Frame-Kette?)") }
        }, 1500)
    }

    // ------------------------------------------------------------------ Remote-Befehle

    private fun startServer() {
        Thread {
            val token = RemoteServer.newToken()
            var srv: RemoteServer? = null
            for (port in listOf(8765, 0)) {
                try {
                    val s = RemoteServer(port, assets, token,
                        onCommand = { cmd, reply -> main.post { handleCommand(cmd, reply) } },
                        onClients = { n -> main.post { onClients(n) } })
                    s.start(0, true)
                    srv = s
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "Port $port nicht verfügbar", e)
                }
            }
            main.post { onServerStarted(srv) }
        }.start()
    }

    private fun onServerStarted(srv: RemoteServer?) {
        if (srv == null) { log("Fernbedienungs-Server konnte nicht starten"); updatePanel(); return }
        server = srv
        val ip = Net.localIpv4()
        val port = srv.listeningPort
        if (ip != null) {
            val url = "http://$ip:$port/?t=${srv.token}"
            remoteUrlForDisplay = "http://$ip:$port"
            qrView.setImageBitmap(Qr.bitmap(url, dp(240)))
            log("Fernbedienung erreichbar unter http://$ip:$port (Token im QR-Code)")
        } else {
            log("Keine lokale IPv4-Adresse gefunden")
        }
        updatePanel()
        nsd = NsdHelper(this, port) { msg -> main.post { log(msg) } }.also {
            it.register("TV Browser Probe (${Build.MODEL})")
        }
    }

    private fun onClients(n: Int) {
        val prev = clientCount
        clientCount = n
        if (n > prev) {
            log("Fernbedienung verbunden ($n aktiv)")
            if (!everConnected) { everConnected = true; togglePanel(false) }
            showToast("iPhone verbunden")
            broadcastStatus()
        } else if (n < prev) log("Fernbedienung getrennt ($n aktiv)")
        updatePanel()
    }

    private fun handleCommand(cmd: JSONObject, reply: (JSONObject) -> Unit) {
        val type = cmd.optString("type")
        val p = cmd.optJSONObject("payload") ?: JSONObject()
        val rid = cmd.optString("requestId")
        fun ack(ok: Boolean, info: String = "") =
            reply(JSONObject().put("type", "ACK").put("requestId", rid).put("for", type).put("ok", ok).put("info", info))

        when (type) {
            "HELLO" -> reply(status())
            "PING" -> reply(JSONObject().put("type", "PONG").put("t", p.optLong("t")))
            "GET_STATUS" -> reply(status())
            "OPEN_URL" -> {
                val u = normalizeUrl(p.optString("url"))
                if (u == null) ack(false, "Ungültige URL") else {
                    exitCustomView(); load(u); log("URL vom iPhone: $u"); ack(true, u)
                }
            }
            "GO_BACK" -> {
                when {
                    customView != null -> exitCustomView()
                    webView.canGoBack() -> webView.goBack()
                }
                ack(true)
            }
            "GO_FORWARD" -> { if (webView.canGoForward()) webView.goForward(); ack(true) }
            "RELOAD" -> { webView.reload(); ack(true) }
            "HOME" -> { exitCustomView(); load(START_URL); ack(true) }
            "PANEL" -> { togglePanel(); ack(true) }
            "MOUSE_MOVE" -> {
                val scale = root.width / 1280f
                injector.move(p.optDouble("dx").toFloat() * scale, p.optDouble("dy").toFloat() * scale)
            }
            "MOUSE_CLICK" -> {
                injector.click()
                if (p.optBoolean("double")) main.postDelayed({ injector.click() }, 120)
            }
            "SCROLL" -> {
                val scale = root.width / 1280f
                injector.scroll(p.optDouble("dx").toFloat() * scale, p.optDouble("dy").toFloat() * scale)
            }
            "KEY_INPUT" -> { typeText(p.optString("text")); ack(true) }
            "KEY" -> {
                val code = when (p.optString("key")) {
                    "ENTER" -> KeyEvent.KEYCODE_ENTER
                    "BACKSPACE" -> KeyEvent.KEYCODE_DEL
                    "TAB" -> KeyEvent.KEYCODE_TAB
                    "ESCAPE" -> KeyEvent.KEYCODE_ESCAPE
                    "SPACE" -> KeyEvent.KEYCODE_SPACE
                    "UP" -> KeyEvent.KEYCODE_DPAD_UP
                    "DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
                    "LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
                    "RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
                    else -> -1
                }
                if (code < 0) ack(false, "Unbekannte Taste") else { injector.key(code); ack(true) }
            }
            "ZOOM" -> {
                val step = if (p.optString("dir") == "in") 10 else -10
                settings.pageZoom = (settings.pageZoom + step).coerceIn(40, 200)
                prefs.edit().putInt("pageZoom", settings.pageZoom).apply()
                mainFrame()?.let { post(it, JSONObject().put("cmd", "zoom").put("v", settings.pageZoom)) }
                log("Seitengröße: ${settings.pageZoom} %")
                ack(true, "Seitengröße ${settings.pageZoom} %")
            }
            "VIDEO" -> videoCommand(p.optString("action"), p.optDouble("arg", 0.0), ::ack)
            "SET" -> { applySettings(p); ack(true); broadcastStatus() }
            "DIAG" -> collectDiag(reply)
            "LOGIN" -> startLogin(p.optString("user"), p.optString("pass"), p.optBoolean("submit", true), ::ack)
            else -> ack(false, "Unbekannter Befehl: $type")
        }
    }

    private fun videoCommand(action: String, arg: Double, ack: (Boolean, String) -> Unit) {
        when (action) {
            "tap" -> {
                log("Experiment: nativer Tap aufs Video")
                locateVideo { x, y -> injector.tapAt(x, y) }
                ack(true, "")
            }
            "fs_tap" -> {
                log("Experiment: nativer Tap + JS-Vollbild")
                locateVideo { x, y ->
                    injector.tapAt(x, y)
                    main.postDelayed({ sendVideo("fs") }, 150)
                }
                ack(true, "")
            }
            "exitfs" -> {
                if (customView != null) exitCustomView() else sendVideo("exitfs")
                ack(true, "")
            }
            "toggle", "play", "pause", "fs", "seek", "mute", "maximize", "restore" -> {
                if (action == "toggle" || action == "fs") log("Experiment: $action per JavaScript")
                ack(sendVideo(action, arg), "")
            }
            else -> ack(false, "Unbekannte Video-Aktion")
        }
    }

    // ------------------------------------------------------------------ Login-Hilfe

    private fun registrableHost(host: String): String = host.split('.').takeLast(2).joinToString(".")

    private fun startLogin(user: String, pass: String, submit: Boolean, ack: (Boolean, String) -> Unit) {
        if (user.isEmpty() && pass.isEmpty()) { ack(false, "E-Mail oder Passwort fehlt"); return }
        val all = liveFrames()
        if (all.isEmpty()) { ack(false, "Seite noch nicht bereit"); return }
        val search = LoginSearch(user, pass, submit, ack)
        loginSearch = search
        all.forEach { post(it, JSONObject().put("cmd", "findlogin")) }
        main.postDelayed({ chooseLoginFrame(search) }, 700)
    }

    private fun chooseLoginFrame(s: LoginSearch) {
        if (loginSearch !== s) return
        val mainHost = Uri.parse(webView.url ?: "").host ?: ""
        fun trusted(f: FrameInfo): Boolean {
            val h = Uri.parse(f.origin).host ?: ""
            return f.isMain || (mainHost.isNotEmpty() && registrableHost(h) == registrableHost(mainHost))
        }
        val ok = s.candidates.filter { trusted(it.first) }
        val form = ok.filter { it.second.optBoolean("pw") || it.second.optBoolean("user") }
        val target = (form.firstOrNull { it.first.isMain } ?: form.firstOrNull())?.first
        if (target != null) {
            s.sent = true
            post(target, JSONObject().put("cmd", "login").put("user", s.user).put("pass", s.pass))
            main.postDelayed({
                if (loginSearch === s) { loginSearch = null; s.reply(false, "Formular hat nicht reagiert") }
            }, 1500)
            return
        }
        // Fallback: Feld, in das am TV gerade getippt wird (z. B. Formular in Shadow-DOM oder ungewöhnlich gebaut)
        val focused = ok.firstOrNull { !it.second.isNull("focus") && it.second.has("focus") }
        if (focused != null) {
            s.sent = true
            loginSearch = null
            typeLogin(s, focused.first, focused.second.optString("focus"))
            return
        }
        loginSearch = null
        s.diag?.let { d ->
            log("Login-Diagnose: ${d.optInt("inputs")} Eingabefelder (${d.optInt("visible")} sichtbar), Typen ${d.optJSONObject("types")}, " +
                "Shadow-DOM ${d.optInt("shadow")}, iframes ${d.optJSONArray("iframes")}")
        }
        val foreign = s.candidates.firstOrNull { !trusted(it.first) }
        if (foreign != null) {
            log("Login: Formular nur in fremdem Frame (${foreign.first.origin}) – nicht automatisch ausgefüllt")
            s.reply(false, "Anmeldung läuft über eine fremde Seite – tippe am TV ins E-Mail-Feld und sende erneut")
        } else {
            log("Login: kein Anmeldeformular erkannt")
            s.reply(false, "Kein Formular erkannt – tippe am TV ins E-Mail-Feld und sende dann erneut")
        }
    }

    /** Tippt die Daten als echte Tastendrücke ins fokussierte Feld. Das Passwort nur in ein Passwortfeld. */
    private fun typeLogin(s: LoginSearch, frame: FrameInfo, kind: String) {
        fun typeInto(text: String) {
            if (!injector.text(text)) post(frame, JSONObject().put("cmd", "insert").put("text", text))
        }
        fun typePassword() {
            if (s.pass.isEmpty()) { s.reply(true, "E-Mail eingetragen"); return }
            typeInto(s.pass)
            log("Login: Passwort ins Passwortfeld getippt")
            if (s.submit) { main.postDelayed({ injector.key(KeyEvent.KEYCODE_ENTER) }, 250); s.reply(true, "Eingetippt und abgeschickt") }
            else s.reply(true, "Eingetippt – am TV auf „Anmelden“ tippen")
        }
        if (kind == "password") { typePassword(); return }
        if (s.user.isEmpty()) { s.reply(false, "Fokus liegt auf einem Textfeld – für das Passwort ins Passwortfeld tippen"); return }
        typeInto(s.user)
        log("Login: E-Mail ins fokussierte Feld getippt")
        main.postDelayed({
            injector.key(KeyEvent.KEYCODE_TAB)
            main.postDelayed({
                pendingFocus = { k ->
                    if (k == "password") typePassword()
                    else s.reply(true, "E-Mail eingetragen – tippe am TV ins Passwortfeld und sende erneut")
                }
                post(frame, JSONObject().put("cmd", "focuskind"))
                main.postDelayed({
                    if (pendingFocus != null) { pendingFocus = null; s.reply(true, "E-Mail eingetragen – tippe am TV ins Passwortfeld und sende erneut") }
                }, 1000)
            }, 300)
        }, 200)
    }

    private fun onLoginFilled(o: JSONObject) {
        val s = loginSearch ?: return
        loginSearch = null
        val fields = o.optJSONArray("fields")
        val names = (0 until (fields?.length() ?: 0)).map { fields!!.getString(it) }
        log("Login: ${if (names.isEmpty()) "nichts" else names.joinToString(" + ")} eingetragen") // keine Werte!
        if (names.isEmpty()) { s.reply(false, "Felder gefunden, aber nichts eingetragen"); return }
        if (s.submit && names.contains("Passwort")) {
            main.postDelayed({ injector.key(KeyEvent.KEYCODE_ENTER) }, 250)
            s.reply(true, "Eingetragen und abgeschickt")
        } else if (!names.contains("Passwort")) {
            s.reply(true, "E-Mail eingetragen – weiter am TV, dann erneut für das Passwort")
        } else s.reply(true, "Eingetragen – am TV auf „Anmelden“ tippen")
    }

    private fun typeText(text: String) {
        if (text.isEmpty()) return
        if (injector.text(text)) {
            log("Text per nativen KeyEvents (${text.length} Zeichen)")
            return
        }
        // Zeichen ohne Tastaturbelegung (z. B. Umlaute/Emoji): Einfügen im fokussierten Frame
        val msg = JSONObject().put("cmd", "insert").put("text", text)
        val all = liveFrames()
        if (all.isEmpty()) evalTop(msg) else all.forEach { post(it, msg) }
        log("Text per JS insertText (Sonderzeichen enthalten)")
    }

    private fun applySettings(p: JSONObject) {
        var reload = false
        if (p.has("uaMode")) { settings.uaMode = p.getString("uaMode"); webView.settings.userAgentString = computeUa(); reload = true }
        if (p.has("suppressXrw")) { settings.suppressXrw = p.getBoolean("suppressXrw"); applyXrw(); reload = true }
        if (p.has("requireGesture")) {
            settings.requireGesture = p.getBoolean("requireGesture")
            webView.settings.mediaPlaybackRequiresUserGesture = settings.requireGesture; reload = true
        }
        if (p.has("clickMode")) settings.clickMode = p.getString("clickMode")
        if (p.has("scrollMode")) settings.scrollMode = p.getString("scrollMode")
        if (p.has("grantProtectedMedia")) settings.grantProtectedMedia = p.getBoolean("grantProtectedMedia")
        log("Einstellungen: ${settings.toJson()}${if (reload) " → Seite wird neu geladen" else ""}")
        if (reload) webView.reload()
    }

    fun jsScroll(x: Float, y: Float, dx: Float, dy: Float) {
        val msg = JSONObject().put("cmd", "scroll").put("x", x).put("y", y).put("dx", dx).put("dy", dy)
        val f = mainFrame()
        if (f != null) post(f, msg) else evalTop(msg)
    }

    private fun status(): JSONObject {
        val vf = videoFrame()
        return JSONObject()
            .put("type", "STATUS")
            .put("url", webView.url ?: "")
            .put("title", webView.title ?: "")
            .put("canGoBack", webView.canGoBack())
            .put("canGoForward", webView.canGoForward())
            .put("fullscreen", customView != null)
            .put("settings", settings.toJson())
            .put("video", vf?.let {
                JSONObject().put("origin", it.origin).put("main", it.isMain).put("count", it.videos)
                    .put("state", it.state ?: JSONObject.NULL)
            } ?: JSONObject.NULL)
    }

    private fun broadcastStatus() {
        server?.broadcast(status())
    }

    @SuppressLint("RestrictedApi")
    private fun collectDiag(reply: (JSONObject) -> Unit) {
        val report = Diagnostics.native(this, webView, defaultUa)
        report.put("settings", settings.toJson())
        report.put("features", JSONObject().put("documentStartScript", docStartOk).put("webMessageListener", bridgeOk)
            .put("requestedWithAllowList", WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST))
            .put("userAgentMetadata", WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)))
        report.put("currentPage", JSONObject().put("url", webView.url ?: "").put("title", webView.title ?: ""))
        var sent = false
        fun finish() {
            if (sent) return
            sent = true
            report.put("log", JSONArray(logBuffer.lines()))
            reply(JSONObject().put("type", "DIAG").put("report", report))
            log("Diagnosebericht erstellt")
        }
        val top = mainFrame()
        if (top == null) {
            report.put("page", "Hauptframe-Helper nicht erreichbar")
            finish(); return
        }
        pendingDiag = { o -> report.put("page", o.optJSONObject("page") ?: o); finish() }
        post(top, JSONObject().put("cmd", "diag"))
        main.postDelayed({ if (!sent) { report.put("page", "Timeout"); pendingDiag = null; finish() } }, 7000)
    }

    // ------------------------------------------------------------------ TV-Fernbedienung (D-Pad)

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        val up = e.action == KeyEvent.ACTION_UP
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (customView != null) return super.dispatchKeyEvent(e)
                if (down) {
                    val step = dp(10) * (1f + min(e.repeatCount, 24) / 4f)
                    val (dx, dy) = when (e.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> -step to 0f
                        KeyEvent.KEYCODE_DPAD_RIGHT -> step to 0f
                        KeyEvent.KEYCODE_DPAD_UP -> 0f to -step
                        else -> 0f to step
                    }
                    injector.moveWithEdgeScroll(dx, dy)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (down && e.repeatCount == 0) okLongHandled = false
                if (down && !okLongHandled && e.repeatCount > 0 && e.eventTime - e.downTime > 700) {
                    okLongHandled = true; togglePanel()
                }
                if (up && !okLongHandled) {
                    if (customView != null) injector.tapAt(root.width / 2f, root.height / 2f) else injector.click()
                }
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (up) handleBack()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (up) videoCommand("toggle", 0.0) { _, _ -> }
                return true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_GUIDE -> {
                if (up) togglePanel()
                return true
            }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun handleBack() {
        when {
            customView != null -> exitCustomView()
            panel.visibility == View.VISIBLE && everConnected -> togglePanel(false)
            webView.canGoBack() -> webView.goBack()
            else -> finish()
        }
    }
}
