package com.samaliyan.portwatch

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MalformedURLException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.SecureRandom
import java.security.cert.CertPathValidatorException
import java.security.cert.Certificate
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** Decides which network the checks use, so a VPN can never fake a result. */
object Net {

    class Route(val state: NetState, val network: Network?)

    fun route(ctx: Context): Route {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return Route(NetState.Normal, null)
        if (!vpnActive(cm)) {
            return if (cm.activeNetwork == null) Route(NetState.Offline, null) else Route(NetState.Normal, null)
        }
        val direct = underlyingNetwork(cm) ?: return Route(NetState.Blocked, null)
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
    private fun vpnActive(cm: ConnectivityManager): Boolean = cm.allNetworks.any { n ->
        cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    /** The real Wi-Fi / ethernet / mobile network under the VPN. Working (validated) networks first. */
    @Suppress("DEPRECATION")
    private fun underlyingNetwork(cm: ConnectivityManager): Network? {
        val candidates = cm.allNetworks.mapNotNull { n ->
            val c = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            val kind = when {
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
                c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                else -> return@mapNotNull null
            }
            val validated = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            (if (validated) 0 else 10) + kind to n
        }
        return candidates.minByOrNull { it.first }?.second
    }
}

/** Low-level network checks. Every check closes what it opens and never throws. */
object Checker {

    const val DEFAULT_DNS_NAME = "example.com"
    const val PING_COUNT = 4
    /** Ping counts as a warning from this much packet loss. */
    const val PING_LOSS_WARN = 50
    private const val CERT_WARN_DAYS = 14

    /** Implicit-TLS ports for mail and FTP: the greeting comes inside TLS. */
    private val IMPLICIT_TLS = setOf(465, 990, 993, 995)

    /** Longest a single check may take, whatever the server does. Used by the engine as a hard limit. */
    fun hardLimitMs(timeoutMs: Int) = 3L * timeoutMs + bannerWait(timeoutMs) + 2_000

    /** Mail servers often wait a few seconds before the greeting on purpose. */
    private fun bannerWait(timeoutMs: Int) = maxOf(timeoutMs, 8_000)

    /** [network] is set when a VPN is on: the check is forced onto that real network. */
    fun check(server: Server, probe: Probe, timeoutMs: Int, network: Network?): CheckResult {
        val port = probe.port
        if (probe.proto == Proto.PING) {
            // The ping tool cannot be forced around a VPN, so it would report the VPN, not the server.
            return if (network != null) result(server, probe, false, null, en("Skipped: VPN on"), skipped = true)
            else ping(server, probe, timeoutMs)
        }
        if (port == null) return result(server, probe, false, null, en("No port"))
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
        server: Server, probe: Probe, ok: Boolean, ms: Long?, detail: String,
        skipped: Boolean = false, warn: Boolean = false, loss: Int? = null, jitter: Long? = null,
    ) = CheckResult(server.id, server.name, probe, ok, ms, detail, skipped = skipped, warn = warn, loss = loss, jitter = jitter)

    private fun elapsedMs(start: Long) = (System.nanoTime() - start) / 1_000_000

    private fun resolveAll(host: String, network: Network?): List<InetAddress> =
        (network?.getAllByName(host) ?: InetAddress.getAllByName(host)).toList()

    /** For UDP, which cannot detect a broken route by connecting: prefer IPv4, which almost always works. */
    private fun resolveForUdp(host: String, network: Network?): InetAddress =
        resolveAll(host, network).let { all -> all.firstOrNull { it !is Inet6Address } ?: all.first() }

    /**
     * A connected TCP socket on the right network. Tries each address of the host in turn
     * (IPv6 and IPv4), like a browser, so one broken address family does not mean "down".
     */
    private fun connect(host: String, port: Int, timeoutMs: Int, network: Network?): Socket {
        val addresses = resolveAll(host, network)
        var last: Exception = UnknownHostException(host)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        for ((i, address) in addresses.withIndex()) {
            val left = ((deadline - System.nanoTime()) / 1_000_000).toInt()
            if (left <= 0 && i > 0) break
            // With several addresses, the first may use only half the time, so the next one still gets a try.
            val budget = if (i == 0 && addresses.size > 1) timeoutMs / 2 else left
            val socket = Socket()
            try {
                network?.bindSocket(socket)
                socket.connect(InetSocketAddress(address, port), budget.coerceAtLeast(500))
                socket.soTimeout = timeoutMs
                return socket
            } catch (e: Exception) {
                socket.close()
                last = e
            }
        }
        throw last
    }

    /**
     * Same idea as "telnet host port". After connecting we also wait for the first answer:
     * an immediate close or reset means a middlebox accepted the connection, not the server.
     */
    private fun tcp(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val start = System.nanoTime()
        connect(server.host, port, timeoutMs, network).use { socket ->
            val connectMs = elapsedMs(start)
            // Half the timeout is enough to see an instant close, and keeps checks quick.
            socket.soTimeout = (timeoutMs / 2).coerceAtLeast(300)
            try {
                if (socket.getInputStream().read() == -1) return result(server, probe, false, null, en("Closed"))
            } catch (_: SocketTimeoutException) {
                // Connected and silent: a normal open port waiting for the client.
            }
            return result(server, probe, true, connectMs, en("Open"))
        }
    }

    /**
     * UDP has no handshake. A reply means open; "port unreachable" from the server means closed.
     * Many UDP services (WireGuard, OpenVPN...) never answer unknown packets, so silence counts as
     * up unless the user asked for a reply ([Probe.expectReply]).
     */
    private fun udp(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val address = resolveForUdp(server.host, network)
        DatagramSocket().use { ds ->
            network?.bindSocket(ds)
            ds.soTimeout = timeoutMs
            ds.connect(InetSocketAddress(address, port))
            val start = System.nanoTime()
            val payload = "\r\n".toByteArray()
            return try {
                ds.send(DatagramPacket(payload, payload.size))
                ds.receive(DatagramPacket(ByteArray(1500), 1500))
                result(server, probe, true, elapsedMs(start), en("Reply"))
            } catch (_: PortUnreachableException) {
                result(server, probe, false, null, en("Closed"))
            } catch (_: SocketTimeoutException) {
                if (probe.expectReply) result(server, probe, false, null, en("No reply"))
                else result(server, probe, true, null, en("No reply (open or filtered)"))
            }
        }
    }

    /** GET [Probe.arg]. Up for status 100–399 and 401 (server works, needs a login). */
    private fun http(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val path = probe.arg.ifEmpty { "/" }
        val url = URL(probe.proto.id, server.host, port, path)
        val start = System.nanoTime()
        // NO_PROXY: test the server itself, not a proxy set on the Wi-Fi.
        val conn = (network?.openConnection(url, Proxy.NO_PROXY) ?: url.openConnection(Proxy.NO_PROXY)) as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", "PortWatch")
            conn.setRequestProperty("Connection", "close")
            // Accept-Encoding is left to the HTTP stack: set by hand, it would hand over compressed bytes.
            for ((k, v) in Input.headerLines(probe.header)) {
                if (!k.equals("Accept-Encoding", ignoreCase = true)) conn.setRequestProperty(k, v)
            }
            if (conn is HttpsURLConnection && probe.insecure) {
                conn.sslSocketFactory = trustAll.socketFactory
                conn.hostnameVerifier = HostnameVerifier { _, _ -> true }
            }
            val code = conn.responseCode
            val ms = elapsedMs(start)
            if (code < 0) return result(server, probe, false, null, en("Not HTTP"))
            val certNote = if (conn is HttpsURLConnection) certExpiry(conn.serverCertificates) else null
            val text = conn.responseMessage?.takeIf { it.isNotBlank() }?.let { "$code $it" } ?: "$code"
            if (certNote?.expired == true) return result(server, probe, false, null, certNote.text)
            val expected = probe.expectStatus
            val up = if (expected != null) code == expected else code < 400 || code == 401
            if (!up) return result(server, probe, false, null, if (expected != null) "Status $code, expected $expected" else text)
            if (probe.keyword.isNotEmpty()) {
                val body = readBody(conn, code, start + timeoutMs * 2_000_000L)
                if (!body.contains(probe.keyword, ignoreCase = true)) return result(server, probe, false, null, en("Text not found"))
            }
            val slow = probe.slowMs?.let { ms > it } == true
            return result(
                server, probe, true, ms,
                when {
                    certNote != null -> certNote.text
                    slow -> "Slow: $ms ms"
                    else -> text
                },
                warn = certNote != null || slow,
            )
        } finally {
            conn.disconnect()
        }
    }

    /**
     * The page as text, at most 1 MB, in the charset the server names (UTF-8 if none).
     * Stops at [deadline] (nanoTime): a server sending a byte at a time must not hold the thread for hours.
     */
    private fun readBody(conn: HttpURLConnection, code: Int, deadline: Long): String {
        val stream = (if (code >= 400) conn.errorStream else conn.inputStream) ?: return ""
        val charset = conn.contentType?.let { Regex("charset=([^;\\s]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
            ?.let { runCatching { charset(it.trim('"')) }.getOrNull() } ?: Charsets.UTF_8
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (out.size() < 1_000_000 && System.nanoTime() < deadline) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            return String(out.toByteArray(), charset)
        }
    }

    /** True if any of the hosts accepts a TCP connection: the internet itself works. */
    fun reachable(host: String, port: Int, timeoutMs: Int, network: Network?): Boolean = try {
        connect(host, port, timeoutMs, network).close()
        true
    } catch (_: Exception) {
        false
    }

    /** TLS handshake on any port (e.g. 993, 465, 8443). Certificate must be valid for the host. */
    private fun tls(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val start = System.nanoTime()
        wrapTls(connect(server.host, port, timeoutMs, network), server.host, port, probe.insecure).use { ssl ->
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            val ms = elapsedMs(start)
            if (!probe.insecure && !HttpsURLConnection.getDefaultHostnameVerifier().verify(server.host, ssl.session)) {
                return result(server, probe, false, null, en("Cert name mismatch"))
            }
            val note = certExpiry(ssl.session.peerCertificates)
            return when {
                note == null -> result(server, probe, true, ms, en("Handshake OK"))
                note.expired -> result(server, probe, false, null, note.text)
                else -> result(server, probe, true, ms, note.text, warn = true)
            }
        }
    }

    private fun wrapTls(raw: Socket, host: String, port: Int, insecure: Boolean): SSLSocket {
        try {
            val factory = if (insecure) trustAll.socketFactory else SSLSocketFactory.getDefault() as SSLSocketFactory
            return factory.createSocket(raw, host, port, true) as SSLSocket
        } catch (e: Exception) {
            raw.close()
            throw e
        }
    }

    /** For self-signed servers, only when the user asked for it on that check. */
    private val trustAll: SSLContext by lazy {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), SecureRandom()) }
    }

    private class CertNote(val text: String, val expired: Boolean)

    /** Note when the certificate runs out soon, so there is time to renew it. */
    private fun certExpiry(certs: Array<out Certificate>?): CertNote? {
        val cert = certs?.firstOrNull() as? X509Certificate ?: return null
        val left = cert.notAfter.time - System.currentTimeMillis()
        if (left < 0) return CertNote(en("Cert expired"), true)
        val days = left / 86_400_000L
        if (days >= CERT_WARN_DAYS) return null
        return CertNote(if (days == 0L) en("Cert expires today") else "Cert expires in $days days", false)
    }

    /** Asks the server for an A record. Any well-formed answer means the DNS server is working. */
    private fun dns(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val name = probe.arg.ifEmpty { DEFAULT_DNS_NAME }
        val id = (0..0xFFFF).random()
        val query = Dns.query(id, name) ?: return result(server, probe, false, null, en("Bad name"))
        val address = resolveForUdp(server.host, network)
        DatagramSocket().use { ds ->
            network?.bindSocket(ds)
            ds.connect(InetSocketAddress(address, port))
            val start = System.nanoTime()
            val deadline = start + timeoutMs * 1_000_000L
            ds.send(DatagramPacket(query, query.size))
            val buf = ByteArray(1500)
            while (true) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) return result(server, probe, false, null, en("No reply"))
                ds.soTimeout = left.toInt().coerceAtLeast(1)
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    ds.receive(pkt)
                } catch (_: PortUnreachableException) {
                    return result(server, probe, false, null, en("Closed"))
                } catch (_: SocketTimeoutException) {
                    return result(server, probe, false, null, en("No reply"))
                }
                // Stray packet: keep waiting for our answer until the deadline.
                val rcode = Dns.rcode(buf, pkt.length, id) ?: continue
                val ms = elapsedMs(start)
                return when (rcode) {
                    0 -> result(server, probe, true, ms, en("Answer"))
                    3 -> result(server, probe, true, ms, en("No such name"))
                    // An authoritative-only server refuses other zones, but it is running.
                    5 -> result(server, probe, true, ms, en("Refused (server answers)"))
                    2 -> result(server, probe, false, null, en("Server failure"))
                    else -> result(server, probe, false, null, "DNS error $rcode")
                }
            }
        }
    }

    /**
     * Text protocols where the server speaks first. The greeting shows the service is really there.
     * On 465/990/993/995 the greeting comes inside TLS.
     */
    private fun banner(server: Server, probe: Probe, port: Int, timeoutMs: Int, network: Network?): CheckResult {
        val start = System.nanoTime()
        var socket: Socket = connect(server.host, port, timeoutMs, network)
        if (port in IMPLICIT_TLS && probe.proto != Proto.SSH) {
            socket = wrapTls(socket, server.host, port, insecure = true)
        }
        socket.use { s ->
            s.soTimeout = bannerWait(timeoutMs)
            val input = s.getInputStream()
            val greeting = try {
                Banner.read(probe.proto) { readLine(input) }
            } catch (_: SocketTimeoutException) {
                return result(server, probe, false, null, en("No greeting"))
            }
            val ms = elapsedMs(start)
            // Say goodbye only after the full greeting: talking early gets clients blocked (postscreen).
            val bye = when (probe.proto) {
                Proto.FTP, Proto.SMTP, Proto.POP3 -> "QUIT\r\n"
                Proto.IMAP -> "a1 LOGOUT\r\n"
                else -> null
            }
            if (bye != null && greeting.ok) try {
                s.getOutputStream().apply { write(bye.toByteArray()); flush() }
            } catch (_: Exception) {
            }
            return if (greeting.ok) result(server, probe, true, ms, en("Ready"))
            else result(server, probe, false, null, greeting.detail)
        }
    }

    /** One line, at most 512 bytes. Null when the server closed the connection. */
    private fun readLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        var any = false
        while (bytes.size() < 512) {
            val b = input.read()
            if (b == -1) break
            any = true
            if (b == '\n'.code) break
            bytes.write(b)
        }
        if (!any) return null
        return bytes.toString(Charsets.ISO_8859_1.name()).trim()
    }

    /**
     * Uses the system ping tool: [PING_COUNT] packets, for loss and jitter. The host is resolved first,
     * so IPv6 gets ping6 and no text reaches the tool.
     */
    private fun ping(server: Server, probe: Probe, timeoutMs: Int): CheckResult {
        val waitSec = ((timeoutMs + 999) / 1000).coerceAtLeast(1)
        val address = try {
            InetAddress.getAllByName(server.host).let { all -> all.firstOrNull { it !is Inet6Address } ?: all.first() }
        } catch (e: Exception) {
            return result(server, probe, false, null, describe(e))
        }
        val tool = if (address is Inet6Address) "ping6" else "ping"
        val target = address.hostAddress ?: server.host
        return try {
            var run = runTool(
                listOf(tool, "-c", PING_COUNT.toString(), "-i", "0.2", "-W", waitSec.toString(), "-w", (waitSec + 1).toString(), target),
                waitSec + 3,
            ) ?: return result(server, probe, false, null, en("Timeout"))
            var stats = PingOutput.parse(run.second)
            // Exit code 2 without a summary: this ping does not accept the options. Fall back to one packet.
            if (stats == null && run.first > 1) {
                run = runTool(listOf(tool, "-c", "1", "-W", waitSec.toString(), target), waitSec + 2)
                    ?: return result(server, probe, false, null, en("Timeout"))
                stats = PingOutput.parse(run.second)
            }
            val received = stats?.received ?: if (run.first == 0) 1 else 0
            if (received == 0) return result(server, probe, false, null, en("No reply"))
            val loss = stats?.lossPercent ?: 0
            result(
                server, probe, true, stats?.avgMs, if (loss > 0) "Reply · $loss% loss" else en("Reply"),
                warn = loss >= PING_LOSS_WARN, loss = stats?.lossPercent, jitter = stats?.jitterMs,
            )
        } catch (e: Exception) {
            // The ping tool is missing or not allowed: fall back to Java's reachability test.
            try {
                val start = System.nanoTime()
                val ok = address.isReachable(timeoutMs)
                result(server, probe, ok, if (ok) elapsedMs(start) else null, if (ok) en("Reply") else en("No reply"))
            } catch (e2: Exception) {
                result(server, probe, false, null, describe(e2))
            }
        }
    }

    /** Runs a tool and returns its exit code and output, or null if it did not finish in time. */
    private fun runTool(cmd: List<String>, limitSec: Int): Pair<Int, String>? {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        try {
            proc.outputStream.close()
            val out = StringBuffer()
            val reader = Thread {
                try {
                    proc.inputStream.bufferedReader().use { r -> out.append(r.readText()) }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }
            if (!proc.waitFor(limitSec.toLong(), TimeUnit.SECONDS)) return null
            reader.join(500)
            return proc.exitValue() to out.toString()
        } finally {
            proc.destroyForcibly()
        }
    }

    fun describe(e: Exception): String = when (e) {
        is SSLPeerUnverifiedException -> en("Cert name mismatch")
        is SSLHandshakeException -> when {
            causes(e).any { it is CertificateExpiredException } -> en("Cert expired")
            causes(e).any { it is CertificateNotYetValidException } -> en("Cert not yet valid")
            causes(e).any { it is CertPathValidatorException } -> en("Cert not trusted")
            else -> en("TLS error")
        }
        is SSLException -> en("TLS error")
        is SocketTimeoutException -> en("Timeout")
        is PortUnreachableException -> en("Closed")
        is ConnectException -> if (e.message?.contains("refused", true) == true) en("Refused") else en("Connect failed")
        is NoRouteToHostException -> en("No route")
        is UnknownHostException -> en("Unknown host")
        is MalformedURLException -> en("Bad address")
        is SocketException -> when {
            e.message?.contains("reset", true) == true -> en("Closed")
            e.message?.contains("unreachable", true) == true -> en("Network unreachable")
            else -> en("Connection error")
        }
        is EOFException -> en("Closed")
        is IOException -> if (e.message?.contains("cleartext", true) == true) en("HTTP blocked") else en("Connection error")
        is IllegalArgumentException -> en("Bad address")
        else -> e.javaClass.simpleName
    }

    private fun causes(e: Throwable): Sequence<Throwable> = generateSequence(e) { it.cause }.take(10)
}

