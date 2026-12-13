package com.samaliyan.portwatch

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.Certificate
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Decides which network the checks use, so a VPN can never fake a result. */
object Net {

    class Route(val state: NetState, val network: Network?)

    fun route(ctx: Context): Route {
        if (!vpnActive(ctx)) return Route(NetState.Normal, null)
        val direct = underlyingNetwork(ctx) ?: return Route(NetState.Blocked, null)
        // The VPN decides whether apps may go around it. Test it with a real socket.
        return try {
            Socket().use { direct.bindSocket(it) }
            Route(NetState.Direct, direct)
        } catch (_: Exception) {
            Route(NetState.Blocked, null)
        }
    }

    fun state(ctx: Context): NetState = route(ctx).state

    @Suppress("DEPRECATION")
    private fun vpnActive(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        if (cm != null) {
            val any = cm.allNetworks.any { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
            if (any) return true
        }
        // Fallback: some VPN apps are only visible as a network interface.
        return try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { ni ->
                ni.isUp && listOf("tun", "ppp", "wg", "ipsec", "utun").any { ni.name.startsWith(it) }
            }
        } catch (_: Exception) {
            false
        }
    }

    /** The real Wi-Fi / mobile / ethernet network under the VPN. Wi-Fi first. */
    @Suppress("DEPRECATION")
    private fun underlyingNetwork(ctx: Context): Network? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        val candidates = cm.allNetworks.mapNotNull { n ->
            val c = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            val rank = when {
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
                c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                else -> return@mapNotNull null
            }
            rank to n
        }
        return candidates.minByOrNull { it.first }?.second
    }
}

/** Low-level network checks. */
object Checker {

    /** [network] is set when a VPN is on: the check is forced onto that real network. */
    fun check(server: Server, probe: Probe, timeoutMs: Int, network: Network?): CheckResult {
        val port = probe.port
        if (probe.proto == Proto.PING) {
            // The ping tool cannot be forced around a VPN, so it would report the VPN, not the server.
            return if (network != null) result(server, probe, false, null, "Skipped: VPN on", skipped = true)
            else ping(server, probe, timeoutMs)
        }
        if (port == null) return result(server, probe, false, null, "No port")
        return try {
            when (probe.proto) {
                Proto.TCP -> tcp(server, probe, port, timeoutMs, network)
                Proto.UDP -> udp(server, probe, port, timeoutMs, network)
                Proto.HTTP, Proto.HTTPS -> http(server, probe, port, timeoutMs, network)
                Proto.TLS -> tls(server, probe, port, timeoutMs, network)
                Proto.DNS -> dns(server, probe, port, timeoutMs, network)
                Proto.SSH, Proto.FTP, Proto.SMTP, Proto.POP3, Proto.IMAP ->
                    banner(server, probe, port, timeoutMs, network)
                Proto.PING -> error("handled above")
            }
        } catch (e: Exception) {
            result(server, probe, false, null, describe(e))
        }
    }

    private fun result(
        server: Server, probe: Probe, ok: Boolean, ms: Long?, detail: String, skipped: Boolean = false,
    ) = CheckResult(server.id, server.name, probe, ok, ms, detail, skipped = skipped)

    private fun elapsedMs(start: Long) = (System.nanoTime() - start) / 1_000_000

    private fun resolve(host: String, network: Network?): InetAddress =
        network?.getByName(host) ?: InetAddress.getByName(host)

    /** A connected TCP socket on the right network. */
    private fun connect(host: String, port: Int, timeoutMs: Int, network: Network?): Socket {
        val address = resolve(host, network)
        val socket = Socket()
        try {
            network?.bindSocket(socket)
            socket.connect(InetSocketAddress(address, port), timeoutMs)
            socket.soTimeout = timeoutMs
        } catch (e: Exception) {
            socket.close()
            throw e
        }
        return socket
    }

    /**
     * Same idea as "telnet host port". After connecting we also wait for the first answer:
     * an immediate close or reset means a middlebox accepted the connection, not the server.
     */
    private fun tcp(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val start = System.nanoTime()
        connect(server.host, port, timeoutMs, network).use { socket ->
            val connectMs = elapsedMs(start)
            try {
                if (socket.getInputStream().read() == -1) return result(server, probe, false, null, "Closed")
            } catch (_: SocketTimeoutException) {
                // Connected and silent: a normal open port waiting for the client.
            }
            return result(server, probe, true, connectMs, "Open")
        }
    }

