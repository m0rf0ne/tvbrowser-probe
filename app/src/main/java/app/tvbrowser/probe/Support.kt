package app.tvbrowser.probe

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaDrm
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

class ProbeSettings {
    var uaMode = "default"          // default | clean | desktop
    var suppressXrw = false         // X-Requested-With-Header unterdrücken
    var clickMode = "touch"         // touch | mouse
    var scrollMode = "wheel"        // wheel | js
    var requireGesture = true       // WebSettings.mediaPlaybackRequiresUserGesture
    var grantProtectedMedia = true  // Widevine-Berechtigung automatisch gewähren
    var pageZoom = 100              // Seitengröße in % (CSS-Zoom im Hauptframe)

    fun toJson(): JSONObject = JSONObject()
        .put("uaMode", uaMode).put("suppressXrw", suppressXrw).put("clickMode", clickMode)
        .put("scrollMode", scrollMode).put("requireGesture", requireGesture)
        .put("grantProtectedMedia", grantProtectedMedia).put("pageZoom", pageZoom)
}

class FrameInfo(val proxy: JavaScriptReplyProxy, val origin: String, val isMain: Boolean) {
    var href = ""
    var videos = 0
    var maxArea = 0.0
    var state: JSONObject? = null
    var lastSeen = 0L
}

class LogBuffer(private val max: Int) {
    private val lines = ArrayDeque<String>()
    @Synchronized fun add(l: String) { lines.addLast(l); while (lines.size > max) lines.removeFirst() }
    @Synchronized fun lines(): List<String> = lines.toList()
}

object Net {
    fun localIpv4(): String? = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }?.hostAddress
    } catch (e: Exception) { null }
}

object Qr {
    fun bitmap(text: String, size: Int): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }
}

/** Bonjour/mDNS-Veröffentlichung als _tvbrowser._tcp (für die spätere native iOS-App). */
class NsdHelper(ctx: Context, private val port: Int, private val log: (String) -> Unit) {
    private val mgr = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registered = false
    private val listener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) { registered = true; log("Bonjour: veröffentlicht als '${info.serviceName}' (_tvbrowser._tcp:$port)") }
        override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) { log("Bonjour: Registrierung fehlgeschlagen ($code)") }
        override fun onServiceUnregistered(info: NsdServiceInfo) { registered = false }
        override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
    }

    fun register(name: String) {
        val info = NsdServiceInfo().apply { serviceName = name; serviceType = "_tvbrowser._tcp"; setPort(port) }
        try { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) } catch (e: Exception) { log("Bonjour: ${e.message}") }
    }

    fun unregister() { if (registered) try { mgr.unregisterService(listener) } catch (_: Exception) {} }
}

