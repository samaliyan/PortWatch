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

    /** Protocols the user adds as "checks" (ping and plain TCP have their own fields). */
    val extra get() = this != PING && this != TCP
    val hasPath get() = this == HTTP || this == HTTPS
    val hasName get() = this == DNS
    val hasCert get() = this == HTTPS || this == TLS
    val isBanner get() = this == SSH || this == FTP || this == SMTP || this == POP3 || this == IMAP

    companion object {
        fun of(id: String) = entries.firstOrNull { it.id == id }
        val extras get() = entries.filter { it.extra }
    }
}

/**
 * One thing to check on a server.
 * [arg]: URL path for HTTP/HTTPS, name to look up for DNS; empty otherwise.
 * [insecure]: HTTPS/TLS accept any certificate (self-signed). Expiry is still reported.
 * [expectReply]: UDP counts silence as down.
 */
data class Probe(
    val proto: Proto,
    val port: Int? = null,
    val arg: String = "",
    val insecure: Boolean = false,
    val expectReply: Boolean = false,
) {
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

    /** Stable id, used as the key for saved state. Ping and TCP keep their 1.0 form. */
    val code: String
        get() = when (proto) {
            Proto.PING -> "ping"
            Proto.TCP -> "tcp:$port"
            else -> buildString {
                append(proto.id).append(':').append(port)
                if (arg.isNotEmpty()) append(':').append(arg)
                if (insecure) append("+k")
                if (expectReply) append("+r")
            }
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("proto", proto.id)
        port?.let { put("port", it) }
        if (arg.isNotEmpty()) put("arg", arg)
        if (insecure) put("insecure", true)
        if (expectReply) put("expectReply", true)
    }

    companion object {
        fun fromJson(o: JSONObject): Probe? {
            val proto = Proto.of(o.optString("proto")) ?: return null
            val port = if (o.has("port")) o.optInt("port", -1) else proto.defaultPort
            if (proto != Proto.PING && (port == null || port !in 1..65535)) return null
            return Probe(
                proto, if (proto == Proto.PING) null else port, o.optString("arg", ""),
                insecure = o.optBoolean("insecure", false),
                expectReply = o.optBoolean("expectReply", false),
            )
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

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("host", host)
        put("ports", JSONArray(ports))
        put("ping", ping)
        put("checks", JSONArray().apply { checks.forEach { put(it.toJson()) } })
    }

    companion object {
        /** Null if the entry is unusable. Bad ports/checks inside a good entry are dropped. */
        fun fromJson(o: JSONObject): Server? {
            val id = o.optString("id").ifEmpty { return null }
            val host = o.optString("host").trim().ifEmpty { return null }
            val p = o.optJSONArray("ports") ?: JSONArray()
            val c = o.optJSONArray("checks") ?: JSONArray()
            return Server(
                id = id,
                name = o.optString("name").trim().ifEmpty { host },
                host = host,
                ports = (0 until p.length()).map { p.optInt(it, -1) }.filter { it in 1..65535 }.distinct(),
                ping = o.optBoolean("ping", true),
                checks = (0 until c.length()).mapNotNull { i -> c.optJSONObject(i)?.let { Probe.fromJson(it) } }
                    .distinctBy { it.code },
            )
        }
    }
}

data class CheckResult(
    val serverId: String,
    val serverName: String,
    val target: Probe,
    val ok: Boolean,
    val ms: Long?,
    val detail: String,
    val time: Long = System.currentTimeMillis(),
    /** Not checked this round (VPN, offline). Never counts as up or down. */
    val skipped: Boolean = false,
    /** Up, but needs attention soon (certificate about to expire). */
    val warn: Boolean = false,
) {
    val key get() = key(serverId, target)

    fun toJson(): JSONObject = JSONObject().apply {
        put("serverId", serverId)
        put("serverName", serverName)
        put("target", target.toJson())
        put("ok", ok)
        ms?.let { put("ms", it) }
        put("detail", detail)
        put("time", time)
        if (skipped) put("skipped", true)
        if (warn) put("warn", true)
    }

    companion object {
        fun key(serverId: String, target: Probe) = "$serverId|${target.code}"

        fun fromJson(o: JSONObject): CheckResult? {
            val t = o.optJSONObject("target")?.let { Probe.fromJson(it) } ?: return null
            return CheckResult(
                serverId = o.optString("serverId").ifEmpty { return null },
                serverName = o.optString("serverName"),
                target = t,
                ok = o.optBoolean("ok"),
                ms = if (o.has("ms")) o.optLong("ms") else null,
                detail = o.optString("detail"),
                time = o.optLong("time"),
                skipped = o.optBoolean("skipped", false),
                warn = o.optBoolean("warn", false),
            )
        }
    }
}

/** Result of reading the saved server list. [lost] counts entries that could not be read. */
data class ServerList(val servers: List<Server>, val lost: Int, val broken: Boolean)

object ServerJson {
    fun encode(list: List<Server>): String = JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()

    /** Reads each entry on its own, so one bad entry never loses the others. */
    fun decode(raw: String?): ServerList {
        if (raw.isNullOrBlank()) return ServerList(emptyList(), 0, false)
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return ServerList(emptyList(), 0, true)
        }
        var lost = 0
        val out = ArrayList<Server>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i)?.let { Server.fromJson(it) }
            if (s == null || out.any { it.id == s.id }) lost++ else out += s
        }
        return ServerList(out, lost, false)
    }
}

