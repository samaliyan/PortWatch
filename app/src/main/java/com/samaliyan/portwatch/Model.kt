package com.samaliyan.portwatch

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Kind of check. [defaultPort] is filled in for the user when they pick the protocol. */
enum class Proto(val id: String, val title: String, val defaultPort: Int?) {
    PING("ping", "Ping", null),
    TCP("tcp", "TCP", null),
    UDP("udp", "UDP", null),
    HTTP("http", "HTTP", 80),
    HTTPS("https", "HTTPS", 443),
    TLS("tls", "TLS", 443),
    DNS("dns", "DNS", 53),
    SSH("ssh", "SSH", 22),
    FTP("ftp", "FTP", 21),
    SMTP("smtp", "SMTP", 25),
    POP3("pop3", "POP3", 110),
    IMAP("imap", "IMAP", 143);

    /** Protocols the user can add from "Add check" (ping and plain TCP have their own fields). */
    val extra get() = this != PING && this != TCP
    val hasPath get() = this == HTTP || this == HTTPS
    val hasName get() = this == DNS

    companion object {
        fun of(id: String) = entries.firstOrNull { it.id == id }
        val extras get() = entries.filter { it.extra }
    }
}

/**
 * One thing to check on a server.
 * [arg] is the URL path for HTTP/HTTPS and the name to look up for DNS; empty otherwise.
 */
data class Probe(val proto: Proto, val port: Int? = null, val arg: String = "") {
    val isPing get() = proto == Proto.PING

    val label: String
        get() = when (proto) {
            Proto.PING -> "Ping"
            Proto.TCP -> "Port $port"
            else -> buildString {
                append(proto.title)
                if (port != proto.defaultPort) append(" ").append(port)
                if (arg.isNotEmpty() && !(proto.hasPath && arg == "/")) append(" ").append(arg)
            }
        }

    /** Stable id, used as the key for saved up/down state. Ping and TCP keep their old form. */
    val code: String
        get() = when (proto) {
            Proto.PING -> "ping"
            Proto.TCP -> "tcp:$port"
            else -> if (arg.isEmpty()) "${proto.id}:$port" else "${proto.id}:$port:$arg"
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("proto", proto.id)
        port?.let { put("port", it) }
        if (arg.isNotEmpty()) put("arg", arg)
    }

    companion object {
        fun fromJson(o: JSONObject): Probe? {
            val proto = Proto.of(o.optString("proto")) ?: return null
            val port = if (o.has("port")) o.getInt("port") else proto.defaultPort
            if (proto != Proto.PING && (port == null || port !in 1..65535)) return null
            return Probe(proto, port, o.optString("arg", ""))
        }
    }
}

data class Server(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    /** Plain TCP ports. */
    val ports: List<Int>,
    val ping: Boolean,
    /** Protocol checks: HTTP, HTTPS, DNS, UDP, SSH and the rest. */
    val checks: List<Probe> = emptyList(),
) {
    fun targets(): List<Probe> =
        (if (ping) listOf(Probe(Proto.PING)) else emptyList()) +
            ports.map { Probe(Proto.TCP, it) } +
            checks
}

data class CheckResult(
    val serverId: String,
    val serverName: String,
    val target: Probe,
    val ok: Boolean,
    val ms: Long?,
    val detail: String,
    val time: Long = System.currentTimeMillis(),
    /** Not checked this round (e.g. ping while a VPN is on). Never counts as up or down. */
    val skipped: Boolean = false,
) {
    val key get() = key(serverId, target)

    companion object {
        fun key(serverId: String, target: Probe) = "$serverId|${target.code}"
    }
}

/** Live state shared between the UI and the background service. */
/** How checks can reach the network right now. */
enum class NetState {
    /** No VPN: normal checks. */
    Normal,
    /** VPN is on, but checks go directly over Wi-Fi/mobile data, around the VPN. */
    Direct,
    /** VPN is on and does not let PortWatch go around it: checks are paused. */
    Blocked,
}

object Live {
    val net = MutableStateFlow(NetState.Normal)
    val results = MutableStateFlow<Map<String, CheckResult>>(emptyMap())
    val checking = MutableStateFlow(false)
    val monitoring = MutableStateFlow(false)
    val lastRun = MutableStateFlow(0L)
}

/** Settings and server list, stored in SharedPreferences. */
object Store {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("portwatch", Context.MODE_PRIVATE)
    private fun states(ctx: Context) = ctx.getSharedPreferences("portwatch_state", Context.MODE_PRIVATE)

    fun servers(ctx: Context): List<Server> {
        val raw = prefs(ctx).getString("servers", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val p = o.optJSONArray("ports") ?: JSONArray()
                val c = o.optJSONArray("checks") ?: JSONArray()
                Server(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    host = o.getString("host"),
                    ports = (0 until p.length()).map { p.getInt(it) },
                    ping = o.optBoolean("ping", true),
                    checks = (0 until c.length()).mapNotNull { Probe.fromJson(c.getJSONObject(it)) },
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveServers(ctx: Context, list: List<Server>) {
        val arr = JSONArray()
        list.forEach { s ->
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("name", s.name)
                put("host", s.host)
                put("ports", JSONArray(s.ports))
                put("ping", s.ping)
                put("checks", JSONArray().apply { s.checks.forEach { put(it.toJson()) } })
            })
        }
        prefs(ctx).edit().putString("servers", arr.toString()).apply()
    }

    fun intervalSec(ctx: Context) = prefs(ctx).getInt("interval", 60)
    fun setIntervalSec(ctx: Context, v: Int) = prefs(ctx).edit().putInt("interval", v).apply()

    fun timeoutMs(ctx: Context) = prefs(ctx).getInt("timeout", 3000)
    fun setTimeoutMs(ctx: Context, v: Int) = prefs(ctx).edit().putInt("timeout", v).apply()

    fun notifyRecovery(ctx: Context) = prefs(ctx).getBoolean("notifyRecovery", true)
    fun setNotifyRecovery(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("notifyRecovery", v).apply()

    fun pausedNotified(ctx: Context) = prefs(ctx).getBoolean("pausedNotified", false)
    fun setPausedNotified(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("pausedNotified", v).apply()

    fun monitoring(ctx: Context) = prefs(ctx).getBoolean("monitoring", false)
    fun setMonitoring(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("monitoring", v).apply()

    /** Last known state of a check: true = up, false = down, null = never checked. */
    fun lastState(ctx: Context, key: String): Boolean? =
        if (states(ctx).contains(key)) states(ctx).getBoolean(key, false) else null

    fun setLastState(ctx: Context, key: String, ok: Boolean) =
        states(ctx).edit().putBoolean(key, ok).apply()

    fun forgetServer(ctx: Context, serverId: String) {
        val s = states(ctx)
        val e = s.edit()
        s.all.keys.filter { it.startsWith("$serverId|") }.forEach { e.remove(it) }
        e.apply()
    }
}
