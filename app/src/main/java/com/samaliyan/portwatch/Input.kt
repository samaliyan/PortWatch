package com.samaliyan.portwatch

/** Pure parsing and validation of what the user types. No Android classes, so it is unit tested. */
object Input {

    /** Persian and Arabic-Indic digits to ASCII, so "۲۲" works as 22. */
    fun digits(s: String): String = buildString(s.length) {
        for (c in s) append(
            when (c) {
                in '۰'..'۹' -> '0' + (c - '۰')
                in '٠'..'٩' -> '0' + (c - '٠')
                else -> c
            }
        )
    }

    /**
     * What the user typed in the host field. A pasted URL is accepted: scheme, port and path are
     * split off, so "https://example.com:8443/health" gives host example.com plus a suggestion.
     */
    data class Host(val host: String, val port: Int? = null, val scheme: String? = null, val path: String? = null)

    sealed class Parsed<out T> {
        data class Ok<T>(val value: T) : Parsed<T>()
        data class Error(val message: String) : Parsed<Nothing>()
    }

    fun host(input: String): Parsed<Host> {
        var s = digits(input).trim()
        if (s.isEmpty()) return Parsed.Error("Enter an IP address or hostname.")
        var scheme: String? = null
        val schemeMatch = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://").find(s)
        if (schemeMatch != null) {
            scheme = schemeMatch.groupValues[1].lowercase()
            s = s.substring(schemeMatch.range.last + 1)
        }
        var path: String? = null
        val slash = s.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (slash >= 0) {
            // Keep the query ("/status?full"), drop the fragment, which never reaches the server.
            path = s.substring(slash).substringBefore('#').takeIf { it.startsWith("/") && it.length > 1 }
            s = s.substring(0, slash)
        }
        s = s.substringAfterLast('@') // user:pass@host
        var port: Int? = null
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end < 0) return Parsed.Error("Missing ] in IPv6 address.")
            val rest = s.substring(end + 1)
            if (rest.startsWith(":")) port = rest.substring(1).toIntOrNull() ?: return Parsed.Error("Bad port.")
            else if (rest.isNotEmpty()) return Parsed.Error("Not a valid address.")
            s = s.substring(1, end)
        } else if (s.count { it == ':' } == 1) {
            port = s.substringAfter(':').toIntOrNull() ?: return Parsed.Error("Bad port.")
            s = s.substringBefore(':')
        }
        if (port != null && port !in 1..65535) return Parsed.Error("Port must be from 1 to 65535.")
        s = s.trimEnd('.')
        if (s.isEmpty()) return Parsed.Error("Enter an IP address or hostname.")
        if (!isIpv4(s) && !isIpv6(s) && !isHostname(s)) {
            return Parsed.Error("Not a valid IP address or hostname.")
        }
        return Parsed.Ok(Host(s.lowercase(), port, scheme, path))
    }

    fun isIpv4(s: String): Boolean {
        val parts = s.split('.')
        return parts.size == 4 && parts.all { p ->
            p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && p.toInt() <= 255
        }
    }

    fun isIpv6(s: String): Boolean {
        if (!s.contains(':') || s.length > 45) return false
        if (!s.all { it.isLetterOrDigit() && it.code < 128 || it == ':' || it == '.' || it == '%' }) return false
        val addr = s.substringBefore('%')
        if (addr.count { it == ':' } < 2) return false
        if (addr.contains(":::")) return false
        if (Regex("::").findAll(addr).count() > 1) return false
        val groups = addr.split(':')
        return groups.all { g ->
            g.isEmpty() || (g.length <= 4 && g.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) ||
                (g === groups.last() && isIpv4(g))
        }
    }

    /** Letters, digits, hyphens and underscores in dot-separated labels (underscore for internal names). */
    fun isHostname(s: String): Boolean {
        if (s.length > 253 || s.startsWith("-")) return false
        val labels = s.split('.')
        return labels.all { l ->
            l.isNotEmpty() && l.length <= 63 && !l.startsWith("-") && !l.endsWith("-") &&
                l.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
        } && !labels.last().all { it.isDigit() }
    }

    /** "22, 443 ۸۰۸۰" → [22, 443, 8080]. Accepts commas (also Persian ،), spaces, semicolons, new lines. */
    fun ports(text: String): Parsed<List<Int>> {
        val parts = digits(text).split(',', '،', ' ', ';', '\n', '\t').map { it.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<Int>()
        for (p in parts) {
            val n = p.toIntOrNull()
            if (n == null || n !in 1..65535) return Parsed.Error("\"$p\" is not a port (1–65535).")
            if (n !in out) out += n
        }
        return Parsed.Ok(out)
    }

    fun port(text: String): Int? = digits(text).trim().toIntOrNull()?.takeIf { it in 1..65535 }

    /** A name that can go in a DNS query: ASCII labels of 1–63 characters, 253 in total. */
    fun dnsName(text: String): Parsed<String> {
        val s = text.trim().trimEnd('.')
        if (s.isEmpty()) return Parsed.Ok("")
        if (s.length > 253) return Parsed.Error("Name is too long.")
        val ok = s.split('.').all { l ->
            l.isNotEmpty() && l.length <= 63 &&
                l.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '*' }
        }
        return if (ok) Parsed.Ok(s.lowercase()) else Parsed.Error("Use a name like example.com (ASCII only).")
    }

    /** URL path for HTTP checks: "" for "/", always starts with "/", no spaces. */
    fun path(text: String): Parsed<String> {
        val s = text.trim()
        if (s.isEmpty() || s == "/") return Parsed.Ok("")
        if (s.any { it.isWhitespace() }) return Parsed.Error("No spaces in the path.")
        return Parsed.Ok(if (s.startsWith("/")) s else "/$s")
    }
}