/** How checks can reach the network right now. */
enum class NetState {
    /** No VPN: normal checks. */
    Normal,
    /** VPN is on, but checks go directly over Wi-Fi/mobile data, around the VPN. */
    Direct,
    /** VPN is on and does not let PortWatch go around it: checks are paused. */
    Blocked,
    /** The phone has no network at all: checks are paused, nothing is reported down. */
    Offline,
}

data class Settings(val intervalSec: Int, val timeoutMs: Int, val notifyRecovery: Boolean)

/** Live state shared between the UI and the background service. */
object Live {
    val servers = MutableStateFlow<List<Server>>(emptyList())
    val settings = MutableStateFlow(Settings(60, 3000, true))
    val net = MutableStateFlow(NetState.Normal)
    val results = MutableStateFlow<Map<String, CheckResult>>(emptyMap())
    /** Servers being checked right now. */
    val checking = MutableStateFlow<Set<String>>(emptySet())
    val monitoring = MutableStateFlow(false)
    /** Time of the last full round (all servers). */
    val lastRun = MutableStateFlow(0L)
    /** Saved data was damaged when loading; the raw copy was kept. Shown once in the UI. */
    val loadProblem = MutableStateFlow<String?>(null)
    /** Server to open, from a notification tap. */
    val openServer = MutableStateFlow<String?>(null)
    val update = MutableStateFlow<UpdateInfo?>(null)
    /** Bumped when history rows are added or cleared. */
    val historyVersion = MutableStateFlow(0)
}

/** Settings and server list, stored in SharedPreferences. */
object Store {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("portwatch", Context.MODE_PRIVATE)
    private fun states(ctx: Context) = ctx.getSharedPreferences("portwatch_state", Context.MODE_PRIVATE)

    const val MIN_INTERVAL = 10
    const val MAX_INTERVAL = 24 * 3600
    val TIMEOUT_RANGE = 500..30000

    /** Loads everything into [Live]. Called once when the process starts. */
    @Synchronized
    fun init(ctx: Context) {
        val p = prefs(ctx)
        val raw = p.getString("servers", null)
        val list = ServerJson.decode(raw)
        if (list.broken || list.lost > 0) {
            // Keep the original text so nothing is lost for good, even after the next save.
            p.edit().putString("servers_backup_${System.currentTimeMillis()}", raw).apply()
            Live.loadProblem.value =
                if (list.broken) "The saved server list was damaged and could not be read. A copy was kept."
                else "${list.lost} saved server(s) could not be read and were skipped. A copy was kept."
            if (!list.broken) p.edit().putString("servers", ServerJson.encode(list.servers)).apply()
        }
        Live.servers.value = list.servers
        Live.settings.value = Settings(
            intervalSec = p.getInt("interval", 60).coerceIn(MIN_INTERVAL, MAX_INTERVAL),
            timeoutMs = p.getInt("timeout", 3000).coerceIn(TIMEOUT_RANGE),
            notifyRecovery = p.getBoolean("notifyRecovery", true),
        )
        Live.monitoring.value = p.getBoolean("monitoring", false)
        Live.results.value = loadResults(ctx, list.servers)
        Live.lastRun.value = p.getLong("lastRun", 0L)
    }