object Diagnostics {
    private val WIDEVINE: UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    fun native(ctx: Context, wv: WebView, defaultUa: String): JSONObject {
        val o = JSONObject()
        val dm = ctx.resources.displayMetrics
        o.put("device", JSONObject()
            .put("manufacturer", Build.MANUFACTURER).put("brand", Build.BRAND).put("model", Build.MODEL)
            .put("device", Build.DEVICE).put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
            .put("isTv", ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK))
            .put("display", "${dm.widthPixels}x${dm.heightPixels} @ ${dm.densityDpi}dpi (density ${dm.density})"))
        val pkg = WebViewCompat.getCurrentWebViewPackage(ctx)
        o.put("webview", JSONObject().put("package", pkg?.packageName ?: "?").put("version", pkg?.versionName ?: "?"))
        o.put("defaultUserAgent", defaultUa)
        o.put("activeUserAgent", wv.settings.userAgentString)
        o.put("widevine", widevine())
        o.put("decoders", decoders())
        return o
    }

    private fun widevine(): JSONObject {
        val o = JSONObject()
        if (!MediaDrm.isCryptoSchemeSupported(WIDEVINE)) return o.put("supported", false)
        o.put("supported", true)
        var drm: MediaDrm? = null
        try {
            drm = MediaDrm(WIDEVINE)
            for (k in listOf("securityLevel", "version", "systemId", "vendor", "hdcpLevel", "maxHdcpLevel")) {
                try { o.put(k, drm.getPropertyString(k)) } catch (_: Exception) {}
            }
            if (Build.VERSION.SDK_INT >= 28) {
                o.put("connectedHdcpLevelCode", drm.connectedHdcpLevel)
                o.put("maxHdcpLevelCode", drm.maxHdcpLevel)
            }
        } catch (e: Exception) {
            o.put("error", e.toString())
        } finally {
            if (drm != null) {
                if (Build.VERSION.SDK_INT >= 28) drm.close() else @Suppress("DEPRECATION") drm.release()
            }
        }
        return o
    }

    private fun decoders(): JSONObject {
        val o = JSONObject()
        val mimes = mapOf("h264" to "video/avc", "hevc" to "video/hevc", "vp9" to "video/x-vnd.on2.vp9", "av1" to "video/av01")
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
        for ((k, mime) in mimes) {
            val list = infos.filter { info -> info.supportedTypes.any { it.equals(mime, true) } }
            val secure = list.any {
                try { it.getCapabilitiesForType(mime).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback) } catch (_: Exception) { false }
            }
            o.put(k, JSONObject().put("decoders", JSONArray(list.map { it.name })).put("secureDecoder", secure))
        }
        return o
    }
}

/**
 * Lokaler HTTP- + WebSocket-Server. Liefert die Fernbedienungs-Webseite aus und nimmt Befehle an.
 * PoC: Klartext-HTTP im LAN, Zugriff nur mit Token aus dem QR-Code. (Produktiv: TLS + Pinning, siehe README)
 */
class RemoteServer(
    port: Int,
    private val assets: AssetManager,
    val token: String,
    private val onCommand: (JSONObject, (JSONObject) -> Unit) -> Unit,
    private val onClients: (Int) -> Unit,
) : NanoWSD(null, port) {

    companion object {
        fun newToken(): String {
            val b = ByteArray(16); SecureRandom().nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }
    }

    private val clients = CopyOnWriteArraySet<Client>()
    private val out = Executors.newSingleThreadExecutor()

    override fun serve(session: IHTTPSession): Response {
        if (isWebsocketRequested(session)) {
            val t = session.parameters["t"]?.firstOrNull()
            if (t != token) return newFixedLengthResponse(Response.Status.FORBIDDEN, NanoHTTPD.MIME_PLAINTEXT, "Token ungültig")
            return super.serve(session)
        }
        return when (session.uri) {
            "/", "/remote", "/index.html" -> asset("remote.html", "text/html; charset=utf-8")
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "Nicht gefunden")
        }
    }

    private fun asset(name: String, mime: String): Response {
        val bytes = assets.open(name).use { it.readBytes() }
        return newFixedLengthResponse(Response.Status.OK, mime, ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket = Client(handshake)

    fun broadcast(o: JSONObject) {
        if (clients.isEmpty() || out.isShutdown) return
        val s = o.toString()
        out.execute { clients.forEach { c -> try { c.send(s) } catch (e: IOException) { drop(c) } } }
    }

    private fun drop(c: Client) { if (clients.remove(c)) onClients(clients.size) }
    private fun add(c: Client) { if (clients.add(c)) onClients(clients.size) }

    override fun stop() {
        super.stop()
        out.shutdownNow()
    }

    inner class Client(h: IHTTPSession) : WebSocket(h) {
        override fun onOpen() = add(this)
        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) = drop(this)
        override fun onPong(pong: WebSocketFrame?) {}
        override fun onException(exception: IOException?) = drop(this)
        override fun onMessage(message: WebSocketFrame) {
            add(this) // falls onOpen nicht kam
            val o = try { JSONObject(message.textPayload) } catch (e: Exception) { return }
            onCommand(o) { reply ->
                val s = reply.toString()
                if (!out.isShutdown) out.execute { try { send(s) } catch (e: IOException) { drop(this) } }
            }
        }
    }
}
