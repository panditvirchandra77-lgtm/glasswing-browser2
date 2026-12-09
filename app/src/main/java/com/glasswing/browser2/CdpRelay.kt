package com.glasswing.browser2

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom

/**
 * CDP relay: exposes this app's WebView DevTools socket over TCP so an agent on the box
 * (OpenClaw / volleybot / Playwright connectOverCDP) can see and drive the WebView.
 *
 *   box  --TCP-->  <tun0 100.x>:9222/<token>/...  -->  localabstract:webview_devtools_remote_<pid>
 *
 * Security:
 *  - Binds ONLY to the Tailscale interface (tun0), never 0.0.0.0 / the carrier IP.
 *  - Peer IP must be in the allow-list (default: the box).
 *  - Every path must start with /<token>; the token is stripped before forwarding.
 *  - Off by default; kept alive by RelayService (foreground service + wakelock) while ON.
 *
 * The WebView DevTools server only accepts its own app uid (or adb shell), so the relay
 * must live inside this app; no adb is needed.
 */
class CdpRelay(
    private val port: Int,
    private val token: String,
    private val allow: Set<String>,
) {
    @Volatile private var server: ServerSocket? = null
    @Volatile var bindAddress: String? = null; private set

    private val upstreamName = "webview_devtools_remote_" + Process.myPid()

    /** Returns null on success, or an error message. */
    fun start(): String? {
        val ip = tailscaleIp() ?: return "Tailscale (tun0) nahi mila. Tailscale app ON karo."
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName(ip), port))
            server = ss
            bindAddress = ip
            Thread({ acceptLoop(ss) }, "cdp-relay-accept").apply { isDaemon = true }.start()
            null
        } catch (e: Exception) {
            "Relay start fail: ${e.message}"
        }
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        bindAddress = null
    }

    val running: Boolean get() = server?.isClosed == false

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val c = try { ss.accept() } catch (_: Exception) { break }
            val peer = c.inetAddress?.hostAddress ?: ""
            if (allow.isNotEmpty() && peer !in allow) {
                Log.w(TAG, "rejected peer $peer")
                try { c.close() } catch (_: Exception) {}
                continue
            }
            Thread({ handle(c) }, "cdp-relay-conn").apply { isDaemon = true }.start()
        }
    }

    private fun handle(client: Socket) {
        try {
            client.tcpNoDelay = true
            val cin = client.getInputStream()
            val cout = client.getOutputStream()
            val head = readHead(cin) ?: return client.close()
            val lines = head.split("\r\n")
            val reqLine = lines[0].split(" ")
            if (reqLine.size < 3) return client.close()
            val method = reqLine[0]
            val rawPath = reqLine[1]
            val prefix = "/$token"
            if (rawPath != prefix && !rawPath.startsWith("$prefix/") && !rawPath.startsWith("$prefix?")) {
                respond(cout, 403, "text/plain", "forbidden")
                return client.close()
            }
            var path = rawPath.removePrefix(prefix)
            if (path.isEmpty() || path.startsWith("?")) path = "/$path"
            val hostHdr = lines.firstOrNull { it.lowercase().startsWith("host:") }
                ?.substringAfter(':')?.trim() ?: "${bindAddress}:$port"
            val isUpgrade = lines.any { it.lowercase().startsWith("upgrade:") && it.lowercase().contains("websocket") }

            // Headers to forward, with Host rewritten to localhost (DevTools rejects odd hosts).
            // Origin is dropped too: DevTools rejects any non-local Origin with 403 (remote-allow-origins check);
            // a request with no Origin header is accepted.
            val fwdHeaders = lines.drop(1).filter {
                val l = it.lowercase()
                it.isNotEmpty() && !l.startsWith("host:") && !l.startsWith("origin:")
            }

            if (!isUpgrade && path.startsWith("/json")) {
                // Fetch upstream JSON, then rewrite ws URLs so they come back through us + token.
                val up = openUpstream()
                val uo = up.outputStream
                uo.write("$method $path HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray())
                uo.flush()
                val body = readHttpBody(up.inputStream)
                try { up.close() } catch (_: Exception) {}
                val fixed = rewriteJson(path, body, hostHdr)
                respond(cout, 200, "application/json; charset=UTF-8", fixed)
                return client.close()
            }

            // WebSocket (or anything else): forward head, then pipe both ways.
            val up = openUpstream()
            val sb = StringBuilder()
            sb.append("$method $path HTTP/1.1\r\n").append("Host: localhost\r\n")
            fwdHeaders.forEach { sb.append(it).append("\r\n") }
            sb.append("\r\n")
            up.outputStream.write(sb.toString().toByteArray())
            up.outputStream.flush()
            val t = Thread({ pipe(up.inputStream, cout); safeClose(client); safeClose(up) }, "cdp-up2c")
            t.isDaemon = true; t.start()
            pipe(cin, up.outputStream)
            safeClose(up); safeClose(client)
        } catch (e: Exception) {
            Log.w(TAG, "conn error: ${e.message}")
            safeClose(client)
        }
    }

    private fun openUpstream(): LocalSocket {
        val s = LocalSocket()
        s.connect(LocalSocketAddress(upstreamName, LocalSocketAddress.Namespace.ABSTRACT))
        return s
    }

    private fun rewriteJson(path: String, body: String, host: String): String {
        val wsBase = "ws://$host/$token"
        return try {
            if (path.startsWith("/json/version")) {
                val o = JSONObject(body)
                // WebView often omits the browser target URL; it still serves /devtools/browser.
                o.put("webSocketDebuggerUrl", "$wsBase/devtools/browser")
                o.toString()
            } else {
                val arr = JSONArray(body)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.optString("id")
                    if (id.isNotEmpty()) o.put("webSocketDebuggerUrl", "$wsBase/devtools/page/$id")
                    o.remove("devtoolsFrontendUrl")
                }
                arr.toString()
            }
        } catch (_: Exception) { body }
    }

    companion object {
        private const val TAG = "CdpRelay"

        fun newToken(): String {
            val b = ByteArray(16); SecureRandom().nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }

        /** IPv4 address of the Tailscale VPN interface (tun0, 100.64.0.0/10). */
        fun tailscaleIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && it.name.startsWith("tun") }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .map { it.hostAddress ?: "" }
                .firstOrNull { ip ->
                    val p = ip.split(".").mapNotNull { it.toIntOrNull() }
                    p.size == 4 && p[0] == 100 && p[1] in 64..127
                }
        } catch (_: Exception) { null }

        private fun readHead(inp: InputStream): String? {
            val buf = ByteArrayOutputStream()
            var last4 = 0
            while (buf.size() < 16384) {
                val b = inp.read()
                if (b < 0) return null
                buf.write(b)
                last4 = (last4 shl 8) or b
                if (last4 == 0x0D0A0D0A) return buf.toString("ISO-8859-1").trimEnd()
            }
            return null
        }

        private fun readHttpBody(inp: InputStream): String {
            val head = readHead(inp) ?: return ""
            val len = head.split("\r\n").firstOrNull { it.lowercase().startsWith("content-length:") }
                ?.substringAfter(':')?.trim()?.toIntOrNull()
            val out = ByteArrayOutputStream()
            val tmp = ByteArray(8192)
            if (len != null) {
                var left = len
                while (left > 0) {
                    val n = inp.read(tmp, 0, minOf(tmp.size, left)); if (n < 0) break
                    out.write(tmp, 0, n); left -= n
                }
            } else {
                while (true) { val n = inp.read(tmp); if (n < 0) break; out.write(tmp, 0, n) }
            }
            return out.toString("UTF-8")
        }

        private fun respond(out: OutputStream, code: Int, type: String, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val reason = if (code == 200) "OK" else "Forbidden"
            out.write(("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray())
            out.write(bytes); out.flush()
        }

        private fun pipe(inp: InputStream, out: OutputStream) {
            val buf = ByteArray(16384)
            try {
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); out.flush()
                }
            } catch (_: Exception) {}
        }

        private fun safeClose(c: Any?) {
            try { when (c) { is Socket -> c.close(); is LocalSocket -> c.close() } } catch (_: Exception) {}
        }
    }
}