    /**
     * UDP has no handshake. A reply means open; "port unreachable" from the server means closed.
     * Silence is normal for many UDP services (WireGuard, OpenVPN...), so it does not count as down.
     */
    private fun udp(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val address = resolve(server.host, network)
        DatagramSocket().use { ds ->
            network?.bindSocket(ds)
            ds.soTimeout = timeoutMs
            ds.connect(InetSocketAddress(address, port))
            val start = System.nanoTime()
            val payload = "\r\n".toByteArray()
            return try {
                ds.send(DatagramPacket(payload, payload.size))
                ds.receive(DatagramPacket(ByteArray(1500), 1500))
                result(server, probe, true, elapsedMs(start), "Reply")
            } catch (_: PortUnreachableException) {
                result(server, probe, false, null, "Closed")
            } catch (_: SocketTimeoutException) {
                result(server, probe, true, null, "No reply (open or filtered)")
            }
        }
    }

    /** GET [Probe.arg]. Up for status 1xx-3xx. HTTPS also checks the certificate. */
    private fun http(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val path = probe.arg.ifEmpty { "/" }.let { if (it.startsWith("/")) it else "/$it" }
        val url = URL(probe.proto.id, server.host, port, path)
        val start = System.nanoTime()
        val conn = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", "PortWatch")
            conn.setRequestProperty("Connection", "close")
            val code = conn.responseCode
            val ms = elapsedMs(start)
            if (code < 0) return result(server, probe, false, null, "Not HTTP")
            if (conn is HttpsURLConnection) {
                certProblem(conn.serverCertificates)?.let { return result(server, probe, false, null, it) }
            }
            val text = conn.responseMessage?.takeIf { it.isNotBlank() }?.let { "$code $it" } ?: "$code"
            return result(server, probe, code < 400, if (code < 400) ms else null, text)
        } finally {
            conn.disconnect()
        }
    }

    /** TLS handshake on any port (e.g. 993, 465, 8443). Certificate must be valid for the host. */
    private fun tls(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val start = System.nanoTime()
        val raw = connect(server.host, port, timeoutMs, network)
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val sslSocket = try {
            factory.createSocket(raw, server.host, port, true) as SSLSocket
        } catch (e: Exception) {
            raw.close()
            throw e
        }
        sslSocket.use { ssl ->
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            val ms = elapsedMs(start)
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(server.host, ssl.session)) {
                return result(server, probe, false, null, "Cert name mismatch")
            }
            certProblem(ssl.session.peerCertificates)?.let { return result(server, probe, false, null, it) }
            return result(server, probe, true, ms, "Handshake OK")
        }
    }

    /** Warn before the certificate runs out, so there is time to renew it. */
    private fun certProblem(certs: Array<out Certificate>?): String? {
        val cert = certs?.firstOrNull() as? X509Certificate ?: return null
        val days = (cert.notAfter.time - System.currentTimeMillis()) / 86_400_000L
        return when {
            days < 0 -> "Cert expired"
            days < CERT_WARN_DAYS -> "Cert expires in $days days"
            else -> null
        }
    }

    private const val CERT_WARN_DAYS = 7

    /** Asks the server for an A record. A real answer, even "no such name", means DNS works. */
    private fun dns(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val name = probe.arg.ifEmpty { DEFAULT_DNS_NAME }
        val id = (0..0xFFFF).random()
        val query = dnsQuery(id, name) ?: return result(server, probe, false, null, "Bad name")
        val address = resolve(server.host, network)
        DatagramSocket().use { ds ->
            network?.bindSocket(ds)
            ds.soTimeout = timeoutMs
            ds.connect(InetSocketAddress(address, port))
            val start = System.nanoTime()
            ds.send(DatagramPacket(query, query.size))
            val buf = ByteArray(1500)
            val deadline = start + timeoutMs * 1_000_000L
            while (true) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    ds.receive(pkt)
                } catch (_: PortUnreachableException) {
                    return result(server, probe, false, null, "Closed")
                } catch (_: SocketTimeoutException) {
                    return result(server, probe, false, null, "No reply")
                }
                val ms = elapsedMs(start)
                val n = pkt.length
                val isOurs = n >= 12 &&
                    ((buf[0].toInt() and 0xFF) shl 8 or (buf[1].toInt() and 0xFF)) == id &&
                    (buf[2].toInt() and 0x80) != 0
                if (!isOurs) {
                    // Stray packet: keep waiting for our answer until the timeout.
                    val left = (deadline - System.nanoTime()) / 1_000_000
                    if (left <= 0) return result(server, probe, false, null, "No reply")
                    ds.soTimeout = left.toInt().coerceAtLeast(1)
                    continue
                }
                return when (val rcode = buf[3].toInt() and 0x0F) {
                    0 -> result(server, probe, true, ms, "Answer")
                    3 -> result(server, probe, true, ms, "No such name")
                    2 -> result(server, probe, false, null, "Server failure")
                    5 -> result(server, probe, false, null, "Refused")
                    else -> result(server, probe, false, null, "DNS error $rcode")
                }
            }
        }
    }

    const val DEFAULT_DNS_NAME = "example.com"

    private fun dnsQuery(id: Int, name: String): ByteArray? {
        val labels = name.trim().trimEnd('.').split('.')
        if (labels.any { it.isEmpty() || it.length > 63 || it.any { c -> c.code > 127 } }) return null
        val out = ByteArrayOutputStream()
        out.write(id shr 8); out.write(id and 0xFF)
        out.write(0x01); out.write(0x00) // standard query, recursion desired
        out.write(0); out.write(1) // 1 question
        repeat(6) { out.write(0) } // no answer, authority or extra records
        for (l in labels) {
            out.write(l.length)
            out.write(l.toByteArray(Charsets.US_ASCII))
        }
        out.write(0)
        out.write(0); out.write(1) // type A
        out.write(0); out.write(1) // class IN
        return out.toByteArray().takeIf { it.size <= 512 }
    }

    /** Text protocols where the server speaks first. The greeting shows the service is really there. */
    private fun banner(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val start = System.nanoTime()
        connect(server.host, port, timeoutMs, network).use { socket ->
            val line: String? = try {
                readLine(socket.getInputStream())
            } catch (_: SocketTimeoutException) {
                return result(server, probe, false, null, "No greeting")
            }
            if (line == null) return result(server, probe, false, null, "Closed")
            val ms = elapsedMs(start)
            val ok = when (probe.proto) {
                Proto.SSH -> line.startsWith("SSH-")
                Proto.FTP, Proto.SMTP -> line.startsWith("220")
                Proto.POP3 -> line.startsWith("+OK")
                Proto.IMAP -> line.startsWith("* OK") || line.startsWith("* PREAUTH")
                else -> false
            }
            // Say goodbye so the server does not log an aborted session.
            val bye = when (probe.proto) {
                Proto.FTP, Proto.SMTP, Proto.POP3 -> "QUIT\r\n"
                Proto.IMAP -> "a1 LOGOUT\r\n"
                else -> null
            }
            if (bye != null) try {
                socket.getOutputStream().apply { write(bye.toByteArray()); flush() }
            } catch (_: Exception) {
            }
            return if (ok) result(server, probe, true, ms, "Ready")
            else result(server, probe, false, null, "Unexpected: " + line.take(40))
        }
    }

    /** First line, at most 512 bytes. Null when the server closes without sending anything. */
    private fun readLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() < 512) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code) break
            bytes.write(b)
        }
        if (bytes.size() == 0) return null
        return bytes.toString(Charsets.ISO_8859_1.name()).trim()
    }

    private val timeRegex = Regex("time[=<]([0-9.]+)")

    private fun ping(server: Server, probe: Probe, timeoutMs: Int): CheckResult {
        val waitSec = ((timeoutMs + 999) / 1000).coerceAtLeast(1)
        return try {
            val p = ProcessBuilder("ping", "-c", "1", "-W", waitSec.toString(), server.host)
                .redirectErrorStream(true)
                .start()
            val finished = p.waitFor((waitSec + 2).toLong(), TimeUnit.SECONDS)
            if (!finished) {
                p.destroy()
                return CheckResult(server.id, server.name, probe, false, null, "Timeout")
            }
            val out = p.inputStream.bufferedReader().readText()
            if (p.exitValue() == 0) {
                val ms = timeRegex.find(out)?.groupValues?.get(1)?.toDoubleOrNull()?.toLong()
                CheckResult(server.id, server.name, probe, true, ms, "Reply")
            } else {
                val detail = if (out.contains("unknown host", true)) "Unknown host" else "No reply"
                CheckResult(server.id, server.name, probe, false, null, detail)
            }
        } catch (e: Exception) {
            // Fallback when the ping binary is not available.
            try {
                val start = System.nanoTime()
                val ok = InetAddress.getByName(server.host).isReachable(timeoutMs)
                val ms = (System.nanoTime() - start) / 1_000_000
                CheckResult(server.id, server.name, probe, ok, if (ok) ms else null, if (ok) "Reply" else "No reply")
            } catch (e2: Exception) {
                CheckResult(server.id, server.name, probe, false, null, describe(e2))
            }
        }
    }

    private fun describe(e: Exception): String = when (e) {
        is SSLPeerUnverifiedException -> "Cert name mismatch"
        is SSLHandshakeException -> when {
            causes(e).any { it is CertificateExpiredException } -> "Cert expired"
            causes(e).any { it is CertificateNotYetValidException } -> "Cert not yet valid"
            causes(e).any { it is CertPathValidatorException } -> "Cert not trusted"
            else -> "TLS error"
        }
        is SSLException -> "TLS error"
        is SocketTimeoutException -> "Timeout"
        is PortUnreachableException -> "Closed"
        is ConnectException -> if (e.message?.contains("refused", true) == true) "Refused" else "Connect failed"
        is NoRouteToHostException -> "No route"
        is UnknownHostException -> "Unknown host"
        is SocketException -> if (e.message?.contains("reset", true) == true) "Closed" else "Connection error"
        is EOFException -> "Closed"
        is IOException -> "Connection error"
        else -> e.javaClass.simpleName
    }

    private fun causes(e: Throwable): Sequence<Throwable> = generateSequence(e) { it.cause }.take(10)
}