/** DNS packet building and parsing. Pure, unit tested. */
object Dns {
    fun query(id: Int, name: String): ByteArray? {
        val n = name.trim().trimEnd('.')
        if (n.isEmpty() || n.length > 253) return null
        val labels = n.split('.')
        if (labels.any { it.isEmpty() || it.length > 63 || it.any { c -> c.code > 127 || c.isWhitespace() } }) return null
        val out = ByteArrayOutputStream()
        out.write(id shr 8 and 0xFF); out.write(id and 0xFF)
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
        return out.toByteArray()
    }

    /** RCODE of a response to query [id], or null if the packet is not that response. */
    fun rcode(buf: ByteArray, length: Int, id: Int): Int? {
        if (length < 12) return null
        val rid = (buf[0].toInt() and 0xFF) shl 8 or (buf[1].toInt() and 0xFF)
        if (rid != id) return null
        if (buf[2].toInt() and 0x80 == 0) return null // not a response
        return buf[3].toInt() and 0x0F
    }
}

/** Reads and judges a server greeting. Pure, unit tested with a fake line source. */
object Banner {
    class Greeting(val ok: Boolean, val detail: String)

    /**
     * FTP/SMTP greetings can span lines ("220-..." then "220 ..."): read to the last line.
     * SSH may send text lines before "SSH-" (RFC 4253).
     */
    fun read(proto: Proto, nextLine: () -> String?): Greeting {
        var line = nextLine() ?: return Greeting(false, en("Closed"))
        var lines = 1
        when (proto) {
            Proto.FTP, Proto.SMTP -> while (Regex("^\\d{3}-").containsMatchIn(line) && lines < 50) {
                line = nextLine() ?: return Greeting(false, en("Closed"))
                lines++
            }
            Proto.SSH -> while (!line.startsWith("SSH-") && lines < 20) {
                line = nextLine() ?: return Greeting(false, en("Closed"))
                lines++
            }
            else -> {}
        }
        val ok = when (proto) {
            Proto.SSH -> line.startsWith("SSH-")
            Proto.FTP, Proto.SMTP -> line.startsWith("220")
            Proto.POP3 -> line.startsWith("+OK")
            Proto.IMAP -> line.startsWith("* OK") || line.startsWith("* PREAUTH")
            else -> false
        }
        return if (ok) Greeting(true, en("Ready"))
        else Greeting(false, "Unexpected: " + line.take(40))
    }
}