    fun servers(): List<Server> = Live.servers.value

    @Synchronized
    fun saveServers(ctx: Context, list: List<Server>) {
        prefs(ctx).edit().putString("servers", ServerJson.encode(list)).apply()
        Live.servers.value = list
    }

    fun settings(): Settings = Live.settings.value

    @Synchronized
    fun saveSettings(ctx: Context, s: Settings) {
        val v = s.copy(
            intervalSec = s.intervalSec.coerceIn(MIN_INTERVAL, MAX_INTERVAL),
            timeoutMs = s.timeoutMs.coerceIn(TIMEOUT_RANGE),
        )
        prefs(ctx).edit()
            .putInt("interval", v.intervalSec)
            .putInt("timeout", v.timeoutMs)
            .putBoolean("notifyRecovery", v.notifyRecovery)
            .apply()
        Live.settings.value = v
    }

    fun pausedNotified(ctx: Context) = prefs(ctx).getBoolean("pausedNotified", false)
    fun setPausedNotified(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("pausedNotified", v).apply()

    fun monitoring(ctx: Context) = prefs(ctx).getBoolean("monitoring", false)
    fun setMonitoring(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("monitoring", v).apply()
        Live.monitoring.value = v
    }

    fun setLastRun(ctx: Context, t: Long) {
        prefs(ctx).edit().putLong("lastRun", t).apply()
        Live.lastRun.value = t
    }

    fun batteryAsked(ctx: Context) = prefs(ctx).getBoolean("batteryAsked", false)
    fun setBatteryAsked(ctx: Context) = prefs(ctx).edit().putBoolean("batteryAsked", true).apply()

    fun lastUpdateCheck(ctx: Context) = prefs(ctx).getLong("lastUpdateCheck", 0L)
    fun setLastUpdateCheck(ctx: Context, t: Long) = prefs(ctx).edit().putLong("lastUpdateCheck", t).apply()
    fun skippedVersion(ctx: Context): String? = prefs(ctx).getString("skippedVersion", null)
    fun setSkippedVersion(ctx: Context, v: String?) = prefs(ctx).edit().putString("skippedVersion", v).apply()

    /** Last known state of a check: true = up, false = down, null = never checked. */
    fun lastState(ctx: Context, key: String): Boolean? =
        if (states(ctx).contains(key)) states(ctx).getBoolean(key, false) else null

    fun setLastState(ctx: Context, key: String, ok: Boolean) =
        states(ctx).edit().putBoolean(key, ok).apply()

    fun lastWarn(ctx: Context, key: String) = states(ctx).getBoolean("$key#warn", false)
    fun setLastWarn(ctx: Context, key: String, v: Boolean) = states(ctx).edit().putBoolean("$key#warn", v).apply()

    /** Forgets saved state for the given keys (all keys of the server when [keys] is null). */
    fun forget(ctx: Context, serverId: String, keys: Set<String>? = null) {
        val s = states(ctx)
        val e = s.edit()
        s.all.keys.filter {
            val base = it.removeSuffix("#warn")
            base.startsWith("$serverId|") && (keys == null || base in keys)
        }.forEach { e.remove(it) }
        e.apply()
    }

    @Synchronized
    fun saveResults(ctx: Context, results: Map<String, CheckResult>) {
        val arr = JSONArray()
        results.values.forEach { arr.put(it.toJson()) }
        prefs(ctx).edit().putString("results", arr.toString()).apply()
    }

    private fun loadResults(ctx: Context, servers: List<Server>): Map<String, CheckResult> {
        val raw = prefs(ctx).getString("results", null) ?: return emptyMap()
        val valid = servers.flatMap { s -> s.targets().map { CheckResult.key(s.id, it) } }.toSet()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { CheckResult.fromJson(it) } }
                .filter { it.key in valid }
                .associateBy { it.key }
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