/** Runs checks, records state changes and sends alerts. Used by the UI and the service. */
object Engine {
    private val mutex = Mutex()

    suspend fun check(ctx: Context, only: Server? = null) = mutex.withLock {
        val app = ctx.applicationContext
        val servers = if (only != null) listOf(only) else Store.servers(app)
        if (servers.isEmpty()) return@withLock
        Live.checking.value = true
        try {
            val route = Net.route(app)
            Live.net.value = route.state
            val map = Live.results.value.toMutableMap()

            if (route.state == NetState.Blocked) {
                // Never report results we cannot trust. No history, no down alerts.
                for (s in servers) for (p in s.targets()) {
                    val r = CheckResult(s.id, s.name, p, false, null, "Paused: VPN on", skipped = true)
                    map[r.key] = r
                }
                Live.results.value = map
                Live.lastRun.value = System.currentTimeMillis()
                if (!Store.pausedNotified(app)) {
                    Notifier.paused(app)
                    Store.setPausedNotified(app, true)
                }
                return@withLock
            }
            Store.setPausedNotified(app, false)

            val timeout = Store.timeoutMs(app)
            val results = coroutineScope {
                servers.flatMap { s ->
                    s.targets().map { p -> async(Dispatchers.IO) { Checker.check(s, p, timeout, route.network) } }
                }.awaitAll()
            }
            val db = HistoryDb.get(app)
            for (r in results) {
                map[r.key] = r
                if (r.skipped) continue
                val prev = Store.lastState(app, r.key)
                if (prev != r.ok) {
                    db.add(r)
                    Store.setLastState(app, r.key, r.ok)
                    if (!r.ok) Notifier.down(app, r)
                    else if (prev == false && Store.notifyRecovery(app)) Notifier.up(app, r)
                }
            }
            Live.results.value = map
            Live.lastRun.value = System.currentTimeMillis()
        } finally {
            Live.checking.value = false
        }
    }
}