/** Reads the summary of the ping tool (iputils, toybox and busybox forms). Pure, unit tested. */
object PingOutput {
    data class Stats(val transmitted: Int, val received: Int, val avgMs: Long?, val jitterMs: Long?) {
        val lossPercent get() = if (transmitted == 0) 100 else (transmitted - received) * 100 / transmitted
    }

    private val counts = Regex("(\\d+) packets transmitted, (\\d+) (?:packets )?received")
    private val rtt = Regex("= ([0-9.]+)/([0-9.]+)/([0-9.]+)(?:/([0-9.]+))? ?ms")
    private val time = Regex("time[=<]([0-9.]+)")

    fun parse(out: String): Stats? {
        val c = counts.find(out) ?: return null
        val tx = c.groupValues[1].toInt()
        val rx = c.groupValues[2].toInt().coerceAtMost(tx)
        val r = rtt.find(out)
        val avg = r?.groupValues?.get(2)?.toDoubleOrNull()
            ?: time.findAll(out).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList().takeIf { it.isNotEmpty() }?.average()
        val jitter = r?.groupValues?.get(4)?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
        return Stats(tx, rx, if (rx > 0) avg?.let { Math.round(it) } else null, if (rx > 1) jitter?.let { Math.round(it) } else null)
    }
}
